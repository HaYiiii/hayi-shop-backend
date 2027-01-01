package vn.hayi.shop.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;

import org.junit.jupiter.api.Test;

import vn.hayi.shop.payment.domain.ReviewLabel.Facts;
import vn.hayi.shop.payment.domain.ReviewLabel.OpenRefunds;

/** The Payment Review labels (Staff Ops §16.6, API 05 §3.1, Decision BH): a projection, never stored. */
class ReviewLabelTest {

	static final Instant NOW = Instant.parse("2026-12-15T03:00:00Z");

	/** The default {@code hayi.payment.review.expiring-window}. */
	static final Duration WINDOW = Duration.ofMinutes(5);

	/** 140 000 ₫ payable, 50 000 ₫ deposit, nothing paid, due in an hour, nothing reported. */
	static final Facts QUIET = new Facts("UNPAID", "NONE", 140_000, 50_000, 0, NOW.plus(Duration.ofHours(1)), false,
			false);

	@Test
	void aQuietPaymentHasNoLabel() {
		assertThat(labels(QUIET)).isEmpty();
	}

	@Test
	void aReportedTransferWaitsForVerification() {
		assertThat(labels(reported(QUIET))).containsExactly(ReviewLabel.PENDING_VERIFICATION);
	}

	@Test
	void aPaymentInReviewIsReviewRequiredAndStillPendingWhenReported() {
		Facts review = new Facts("UNPAID", "REVIEW_REQUIRED", 140_000, 50_000, 0, NOW.minusSeconds(60), true, false);

		assertThat(labels(review)).containsExactly(ReviewLabel.PENDING_VERIFICATION, ReviewLabel.REVIEW_REQUIRED);
	}

	@Test
	void partiallyPaidFollowsTheSettlementStatus() {
		Facts partial = new Facts("PARTIALLY_PAID", "NONE", 140_000, 50_000, 50_000, null, false, true);

		assertThat(labels(partial)).containsExactly(ReviewLabel.PARTIALLY_PAID);
	}

	@Test
	void aDueTimeWithinTheWindowWithTheDepositMissingIsExpiring() {
		assertThat(labels(due(QUIET, WINDOW))).containsExactly(ReviewLabel.PAYMENT_EXPIRING);
		assertThat(labels(due(QUIET, WINDOW.plusSeconds(1)))).isEmpty();
		assertThat(labels(due(QUIET, Duration.ZERO))).as("past due is review, not expiring").isEmpty();
		assertThat(ReviewLabel.of(due(QUIET, Duration.ofMinutes(20)), NOW, Duration.ofMinutes(30)))
			.as("the window is configured").containsExactly(ReviewLabel.PAYMENT_EXPIRING);
		Facts deposited = new Facts("PARTIALLY_PAID", "NONE", 140_000, 50_000, 50_000, NOW.plus(Duration.ofMinutes(2)),
				false, true);
		assertThat(labels(deposited)).doesNotContain(ReviewLabel.PAYMENT_EXPIRING);
	}

	@Test
	void moreThanPayableIsAnOverpayment() {
		Facts over = new Facts("PAID", "NONE", 140_000, 50_000, 150_000, null, false, true);

		assertThat(labels(over)).containsExactly(ReviewLabel.OVERPAYMENT);
	}

	@Test
	void aVerifiedTransferShortOfTheDepositIsAnUnderpayment() {
		Facts under = new Facts("PARTIALLY_PAID", "NONE", 140_000, 50_000, 30_000, null, false, true);

		assertThat(labels(under)).containsExactly(ReviewLabel.PARTIALLY_PAID, ReviewLabel.UNDERPAYMENT);
	}

	@Test
	void aMetDepositWithTheRestDueAtTheCounterIsNotUnderpaid() {
		Facts deposited = new Facts("PARTIALLY_PAID", "NONE", 140_000, 50_000, 50_000, null, false, true);

		assertThat(labels(deposited)).doesNotContain(ReviewLabel.UNDERPAYMENT);
	}

