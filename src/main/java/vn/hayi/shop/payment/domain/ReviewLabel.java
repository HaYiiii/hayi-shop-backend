package vn.hayi.shop.payment.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Set;

/**
 * A label of the Payment Review queue (Staff Ops §16.6, API 05 §3.1): a projection of the Payment, not a Payment
 * state. The rules here and the SQL of the queue query ({@code PaymentReviewService.LABEL_SQL}) must say the same
 * thing. A {@code CANCELLED} or {@code REFUNDED} Payment carries the refund labels only (Decision BK10).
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
	STAFF_HOLD,
	/**
	 * The Payment of a cancelled Order ({@code CANCELLED}, or {@code REFUNDED} once its Refunds completed, Decision
	 * BR5) with a {@code CUSTOMER_REPORTED} transfer Staff have not settled yet (Decision BR2, an exception to BK10):
	 * it stays in the queue until the transfer is verified or rejected.
	 */
	CANCELLED_TRANSFER_PENDING,
	/** A {@code REQUESTED} Refund the system made (G6), waiting for Staff to check the amount (Decision BK3). */
	REFUND_REQUESTED,
	/** A {@code REQUESTED} Refund Staff made, waiting for someone with {@code REFUND_APPROVE} (BK3). */
	REFUND_APPROVAL_REQUIRED,
	/** An {@code APPROVED} or {@code PROCESSING} Refund (BK3). */
	REFUND_PROCESSING;

	/** The labels that come from collecting money: none on a cancelled or refunded Payment (BK10). */
	private static final Set<ReviewLabel> COLLECTION = EnumSet.range(PENDING_VERIFICATION, STAFF_HOLD);

	/** What the open Refunds of a Payment say (BK3). */
	public record OpenRefunds(boolean systemRequested, boolean staffRequested, boolean inProgress) {

		/** No open Refund. */
		public static final OpenRefunds NONE = new OpenRefunds(false, false, false);

	}

	/** What the labels are read from: the Payment row and facts about its transactions, holds and Refunds. */
	public record Facts(String settlementStatus, String workflowState, long payable, long requiredPrepayment,
			long verifiedNetPaid, Instant paymentDueAt, boolean hasReportedTransfer, boolean hasVerifiedTransfer,
			boolean hasActiveHold, OpenRefunds openRefunds, boolean orderCancelled) {

		/** {@code orderCancelled} read from the status: a {@code CANCELLED} Payment only. */
		public Facts(String settlementStatus, String workflowState, long payable, long requiredPrepayment,
				long verifiedNetPaid, Instant paymentDueAt, boolean hasReportedTransfer, boolean hasVerifiedTransfer,
				boolean hasActiveHold, OpenRefunds openRefunds) {
			this(settlementStatus, workflowState, payable, requiredPrepayment, verifiedNetPaid, paymentDueAt,
					hasReportedTransfer, hasVerifiedTransfer, hasActiveHold, openRefunds,
					"CANCELLED".equals(settlementStatus));
		}

		/** Without an open Refund. */
		public Facts(String settlementStatus, String workflowState, long payable, long requiredPrepayment,
				long verifiedNetPaid, Instant paymentDueAt, boolean hasReportedTransfer, boolean hasVerifiedTransfer,
				boolean hasActiveHold) {
			this(settlementStatus, workflowState, payable, requiredPrepayment, verifiedNetPaid, paymentDueAt,
					hasReportedTransfer, hasVerifiedTransfer, hasActiveHold, OpenRefunds.NONE);
		}

		/** Without an active hold or an open Refund. */
		public Facts(String settlementStatus, String workflowState, long payable, long requiredPrepayment,
				long verifiedNetPaid, Instant paymentDueAt, boolean hasReportedTransfer, boolean hasVerifiedTransfer) {
			this(settlementStatus, workflowState, payable, requiredPrepayment, verifiedNetPaid, paymentDueAt,
					hasReportedTransfer, hasVerifiedTransfer, false);
		}

		boolean depositMissing() {
			return this.verifiedNetPaid < this.requiredPrepayment;
		}

		/** Cancelled or refunded: nothing more is collected (Decision BH1, BK8). */
		boolean closed() {
			return "CANCELLED".equals(this.settlementStatus) || "REFUNDED".equals(this.settlementStatus);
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
		if (facts.closed()) {
			labels.removeAll(COLLECTION);
		}
		// Decision BR2, BR5: the Order is cancelled (the Payment CANCELLED, or REFUNDED after it) and a report waits
		if (facts.closed() && facts.orderCancelled() && facts.hasReportedTransfer()) {
			labels.add(CANCELLED_TRANSFER_PENDING);
		}
		OpenRefunds refunds = facts.openRefunds();
		if (refunds.systemRequested()) {
			labels.add(REFUND_REQUESTED);
		}
		if (refunds.staffRequested()) {
			labels.add(REFUND_APPROVAL_REQUIRED);
		}
		if (refunds.inProgress()) {
			labels.add(REFUND_PROCESSING);
		}
		return labels;
	}

}
