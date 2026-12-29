package vn.hayi.shop.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import vn.hayi.shop.shared.error.DomainException;

/**
 * Staff settle a Payment (Payment §9.3, §9.7, §9.11, API 05 §3.2, BE #162): verified money is added exactly, the
 * settlement status follows the verified net paid, and the workflow state says whether anything still waits.
 */
class PaymentSettlementTest {

	static final Instant NOW = Instant.parse("2026-12-15T03:00:00Z");

	@Test
	void receivingLessThanPayableIsPartiallyPaid() {
		Payment payment = qr(50_000);

		payment.received(30_000, false, NOW);

		assertThat(payment.getPaidAmount()).isEqualTo(30_000);
		assertThat(payment.getSettlementStatus()).isEqualTo(SettlementStatus.PARTIALLY_PAID);
		assertThat(payment.prepaymentSatisfied()).isFalse();
	}

	@Test
	void receivingThePayableOrMoreIsPaid() {
		Payment exact = qr(50_000);
		exact.received(140_000, false, NOW);
		Payment over = qr(50_000);
		over.received(150_000, false, NOW);

		assertThat(exact.getSettlementStatus()).isEqualTo(SettlementStatus.PAID);
		assertThat(over.getSettlementStatus()).isEqualTo(SettlementStatus.PAID);
		assertThat(over.getPaidAmount()).isEqualTo(150_000);
	}

	@Test
	void receiptsAddUp() {
		Payment payment = qr(50_000);
		payment.received(50_000, false, NOW);
		payment.received(90_000, false, NOW);

		assertThat(payment.getPaidAmount()).isEqualTo(140_000);
		assertThat(payment.getSettlementStatus()).isEqualTo(SettlementStatus.PAID);
	}

	@Test
	void aTransferStillReportedKeepsThePaymentPending() {
		Payment payment = qr(50_000);
		payment.transferReported(NOW);

		payment.received(50_000, true, NOW);

		assertThat(payment.getWorkflowState()).isEqualTo("PENDING_VERIFICATION");
		payment.received(10_000, false, NOW);
		assertThat(payment.getWorkflowState()).isEqualTo("NONE");
	}

	@Test
	void reviewEndsOnceTheDepositIsMet() {
		Payment payment = qr(50_000);
		payment.reviewRequired(NOW.minusSeconds(60), Duration.ofMinutes(30));

		payment.received(20_000, false, NOW);
		assertThat(payment.getWorkflowState()).isEqualTo("REVIEW_REQUIRED");

		payment.received(30_000, false, NOW);
		assertThat(payment.getWorkflowState()).isEqualTo("NONE");
		assertThat(payment.getReviewExpiresAt()).isNull();
	}

	@Test
	void aRejectedTransferLeavesNothingWaiting() {
		Payment payment = qr(50_000);
		payment.transferReported(NOW);

		payment.transfersSettled(false, NOW);

		assertThat(payment.getWorkflowState()).isEqualTo("NONE");
		assertThat(payment.getPaidAmount()).isZero();
		assertThat(payment.getSettlementStatus()).isEqualTo(SettlementStatus.UNPAID);
	}

	@Test
	void aCancelledPaymentTakesNoMoney() {
		Payment payment = qr(50_000);
		payment.cancelForOrder(NOW);

		assertThatThrownBy(() -> payment.received(10_000, false, NOW)).isInstanceOf(DomainException.class)
			.extracting(ex -> ((DomainException) ex).code())
			.isEqualTo(PaymentErrorCode.PAYMENT_TRANSACTION_INVALID_STATE);
	}

	@Test
	void cancellingTheOrderOfAFullyRefundedPaymentKeepsItRefunded() {
		Payment payment = qr(50_000);
		payment.received(50_000, false, NOW);
		payment.refundCompleted(50_000, NOW);

		assertThat(payment.cancelForOrder(NOW)).as("nothing is left to give back (BK6, BK8)").isFalse();
		assertThat(payment.getSettlementStatus()).isEqualTo(SettlementStatus.REFUNDED);
	}

	@Test
	void aRefundOnAnOrderThatGoesOnLeavesNothingOutstanding() {
		Payment payment = qr(50_000);
		payment.received(140_000, false, NOW);

		payment.refundCompleted(20_000, NOW);

		assertThat(payment.getOutstandingAmount()).as("a refund never makes the customer owe again (BL1)").isZero();
	}

