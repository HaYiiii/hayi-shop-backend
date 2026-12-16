package vn.hayi.shop.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import vn.hayi.shop.MutableClock;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.StorageTestcontainersConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.storage.application.ObjectStore;
import vn.hayi.shop.storage.application.StorageCleanup;

/**
 * Orphan File Cleanup and Storage Deletion Cleanup (File Storage §18.8, Decision W7, BE #166) on real MySQL and
 * SeaweedFS, on a fixed clock, with the default threshold (1 hour) and grace (7 days).
 */
@SpringBootTest
@Import({ TestcontainersConfiguration.class, StorageTestcontainersConfiguration.class,
		MutableClockConfiguration.class })
class StorageCleanupTest {

	@Autowired
	StorageCleanup cleanup;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	MutableClock clock;

	@MockitoSpyBean
	ObjectStore store;

	Instant now;

	@BeforeEach
	void freeze() {
		this.now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
		this.clock.freezeAt(this.now);
	}

	@AfterEach
	void resetClockAndStore() {
		this.clock.reset();
		reset(this.store);
	}

	@Test
	void anUploadNeverFinalizedIsRemovedOneThresholdAfterItsUploadExpired() {
		UUID expired = object("PENDING_UPLOAD", this.store.publicBucket(), this.now.minus(Duration.ofHours(1)),
				this.now.minus(Duration.ofHours(2)));
		UUID recent = object("PENDING_UPLOAD", this.store.publicBucket(),
				this.now.minus(Duration.ofHours(1)).plusMillis(1), this.now.minus(Duration.ofHours(2)));
		UUID failed = object("FAILED", this.store.privateBucket(), null, this.now.minus(Duration.ofHours(1)));

		this.cleanup.cleanOrphans();

		assertThat(status(expired)).isEqualTo("DELETED");
		assertThat(this.jdbc.sql("SELECT deleted_at FROM sto_stored_object WHERE id = ?")
			.param(UuidBinary.toBytes(expired))
			.query(LocalDateTime.class)
			.single()).isEqualTo(LocalDateTime.ofInstant(this.now, ZoneOffset.UTC));
		assertThat(status(recent)).as("one millisecond inside the threshold").isEqualTo("PENDING_UPLOAD");
		assertThat(status(failed)).as("the private bucket too").isEqualTo("DELETED");
		String privateBucket = this.store.privateBucket();
		verify(this.store).delete(privateBucket, key(failed));
	}

	@Test
	void objectsInUseAreNeverTouched() {
		Instant longAgo = this.now.minus(Duration.ofDays(400));
		UUID evidence = object("ACTIVE", this.store.privateBucket(), longAgo, longAgo);
		UUID image = object("ACTIVE", this.store.publicBucket(), null, longAgo);
		UUID quarantined = object("QUARANTINED", this.store.publicBucket(), null, longAgo);

		this.cleanup.cleanOrphans();
		this.cleanup.purgeArchived();

		assertThat(status(evidence)).as("payment evidence waiting for Staff").isEqualTo("ACTIVE");
		assertThat(status(image)).isEqualTo("ACTIVE");
		assertThat(status(quarantined)).isEqualTo("QUARANTINED");
		verify(this.store, never()).delete(anyString(), eq(key(evidence)));
		verify(this.store, never()).delete(anyString(), eq(key(image)));
	}

	@Test
	void anArchivedObjectIsPurgedOnceTheGracePeriodIsOver() {
		UUID due = object("ARCHIVED", this.store.publicBucket(), null, this.now.minus(Duration.ofDays(7)));
		UUID inGrace = object("ARCHIVED", this.store.publicBucket(), null,
				this.now.minus(Duration.ofDays(7)).plusMillis(1));

		this.cleanup.cleanOrphans();
		assertThat(status(due)).as("archived objects are not orphans").isEqualTo("ARCHIVED");

		this.cleanup.purgeArchived();

		assertThat(status(due)).isEqualTo("DELETED");
		assertThat(status(inGrace)).isEqualTo("ARCHIVED");
	}

	@Test
	void aProviderErrorKeepsTheRowForTheNextRun() {
		UUID archived = object("ARCHIVED", this.store.publicBucket(), null, this.now.minus(Duration.ofDays(8)));
		String bucket = this.store.publicBucket();
		doThrow(new IllegalStateException("S3 unavailable")).when(this.store).delete(bucket, key(archived));

		StorageCleanup.Result failed = this.cleanup.purgeArchived();

		assertThat(failed.failed()).isPositive();
		assertThat(status(archived)).isEqualTo("DELETION_PENDING");

		reset(this.store);
		this.cleanup.cleanOrphans();

		assertThat(status(archived)).as("either job picks up what is still pending").isEqualTo("DELETED");
	}

	@Test
	void theBytesLeaveTheBucket() throws Exception {
		UUID orphan = object("PENDING_UPLOAD", this.store.publicBucket(), this.now.minus(Duration.ofHours(3)),
				this.now.minus(Duration.ofHours(4)));
		ObjectStore.PresignedPut put = this.store.presignPut(this.store.publicBucket(), key(orphan), "image/png",
				Duration.ofMinutes(5));
		HttpRequest.Builder request = HttpRequest.newBuilder(put.url())
			.PUT(HttpRequest.BodyPublishers.ofByteArray(new byte[] { 1, 2, 3 }));
		put.headers().forEach(request::header);
		assertThat(HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode())
			.isEqualTo(200);
		assertThat(this.store.read(this.store.publicBucket(), key(orphan), 10)).isPresent();

		this.cleanup.cleanOrphans();

		assertThat(this.store.read(this.store.publicBucket(), key(orphan), 10)).isEmpty();
		assertThat(status(orphan)).isEqualTo("DELETED");
	}

	private UUID object(String status, String bucket, Instant uploadExpiresAt, Instant updatedAt) {
		UUID id = UuidV7.generate();
		this.jdbc.sql("""
				INSERT INTO sto_stored_object (id, provider, bucket, object_key, purpose, status, visibility,
				  upload_expires_at, created_at, updated_at)
				VALUES (?, 'S3', ?, ?, 'PRODUCT_IMAGE', ?, 'PUBLIC', ?, ?, ?)
				""")
			.params(UuidBinary.toBytes(id), bucket, "cleanup-test/" + id + ".png", status,
					(uploadExpiresAt != null) ? utc(uploadExpiresAt) : null,
					utc(updatedAt.minus(Duration.ofMinutes(10))), utc(updatedAt))
			.update();
		return id;
	}

	private static String key(UUID id) {
		return "cleanup-test/" + id + ".png";
	}

	private String status(UUID id) {
		return this.jdbc.sql("SELECT status FROM sto_stored_object WHERE id = ?")
			.param(UuidBinary.toBytes(id))
			.query(String.class)
			.single();
	}

	private static LocalDateTime utc(Instant instant) {
		return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

}
