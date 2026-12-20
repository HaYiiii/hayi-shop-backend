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
 * The approval step of a Refund (API 05 §3.4, Payment §9.9, Decision G7, BE #185): only a {@code REQUESTED} Refund is
 * approved, adjusted or rejected; an adjusted amount stays within what is refundable besides the Refund itself.
 */
class RefundApprovalTest {

	static final Instant NOW = Instant.parse("2026-12-20T03:00:00Z");

	static final Instant LATER = NOW.plusSeconds(600);

	static final UUID REQUESTER = UUID.randomUUID();

	@Test
	void approvingRecordsWhoAndWhen() {
		Refund refund = requested(paid(100_000), 40_000);
		UUID manager = UUID.randomUUID();

		refund.approve(manager, LATER);

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.APPROVED);
		assertThat(refund.getApprovedByUserId()).isEqualTo(manager);
		assertThat(refund.getApprovedAt()).isEqualTo(LATER);
		assertThat(refund.getUpdatedAt()).isEqualTo(LATER);
	}

	@Test
	void theRequesterMayApproveTheirOwnRefund() {
		Refund refund = requested(paid(100_000), 40_000);

		assertThat(refund.isRequestedBy(REQUESTER)).isTrue();
		refund.approve(REQUESTER, LATER);

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.APPROVED);
		assertThat(refund.isRequestedBy(UUID.randomUUID())).isFalse();
	}

	@Test
	void rejectingCancelsTheRefund() {
		Refund refund = requested(paid(100_000), 40_000);

		refund.reject(LATER);

		assertThat(refund.getStatus()).isEqualTo(RefundStatus.CANCELLED);
		assertThat(refund.getStatus().isOpen()).isFalse();
		assertThat(refund.getApprovedByUserId()).isNull();
	}

	@Test
	void anAdjustedAmountMayUseTheWholeRefundableIncludingItsOwnShare() {
		Payment payment = paid(100_000);
		Refund refund = requested(payment, 40_000);
		// Open refunds: this one (40 000) and another of 50 000.
		long open = 90_000;

		refund.adjust(payment, open, 50_000, LATER);

		assertThat(refund.getAmount()).isEqualTo(50_000);
		assertThat(refund.getUpdatedAt()).isEqualTo(LATER);
		assertExceeds(() -> refund.adjust(payment, 100_000, 50_001, LATER));
	}

	@Test
	void anAmountCanBeLoweredToKeepPartOfTheMoney() {
		Payment payment = paid(100_000);
		Refund refund = requested(payment, 100_000);

		refund.adjust(payment, 100_000, 80_000, LATER);

		assertThat(refund.getAmount()).isEqualTo(80_000);
	}

	@Test
	void anAdjustedAmountIsPositive() {
		Payment payment = paid(100_000);
		Refund refund = requested(payment, 40_000);

		assertThatThrownBy(() -> refund.adjust(payment, 40_000, 0, LATER))
			.isInstanceOf(IllegalArgumentException.class);
	}

	@ParameterizedTest
	@EnumSource(value = RefundStatus.class, names = "REQUESTED", mode = EnumSource.Mode.EXCLUDE)
	void onlyARequestedRefundTakesTheApprovalCommands(RefundStatus status) {
		Payment payment = paid(100_000);
		Refund refund = requested(payment, 40_000);
		// PROCESSING, COMPLETED and FAILED are reached by BE #186: set the state as a loaded row would carry it.
		ReflectionTestUtils.setField(refund, "status", status);

		assertTransition(() -> refund.approve(UUID.randomUUID(), LATER));
		assertTransition(() -> refund.reject(LATER));
		assertTransition(() -> refund.adjust(payment, 40_000, 30_000, LATER));
		assertThat(refund.getStatus()).isEqualTo(status);
	}

	private static void assertTransition(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
		assertThatThrownBy(call).isInstanceOf(DomainException.class)
			.extracting(ex -> ((DomainException) ex).code())
			.isEqualTo(PaymentErrorCode.REFUND_INVALID_TRANSITION);
	}

	private static void assertExceeds(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
		assertThatThrownBy(call).isInstanceOf(DomainException.class)
			.extracting(ex -> ((DomainException) ex).code())
			.isEqualTo(PaymentErrorCode.REFUND_AMOUNT_EXCEEDS_REFUNDABLE);
	}

	private static Refund requested(Payment payment, long amount) {
		return Refund.request(payment, 0, "HYRF0000TEST", amount, RefundMethod.CASH, "CUSTOMER_REQUEST", null,
				REQUESTER, NOW);
	}

	private static Payment paid(long amount) {
		Payment payment = Payment.open(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
				PaymentMethod.PAY_AT_STORE, PrepaymentRequirement.NOT_REQUIRED, 0, null, 100_000, NOW);
		payment.received(amount, false, NOW);
		return payment;
	}

}
