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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;

import vn.hayi.shop.MutableClock;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.StorageTestcontainersConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.storage.application.ObjectStore;
import vn.hayi.shop.storage.api.StoredObjects;
import vn.hayi.shop.storage.application.StorageCleanup;

/**
 * Orphan File Cleanup and Storage Deletion Cleanup (File Storage §18.8, Decision W7, BE #166, BE #182) on real MySQL and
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

	@Autowired
	StoredObjects storedObjects;

	@Autowired
	TransactionTemplate transactions;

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
		UUID evidence = evidence(longAgo);
		linkToTransaction(evidence);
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
	void theGracePeriodCountsFromArchivingNotFromTheLastUpdate() {
		UUID archived = object("ARCHIVED", this.store.publicBucket(), null, this.now.minus(Duration.ofDays(8)));
		this.jdbc.sql("UPDATE sto_stored_object SET updated_at = ? WHERE id = ?")
			.params(utc(this.now), UuidBinary.toBytes(archived))
			.update();

		this.cleanup.purgeArchived();

		assertThat(status(archived)).isEqualTo("DELETED");
	}

	@Test
	void evidenceNoTransactionLinksIsRemovedOnceTheUnlinkedAgeIsOver() {
		UUID due = evidence(this.now.minus(Duration.ofDays(7)));
		UUID young = evidence(this.now.minus(Duration.ofDays(7)).plusMillis(1));
		UUID image = object("ACTIVE", this.store.publicBucket(), null, this.now.minus(Duration.ofDays(30)));

		this.cleanup.cleanOrphans();

		assertThat(status(due)).isEqualTo("DELETED");
		String privateBucket = this.store.privateBucket();
		verify(this.store).delete(privateBucket, key(due));
		assertThat(status(young)).as("one millisecond inside the unlinked age").isEqualTo("ACTIVE");
		assertThat(status(image)).as("only purposes whose links Storage can ask about").isEqualTo("ACTIVE");
	}

	@Test
	void evidenceLinkedWhileTheCleanupRunsIsKept() throws Exception {
		UUID evidence = evidence(this.now.minus(Duration.ofDays(8)));
		CountDownLatch locked = new CountDownLatch(1);
		CountDownLatch link = new CountDownLatch(1);
		CompletableFuture<Void> linking = CompletableFuture.runAsync(() -> this.transactions.executeWithoutResult(tx -> {
			assertThat(this.storedObjects.findForUse(evidence)).isPresent();
			locked.countDown();
			await(link);
			linkToTransaction(evidence);
		}));
		assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

		CompletableFuture<StorageCleanup.Result> cleaning = CompletableFuture.supplyAsync(this.cleanup::cleanOrphans);
		Thread.sleep(500);
		assertThat(cleaning).as("the cleanup waits for the link to commit").isNotDone();
		link.countDown();
		linking.get(10, TimeUnit.SECONDS);
		cleaning.get(30, TimeUnit.SECONDS);

		assertThat(status(evidence)).isEqualTo("ACTIVE");
	}

	private static void await(CountDownLatch latch) {
		try {
			assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(ex);
		}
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

	private UUID object(String status, String bucket, Instant uploadExpiresAt, Instant at) {
		return object(status, "PRODUCT_IMAGE", bucket, uploadExpiresAt, at);
	}

	/**
	 * {@code at} is the last change: when it failed or was finalized ({@code finalized_at}), and for
	 * {@code ARCHIVED} when it was archived.
	 */
	private UUID object(String status, String purpose, String bucket, Instant uploadExpiresAt, Instant at) {
		UUID id = UuidV7.generate();
		boolean finalized = !status.equals("PENDING_UPLOAD");
		this.jdbc.sql("""
				INSERT INTO sto_stored_object (id, provider, bucket, object_key, purpose, status, visibility,
				  upload_expires_at, finalized_at, archived_at, created_at, updated_at)
				VALUES (?, 'S3', ?, ?, ?, ?, 'PUBLIC', ?, ?, ?, ?, ?)
				""")
			.params(UuidBinary.toBytes(id), bucket, "cleanup-test/" + id + ".png", purpose, status,
					(uploadExpiresAt != null) ? utc(uploadExpiresAt) : null, finalized ? utc(at) : null,
					status.equals("ARCHIVED") ? utc(at) : null, utc(at.minus(Duration.ofMinutes(10))), utc(at))
			.update();
		return id;
	}

	private UUID evidence(Instant finalizedAt) {
		return object("ACTIVE", "PAYMENT_EVIDENCE", this.store.privateBucket(), null, finalizedAt);
	}

	/** A Payment with one transaction that references {@code evidence}, as reportTransferred writes it. */
	private void linkToTransaction(UUID evidence) {
		byte[] paymentId = UuidBinary.toBytes(UuidV7.generate());
		LocalDateTime at = utc(this.now);
		this.jdbc.sql("""
				INSERT INTO pay_payment (id, order_id, branch_id, payer_customer_id, payment_method,
				  prepayment_requirement, payable_amount, settlement_status, created_at, updated_at)
				VALUES (?, ?, ?, ?, 'MANUAL_QR_TRANSFER', 'FULL_PREPAYMENT_REQUIRED', 50000, 'UNPAID', ?, ?)
				""")
			.params(paymentId, UuidBinary.toBytes(UuidV7.generate()), UuidBinary.toBytes(UuidV7.generate()),
					UuidBinary.toBytes(UuidV7.generate()), at, at)
			.update();
		this.jdbc.sql("""
				INSERT INTO pay_payment_transaction (id, payment_id, transaction_code, method, amount, status,
				  evidence_object_id, created_at, updated_at)
				VALUES (?, ?, ?, 'MANUAL_QR_TRANSFER', 50000, 'CUSTOMER_REPORTED', ?, ?, ?)
				""")
			.params(UuidBinary.toBytes(UuidV7.generate()), paymentId, "CT" + UuidV7.generate().toString().substring(24),
					UuidBinary.toBytes(evidence), at, at)
			.update();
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