	@Test
	void paymentsWithoutADepositAreNeverExpiringOrShort() {
		Facts noDeposit = new Facts("UNPAID", "NONE", 140_000, 0, 0, NOW.plus(Duration.ofMinutes(2)), false, false);

		assertThat(labels(noDeposit)).isEmpty();
	}

	@Test
	void aSystemRefundWaitsForStaffAndAStaffRefundForApproval() {
		assertThat(labels(refunds(QUIET, new OpenRefunds(true, false, false))))
			.containsExactly(ReviewLabel.REFUND_REQUESTED);
		assertThat(labels(refunds(QUIET, new OpenRefunds(false, true, false))))
			.containsExactly(ReviewLabel.REFUND_APPROVAL_REQUIRED);
	}

	@Test
	void anApprovedOrProcessingRefundIsInProgress() {
		assertThat(labels(refunds(QUIET, new OpenRefunds(false, false, true))))
			.containsExactly(ReviewLabel.REFUND_PROCESSING);
	}

	@Test
	void refundLabelsSitBesideTheCollectionLabels() {
		Facts over = new Facts("PAID", "NONE", 140_000, 50_000, 150_000, null, false, true);

		assertThat(labels(refunds(over, new OpenRefunds(false, true, false))))
			.containsExactly(ReviewLabel.OVERPAYMENT, ReviewLabel.REFUND_APPROVAL_REQUIRED);
	}

	@Test
	void aCancelledOrRefundedPaymentCarriesOnlyItsRefundLabels() {
		Facts cancelled = new Facts("CANCELLED", "REVIEW_REQUIRED", 140_000, 50_000, 30_000, null, false, true, true);
		Facts refunded = new Facts("REFUNDED", "NONE", 140_000, 50_000, 0, null, false, true);

		assertThat(labels(cancelled)).as("nothing is collected on a cancelled Payment (BK10)").isEmpty();
		assertThat(labels(refunds(cancelled, new OpenRefunds(true, false, false))))
			.containsExactly(ReviewLabel.REFUND_REQUESTED);
		assertThat(labels(refunds(refunded, new OpenRefunds(false, false, true))))
			.containsExactly(ReviewLabel.REFUND_PROCESSING);
	}

	@Test
	void aReportedTransferOfACancelledPaymentWaitsAsCancelledTransferPending() {
		Facts cancelled = new Facts("CANCELLED", "PENDING_VERIFICATION", 140_000, 50_000, 0, null, true, false, true);
		Facts refunded = new Facts("REFUNDED", "NONE", 140_000, 50_000, 0, null, true, true);

		assertThat(labels(cancelled)).as("Decision BR2, not PENDING_VERIFICATION or STAFF_HOLD")
			.containsExactly(ReviewLabel.CANCELLED_TRANSFER_PENDING);
		assertThat(labels(refunded)).as("BR2 is for CANCELLED only").isEmpty();
	}

	private static Set<ReviewLabel> labels(Facts facts) {
		return ReviewLabel.of(facts, NOW, WINDOW);
	}

	private static Facts reported(Facts facts) {
		return new Facts(facts.settlementStatus(), facts.workflowState(), facts.payable(), facts.requiredPrepayment(),
				facts.verifiedNetPaid(), facts.paymentDueAt(), true, facts.hasVerifiedTransfer());
	}

	private static Facts refunds(Facts facts, OpenRefunds open) {
		return new Facts(facts.settlementStatus(), facts.workflowState(), facts.payable(), facts.requiredPrepayment(),
				facts.verifiedNetPaid(), facts.paymentDueAt(), facts.hasReportedTransfer(), facts.hasVerifiedTransfer(),
				facts.hasActiveHold(), open);
	}

	private static Facts due(Facts facts, Duration in) {
		return new Facts(facts.settlementStatus(), facts.workflowState(), facts.payable(), facts.requiredPrepayment(),
				facts.verifiedNetPaid(), NOW.plus(in), facts.hasReportedTransfer(), facts.hasVerifiedTransfer());
	}

}
