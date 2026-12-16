package vn.hayi.shop.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

/**
 * Payment §9.12 (Decision C, BE #163): only verified money counts; {@code NOT_REQUIRED} is always eligible.
 */
class PrepaymentEligibilityTest {

	static final Instant NOW = Instant.parse("2026-12-16T03:00:00Z");

	@Test
	void noDepositIsAlwaysEligible() {
		Payment payment = Payment.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				PaymentMethod.PAY_AT_STORE, PrepaymentRequirement.NOT_REQUIRED, 0, null, 140_000, NOW);

		assertThat(payment.prepaymentReasons()).isEmpty();
	}

	@Test
	void aDepositIsMetExactlyByVerifiedMoney() {
		Payment short1 = deposit(50_000);
		short1.received(49_999, false, NOW);
		Payment exact = deposit(50_000);
		exact.received(50_000, false, NOW);
		Payment full = Payment.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				PaymentMethod.MANUAL_QR_TRANSFER, PrepaymentRequirement.FULL_PREPAYMENT_REQUIRED, 140_000, 15, 140_000,
				NOW);
		full.received(140_000, false, NOW);

		assertThat(short1.prepaymentReasons()).containsExactly("PREPAYMENT_NOT_SATISFIED");
		assertThat(exact.prepaymentReasons()).isEmpty();
		assertThat(full.prepaymentReasons()).isEmpty();
	}

	@Test
	void aReportedTransferDoesNotCount() {
		Payment payment = deposit(50_000);
		payment.transferReported(NOW);

		assertThat(payment.prepaymentReasons()).containsExactly("PAYMENT_PENDING_VERIFICATION");
		assertThat(payment.prepaymentSatisfied()).isFalse();
	}

	@Test
	void aReportedTransferOnTopOfAMetDepositChangesNothing() {
		Payment payment = deposit(50_000);
		payment.received(50_000, false, NOW);
		payment.transferReported(NOW);

		assertThat(payment.prepaymentReasons()).isEmpty();
	}

	private static Payment deposit(long required) {
		return Payment.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), PaymentMethod.MANUAL_QR_TRANSFER,
				PrepaymentRequirement.PARTIAL_PREPAYMENT_REQUIRED, required, 15, 140_000, NOW);
	}

}
