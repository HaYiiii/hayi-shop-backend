package vn.hayi.shop.platform.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import vn.hayi.shop.MutableClock;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Expired idempotency records are deleted, live ones kept (Decision AY3, BE #156); the boundary is the one
 * {@link Idempotency} uses: {@code expires_at <= now} may no longer be replayed.
 */
@SpringBootTest
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class })
class IdempotencyCleanupTest {

	@Autowired
	IdempotencyCleanup cleanup;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	MutableClock clock;

	@AfterEach
	void resetClock() {
		this.clock.reset();
	}

	@Test
	void expiredRecordsGoAndLiveOnesStay() {
		Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS).plus(Duration.ofDays(400));
		this.clock.freezeAt(now);
		UUID longGone = record(now.minus(Duration.ofDays(1)));
		UUID justExpired = record(now);
		UUID live = record(now.plusMillis(1));

		int deleted = this.cleanup.deleteExpired();

		assertThat(deleted).isGreaterThanOrEqualTo(2);
		assertThat(exists(longGone)).isFalse();
		assertThat(exists(justExpired)).as("expires_at = now is no longer replayed").isFalse();
		assertThat(exists(live)).isTrue();
	}

	@Test
	void moreThanOneBatchIsDeletedInOneRun() {
		Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS).plus(Duration.ofDays(800));
		this.clock.freezeAt(now);
		for (int i = 0; i < IdempotencyCleanup.BATCH + 5; i++) {
			record(now.minus(Duration.ofHours(1)));
		}

		this.cleanup.deleteExpired();

		assertThat(this.jdbc.sql("SELECT COUNT(*) FROM plt_idempotency_record WHERE expires_at <= ?")
			.param(LocalDateTime.ofInstant(now, ZoneOffset.UTC))
			.query(Long.class)
			.single()).isZero();
	}

	private UUID record(Instant expiresAt) {
		UUID id = UuidV7.generate();
		this.jdbc.sql("""
				INSERT INTO plt_idempotency_record (id, scope, actor_ref, idem_key, request_fingerprint, status,
				  created_at, expires_at)
				VALUES (?, 'CLEANUP_TEST', ?, ?, ?, 'COMPLETED', ?, ?)
				""")
			.params(UuidBinary.toBytes(id), UuidBinary.toBytes(UUID.randomUUID()), id.toString(), "0".repeat(64),
					LocalDateTime.ofInstant(expiresAt.minus(Duration.ofDays(1)), ZoneOffset.UTC),
					LocalDateTime.ofInstant(expiresAt, ZoneOffset.UTC))
			.update();
		return id;
	}

	private boolean exists(UUID id) {
		return this.jdbc.sql("SELECT COUNT(*) FROM plt_idempotency_record WHERE id = ?")
			.param(UuidBinary.toBytes(id))
			.query(Long.class)
			.single() == 1;
	}

}
