package vn.hayi.shop.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import vn.hayi.shop.shared.error.DomainException;

/**
 * Staff request a Refund (Payment §9.9, API 05 §3.4, BE #184): it may take at most what was verified and not yet
 * refunded or promised to an open Refund; nothing is paid back yet.
 */
class RefundRequestTest {

	static final Instant NOW = Instant.parse("2026-12-20T03:00:00Z");

	static final UUID STAFF = UUID.randomUUID();

	@Test
	void aRequestIsOpenAndChangesNoAmountOfThePayment() {
		Payment payment = paid(100_000);

		Refund refund = request(payment, 0, 40_000);

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.REQUESTED);
		assertThat(refund.getStatus().isOpen()).isTrue();
		assertThat(refund.getPaymentId()).isEqualTo(payment.getId());
		assertThat(refund.getAmount()).isEqualTo(40_000);
		assertThat(refund.getRequestedByUserId()).isEqualTo(STAFF);
		assertThat(refund.getCreatedAt()).isEqualTo(NOW);
		assertThat(payment.getRefundedAmount()).isZero();
		assertThat(payment.getPaidAmount()).isEqualTo(100_000);
	}

	@Test
	void theWholeVerifiedNetPaidCanBeRequested() {
		assertThat(request(paid(100_000), 0, 100_000).getAmount()).isEqualTo(100_000);
	}

	@Test
	void oneDongAboveTheRefundableIsRefused() {
		assertExceeds(() -> request(paid(100_000), 0, 100_001));
	}

	@Test
	void openRefundsTakeTheirShareFirst() {
		Payment payment = paid(100_000);

		assertThat(request(payment, 70_000, 30_000).getAmount()).isEqualTo(30_000);
		assertExceeds(() -> request(payment, 70_000, 30_001));
		assertThat(payment.refundableAmount(70_000)).isEqualTo(30_000);
	}

	@Test
	void aPaymentWithNothingVerifiedHasNothingToRefund() {
		Payment unpaid = Payment.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				PaymentMethod.PAY_AT_STORE, PrepaymentRequirement.NOT_REQUIRED, 0, null, 100_000, NOW);

		assertThat(unpaid.refundableAmount(0)).isZero();
		assertExceeds(() -> request(unpaid, 0, 1));
	}

	@Test
	void anAmountIsPositive() {
		assertThatThrownBy(() -> request(paid(100_000), 0, 0)).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void onlyRequestedApprovedAndProcessingAreOpen() {
		assertThat(RefundStatus.REQUESTED.isOpen()).isTrue();
		assertThat(RefundStatus.APPROVED.isOpen()).isTrue();
		assertThat(RefundStatus.PROCESSING.isOpen()).isTrue();
		assertThat(RefundStatus.COMPLETED.isOpen()).isFalse();
		assertThat(RefundStatus.FAILED.isOpen()).isFalse();
		assertThat(RefundStatus.CANCELLED.isOpen()).isFalse();
	}

	private static Refund request(Payment payment, long openRefunds, long amount) {
		return Refund.request(payment, openRefunds, "HYRF0000TEST", amount, RefundMethod.MANUAL_BANK_TRANSFER,
				"CUSTOMER_REQUEST", null, STAFF, NOW);
	}

	private static void assertExceeds(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
		assertThatThrownBy(call).isInstanceOf(DomainException.class)
			.extracting(ex -> ((DomainException) ex).code())
			.isEqualTo(PaymentErrorCode.REFUND_AMOUNT_EXCEEDS_REFUNDABLE);
	}

	private static Payment paid(long amount) {
		Payment payment = Payment.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				PaymentMethod.PAY_AT_STORE, PrepaymentRequirement.NOT_REQUIRED, 0, null, 100_000, NOW);
		payment.received(amount, false, NOW);
		return payment;
	}

}
