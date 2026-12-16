package vn.hayi.shop.payment.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Set;

/**
 * A label of the Payment Review queue (Staff Ops §16.6, API 05 §3.1): a projection of the Payment, not a Payment
 * state. The rules here and the SQL of the queue query ({@code PaymentReviewService.LABEL_SQL}) must say the same
 * thing.
 * Refund labels come with S8.
 */
public enum ReviewLabel {

	/** A Customer reported a transfer (a {@code CUSTOMER_REPORTED} transaction) that Staff have not verified. */
	PENDING_VERIFICATION,
	/** Settlement status {@code PARTIALLY_PAID}. */
	PARTIALLY_PAID,
	/** Workflow state {@code REVIEW_REQUIRED}. */
	REVIEW_REQUIRED,
	/** Due within the expiring window ({@code hayi.payment.review.expiring-window}) with the deposit still missing. */
	PAYMENT_EXPIRING,
	/** Verified net paid above the payable amount. */
	OVERPAYMENT,
	/** A transfer was verified but the deposit is still short. */
	UNDERPAYMENT,
	/** At least one active Staff hold (Decision BJ4, BJ7). */
	STAFF_HOLD;

	/** What the labels are read from: the Payment row and two facts about its transactions. */
	public record Facts(String settlementStatus, String workflowState, long payable, long requiredPrepayment,
			long verifiedNetPaid, Instant paymentDueAt, boolean hasReportedTransfer, boolean hasVerifiedTransfer,
			boolean hasActiveHold) {

		/** Without an active hold. */
		public Facts(String settlementStatus, String workflowState, long payable, long requiredPrepayment,
				long verifiedNetPaid, Instant paymentDueAt, boolean hasReportedTransfer, boolean hasVerifiedTransfer) {
			this(settlementStatus, workflowState, payable, requiredPrepayment, verifiedNetPaid, paymentDueAt,
					hasReportedTransfer, hasVerifiedTransfer, false);
		}

		boolean depositMissing() {
			return this.verifiedNetPaid < this.requiredPrepayment;
		}

	}

	/** @param expiringWindow how long before {@code paymentDueAt} a missing deposit is {@code PAYMENT_EXPIRING} */
	public static Set<ReviewLabel> of(Facts facts, Instant now, Duration expiringWindow) {
		EnumSet<ReviewLabel> labels = EnumSet.noneOf(ReviewLabel.class);
		if (facts.hasReportedTransfer()) {
			labels.add(PENDING_VERIFICATION);
		}
		if ("PARTIALLY_PAID".equals(facts.settlementStatus())) {
			labels.add(PARTIALLY_PAID);
		}
		if ("REVIEW_REQUIRED".equals(facts.workflowState())) {
			labels.add(REVIEW_REQUIRED);
		}
		Instant due = facts.paymentDueAt();
		if (due != null && facts.depositMissing() && due.isAfter(now) && !due.isAfter(now.plus(expiringWindow))) {
			labels.add(PAYMENT_EXPIRING);
		}
		if (facts.verifiedNetPaid() > facts.payable()) {
			labels.add(OVERPAYMENT);
		}
		if (facts.hasVerifiedTransfer() && facts.depositMissing()) {
			labels.add(UNDERPAYMENT);
		}
		if (facts.hasActiveHold()) {
			labels.add(STAFF_HOLD);
		}
		return labels;
	}

}
