package vn.hayi.shop.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/** The hold rules (Decision BJ4, BJ6): active until released or until {@code holdUntil}, released once. */
class PaymentHoldTest {

	static final Instant NOW = Instant.parse("2026-12-16T08:00:00Z");

	static final UUID STAFF = UUID.randomUUID();

	@Test
	void aHoldIsActiveUntilItsHoldUntil() {
		PaymentHold hold = PaymentHold.place(UUID.randomUUID(), "Chờ khách", NOW.plus(Duration.ofMinutes(30)), STAFF,
				NOW);

		assertThat(hold.isActiveAt(NOW)).isTrue();
		assertThat(hold.isActiveAt(NOW.plus(Duration.ofMinutes(30)).minusMillis(1))).isTrue();
		assertThat(hold.isActiveAt(NOW.plus(Duration.ofMinutes(30)))).as("holdUntil itself is over").isFalse();
	}

	@Test
	void releasingEndsAnActiveHoldOnce() {
		PaymentHold hold = PaymentHold.place(UUID.randomUUID(), "Chờ khách", NOW.plus(Duration.ofMinutes(30)), STAFF,
				NOW);

		assertThat(hold.release(STAFF, NOW.plusSeconds(10))).isTrue();
		assertThat(hold.isActiveAt(NOW.plusSeconds(10))).isFalse();
		assertThat(hold.getReleasedAt()).isEqualTo(NOW.plusSeconds(10));
		assertThat(hold.release(STAFF, NOW.plusSeconds(20))).as("already released").isFalse();
		assertThat(hold.getReleasedAt()).isEqualTo(NOW.plusSeconds(10));
	}

	@Test
	void anExpiredHoldIsNotReleased() {
		PaymentHold hold = PaymentHold.place(UUID.randomUUID(), "Chờ khách", NOW.plus(Duration.ofMinutes(30)), STAFF,
				NOW);

		assertThat(hold.release(STAFF, NOW.plus(Duration.ofHours(1)))).isFalse();
		assertThat(hold.getReleasedAt()).isNull();
	}

}
