package vn.hayi.shop.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import vn.hayi.shop.shared.error.DomainException;

/**
 * A QR transaction's life as the Customer sees it (Payment §9.4, §9.7): open until it expires, then "đã chuyển" moves
 * it to {@code CUSTOMER_REPORTED}, which is never a payment by itself.
 */
class PaymentTransactionTest {

	static final Instant NOW = Instant.parse("2026-12-15T02:00:00Z");

	static final UUID EVIDENCE = UUID.randomUUID();

	@Test
	void reportingAnOpenTransactionMarksItReported() {
		PaymentTransaction transaction = open();

		assertThat(transaction.reportTransferred(EVIDENCE, NOW.plusSeconds(60))).isTrue();

		assertThat(transaction.getStatus()).isEqualTo(TransactionStatus.CUSTOMER_REPORTED);
		assertThat(transaction.getCustomerReportedAt()).isEqualTo(NOW.plusSeconds(60));
		assertThat(transaction.getEvidenceObjectId()).isEqualTo(EVIDENCE);
	}

	@Test
	void reportingTwiceChangesNothing() {
		PaymentTransaction transaction = open();
		transaction.reportTransferred(EVIDENCE, NOW.plusSeconds(60));

		assertThat(transaction.reportTransferred(UUID.randomUUID(), NOW.plusSeconds(120))).isFalse();

		assertThat(transaction.getCustomerReportedAt()).isEqualTo(NOW.plusSeconds(60));
		assertThat(transaction.getEvidenceObjectId()).isEqualTo(EVIDENCE);
	}

	@Test
	void evidenceSentLaterIsAttachedWhenThereWasNone() {
		PaymentTransaction transaction = open();
		transaction.reportTransferred(null, NOW.plusSeconds(60));

		assertThat(transaction.reportTransferred(EVIDENCE, NOW.plusSeconds(120))).isTrue();

		assertThat(transaction.getEvidenceObjectId()).isEqualTo(EVIDENCE);
		assertThat(transaction.getCustomerReportedAt()).isEqualTo(NOW.plusSeconds(60));
	}

	@Test
	void anExpiredTransactionCannotBeReported() {
		PaymentTransaction transaction = open();

		assertThatThrownBy(() -> transaction.reportTransferred(null, NOW.plus(Duration.ofMinutes(30))))
			.isInstanceOf(DomainException.class)
			.extracting(ex -> ((DomainException) ex).code())
			.isEqualTo(PaymentErrorCode.PAYMENT_TRANSACTION_INVALID_STATE);
		assertThat(transaction.getStatus()).isEqualTo(TransactionStatus.CREATED);
	}

	@Test
	void aTransactionMarkedExpiredCannotBeReported() {
		PaymentTransaction transaction = open();
		transaction.expireIfLapsed(NOW.plus(Duration.ofMinutes(31)));

		assertThatThrownBy(() -> transaction.reportTransferred(null, NOW.plusSeconds(60)))
			.isInstanceOf(DomainException.class);
	}

	private static PaymentTransaction open() {
		return PaymentTransaction.qr(UUID.randomUUID(), "HYPAYABCDEFGH", 50_000, NOW.plus(Duration.ofMinutes(30)),
				NOW);
	}

}