	@Test
	void anUnderpaidOrderWithARefundStillOwesOnlyWhatWasNeverPaid() {
		Payment payment = qr(50_000);
		payment.received(100_000, false, NOW);

		payment.refundCompleted(20_000, NOW);

		assertThat(payment.getOutstandingAmount()).isEqualTo(40_000);
	}

	@Test
	void refundingAnOverpaymentLeavesNothingOutstanding() {
		Payment payment = qr(50_000);
		payment.received(150_000, false, NOW);

		payment.refundCompleted(10_000, NOW);

		assertThat(payment.getOutstandingAmount()).isZero();
	}

	@Test
	void noDepositIsAlwaysSatisfied() {
		Payment payment = Payment.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				PaymentMethod.PAY_AT_STORE, PrepaymentRequirement.NOT_REQUIRED, 0, null, 140_000, NOW);

		assertThat(payment.prepaymentSatisfied()).isTrue();
	}

	// --- transactions -------------------------------------------------------------------------------------------

	@Test
	void aReportedOrLateTransferIsVerifiedWithWhatArrived() {
		PaymentTransaction reported = transaction();
		reported.reportTransferred(null, NOW.plusSeconds(60));
		PaymentTransaction late = transaction();
		late.expireIfLapsed(NOW.plus(Duration.ofHours(1)));
		UUID staff = UUID.randomUUID();

		reported.verify(45_000, "FT1", staff, NOW.plusSeconds(120));
		late.verify(50_000, "FT2", staff, NOW.plus(Duration.ofHours(2)));

		assertThat(reported.getStatus()).isEqualTo(TransactionStatus.SUCCEEDED);
		assertThat(reported.getReceivedAmount()).isEqualTo(45_000);
		assertThat(reported.getAmount()).as("the expected amount stays").isEqualTo(50_000);
		assertThat(reported.getProviderReference()).isEqualTo("FT1");
		assertThat(reported.getVerifiedAt()).isEqualTo(NOW.plusSeconds(120));
		assertThat(late.getStatus()).isEqualTo(TransactionStatus.SUCCEEDED);
	}

	@Test
	void aSettledTransactionIsNotVerifiedOrRejectedAgain() {
		PaymentTransaction verified = transaction();
		verified.verify(50_000, "FT1", UUID.randomUUID(), NOW);
		PaymentTransaction rejected = transaction();
		rejected.reject("Không thấy tiền về", NOW);

		assertThatThrownBy(() -> verified.verify(50_000, "FT9", UUID.randomUUID(), NOW))
			.isInstanceOf(DomainException.class);
		assertThatThrownBy(() -> verified.reject("x", NOW)).isInstanceOf(DomainException.class);
		assertThatThrownBy(() -> rejected.verify(50_000, "FT9", UUID.randomUUID(), NOW))
			.isInstanceOf(DomainException.class);
		assertThat(rejected.getStatus()).isEqualTo(TransactionStatus.FAILED);
		assertThat(rejected.getFailureReason()).isEqualTo("Không thấy tiền về");
	}

	@Test
	void anExpiredTransferIsNotRejected() {
		PaymentTransaction late = transaction();
		late.expireIfLapsed(NOW.plus(Duration.ofHours(1)));

		assertThatThrownBy(() -> late.reject("x", NOW)).isInstanceOf(DomainException.class);
	}

	@Test
	void aCounterCollectionIsSucceededAtOnce() {
		UUID staff = UUID.randomUUID();
		PaymentTransaction cash = PaymentTransaction.collected(UUID.randomUUID(), "HYCOLABCDEFGH",
				PaymentMethod.PAY_AT_STORE, 140_000, null, staff, NOW);

		assertThat(cash.getStatus()).isEqualTo(TransactionStatus.SUCCEEDED);
		assertThat(cash.getAmount()).isEqualTo(140_000);
		assertThat(cash.getReceivedAmount()).isEqualTo(140_000);
		assertThat(cash.getVerifiedAt()).isEqualTo(NOW);
		assertThat(cash.getExpiresAt()).isNull();
	}

	private static Payment qr(long deposit) {
		return Payment.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), PaymentMethod.MANUAL_QR_TRANSFER,
				PrepaymentRequirement.PARTIAL_PREPAYMENT_REQUIRED, deposit, 15, 140_000, NOW);
	}

	private static PaymentTransaction transaction() {
		return PaymentTransaction.qr(UUID.randomUUID(), "HYPAYABCDEFGH", 50_000, NOW.plus(Duration.ofMinutes(30)),
				NOW);
	}

}
