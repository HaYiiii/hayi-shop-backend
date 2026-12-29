package vn.hayi.shop.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;

import vn.hayi.shop.shared.error.DomainException;

/**
 * Paying a Refund back (API 05 §3.4, Payment §9.9, Decisions BK6–BK7, BE #186): {@code APPROVED → PROCESSING →
 * COMPLETED | FAILED}; only {@code COMPLETED} adds to the refunded amount, and the settlement status follows it.
 */
class RefundProcessingTest {

	static final Instant NOW = Instant.parse("2026-12-20T03:00:00Z");

	static final Instant LATER = NOW.plusSeconds(600);

	static final UUID EVIDENCE = UUID.randomUUID();

	@Test
	void anApprovedRefundStartsProcessing() {
		Refund refund = approved(paid(100_000, 100_000), 40_000);

		refund.startProcessing(LATER);

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.PROCESSING);
		assertThat(refund.getStatus().isOpen()).isTrue();
		assertThat(refund.getUpdatedAt()).isEqualTo(LATER);
	}

	@Test
	void completingRecordsTheEvidenceAndAddsToTheRefundedAmount() {
		Payment payment = paid(100_000, 100_000);
		Refund refund = processing(payment, 40_000);

		refund.complete(payment, "FT2612200001", EVIDENCE, LATER);

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.COMPLETED);
		assertThat(refund.getStatus().isOpen()).isFalse();
		assertThat(refund.getProviderReference()).isEqualTo("FT2612200001");
		assertThat(refund.getEvidenceObjectId()).isEqualTo(EVIDENCE);
		assertThat(refund.getCompletedAt()).isEqualTo(LATER);
		assertThat(payment.getRefundedAmount()).isEqualTo(40_000);
		assertThat(payment.getPaidAmount()).isEqualTo(100_000);
		assertThat(payment.getUpdatedAt()).isEqualTo(LATER);
	}

	@Test
	void aFailedRefundPaysNothingBackAndIsNoLongerOpen() {
		Payment payment = paid(100_000, 100_000);
		Refund refund = processing(payment, 40_000);

		refund.fail("Sai số tài khoản", LATER);

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.FAILED);
		assertThat(refund.getFailReason()).isEqualTo("Sai số tài khoản");
		assertThat(refund.getStatus().isOpen()).isFalse();
		assertThat(refund.getCompletedAt()).isNull();
		assertThat(payment.getRefundedAmount()).isZero();
		assertThat(payment.refundableAmount(0)).isEqualTo(100_000);
	}

	@Test
	void everythingPaidBackIsRefunded() {
		Payment payment = paid(100_000, 100_000);

		processing(payment, 100_000).complete(payment, null, EVIDENCE, LATER);

		assertThat(payment.getSettlementStatus()).isEqualTo(SettlementStatus.REFUNDED);
	}

	@Test
	void partOfThePriceGivenBackIsPartiallyRefunded() {
		Payment payment = paid(100_000, 100_000);

		processing(payment, 30_000).complete(payment, null, EVIDENCE, LATER);

		assertThat(payment.getSettlementStatus()).isEqualTo(SettlementStatus.PARTIALLY_REFUNDED);
		assertThat(payment.getRefundedAmount()).isEqualTo(30_000);
	}

	@Test
	void givingBackOnlyAnOverpaymentKeepsThePaymentPaid() {
		Payment payment = paid(100_000, 120_000);

		processing(payment, 20_000).complete(payment, null, EVIDENCE, LATER);

		assertThat(payment.getSettlementStatus()).isEqualTo(SettlementStatus.PAID);
		assertThat(payment.getRefundedAmount()).isEqualTo(20_000);
	}

	@Test
	void aSecondRefundTakesAPartiallyRefundedPaymentToRefunded() {
		Payment payment = paid(100_000, 100_000);
		processing(payment, 30_000).complete(payment, null, EVIDENCE, NOW);

		processing(payment, 70_000).complete(payment, null, EVIDENCE, LATER);

		assertThat(payment.getSettlementStatus()).isEqualTo(SettlementStatus.REFUNDED);
		assertThat(payment.getRefundedAmount()).isEqualTo(100_000);
	}

	@Test
	void aCancelledPaymentHoldingMoneyIsRefundedOnceAllIsGivenBack() {
		Payment payment = paid(100_000, 100_000);
		// Decision G6 cancels the Payment and leaves the money in it until the Refund is done.
		assertThat(payment.cancelForOrder(NOW)).isTrue();

		processing(payment, 100_000).complete(payment, null, EVIDENCE, LATER);

		assertThat(payment.getSettlementStatus()).isEqualTo(SettlementStatus.REFUNDED);
	}

	@Test
	void aCancelledPaymentThatKeepsPartOfTheMoneyStaysCancelled() {
		Payment payment = paid(100_000, 100_000);
		payment.cancelForOrder(NOW);

		processing(payment, 60_000).complete(payment, null, EVIDENCE, LATER);

		// Decision BK8: not PARTIALLY_REFUNDED, so it does not come back to the review queue; the 40 000 kept shows.
		assertThat(payment.getSettlementStatus()).isEqualTo(SettlementStatus.CANCELLED);
		assertThat(payment.getPaidAmount() - payment.getRefundedAmount()).isEqualTo(40_000);
	}

	@Test
	void cancellingTwiceChangesNothing() {
		Payment payment = paid(100_000, 100_000);
		payment.cancelForOrder(NOW);

		assertThat(payment.cancelForOrder(LATER)).isFalse();
		assertThat(payment.getUpdatedAt()).isEqualTo(NOW);
	}

	@Test
	void aRefundTheSystemAskedForIsNotRejected() {
		Refund system = Refund.request(paid(100_000, 100_000), 0, "HYRF0000TEST", 100_000, RefundMethod.CASH,
				"ORDER_CANCELLED", null, null, NOW);

		assertTransition(() -> system.reject(LATER));
		assertThat(system.getStatus()).isEqualTo(RefundStatus.REQUESTED);
	}

	@Test
	void aRefundStaffAskedForIsRejected() {
		Refund staff = in(paid(100_000, 100_000), RefundStatus.REQUESTED);

		staff.reject(LATER);

		assertThat(staff.getStatus()).isEqualTo(RefundStatus.CANCELLED);
	}

	@ParameterizedTest
	@EnumSource(value = RefundStatus.class, names = "APPROVED", mode = EnumSource.Mode.EXCLUDE)
	void onlyAnApprovedRefundStartsProcessing(RefundStatus status) {
		Refund refund = in(paid(100_000, 100_000), status);

		assertTransition(() -> refund.startProcessing(LATER));
		assertThat(refund.getStatus()).isEqualTo(status);
	}

	@ParameterizedTest
	@EnumSource(value = RefundStatus.class, names = "PROCESSING", mode = EnumSource.Mode.EXCLUDE)
	void onlyAProcessingRefundCompletesOrFails(RefundStatus status) {
		Payment payment = paid(100_000, 100_000);
		Refund refund = in(payment, status);

		assertTransition(() -> refund.complete(payment, null, EVIDENCE, LATER));
		assertTransition(() -> refund.fail("Thôi", LATER));
		assertThat(refund.getStatus()).isEqualTo(status);
		assertThat(payment.getRefundedAmount()).isZero();
	}

	private static void assertTransition(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
		assertThatThrownBy(call).isInstanceOf(DomainException.class)
			.extracting(ex -> ((DomainException) ex).code())
			.isEqualTo(PaymentErrorCode.REFUND_INVALID_TRANSITION);
	}

	private static Refund in(Payment payment, RefundStatus status) {
		Refund refund = Refund.request(payment, 0, "HYRF0000TEST", 40_000, RefundMethod.CASH, "CUSTOMER_REQUEST",
				null, UUID.randomUUID(), NOW);
		ReflectionTestUtils.setField(refund, "status", status);
		return refund;
	}

	private static Refund approved(Payment payment, long amount) {
		Refund refund = Refund.request(payment, 0, "HYRF0000TEST", amount, RefundMethod.CASH, "CUSTOMER_REQUEST",
				null, UUID.randomUUID(), NOW);
		refund.approve(UUID.randomUUID(), NOW);
		return refund;
	}

	private static Refund processing(Payment payment, long amount) {
		Refund refund = approved(payment, amount);
		refund.startProcessing(NOW);
		return refund;
	}

	private static Payment paid(long payable, long paid) {
		Payment payment = Payment.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				PaymentMethod.PAY_AT_STORE, PrepaymentRequirement.NOT_REQUIRED, 0, null, payable, NOW);
		payment.received(paid, false, NOW);
		return payment;
	}

}
