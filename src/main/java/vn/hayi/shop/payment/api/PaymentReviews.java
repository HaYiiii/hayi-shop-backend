package vn.hayi.shop.payment.api;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What Staff read to review the Payments of a Branch (API 05 §3.1–§3.2, BE #161). The Order context serves it, since
 * the queue shows Order fields too; the caller has checked {@code PAYMENT_VIEW} at {@code branchId}. A Payment of
 * another Branch is unknown here.
 */
public interface PaymentReviews {

	/**
	 * The Payments of the Branch with at least one label (or {@code label}), by {@code paymentDueAt} (none last),
	 * then creation. Three queries whatever the page size.
	 */
	ReviewPage queue(UUID branchId, String label, int page, int size);

	/**
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND}
	 */
	StaffPayment payment(UUID branchId, UUID paymentId);

	/**
	 * A short-lived signed URL of the transaction's evidence (API 06 §2).
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND},
	 * {@code PAYMENT_TRANSACTION_NOT_FOUND}, {@code PAYMENT_EVIDENCE_NOT_FOUND}
	 */
	EvidenceLink evidence(UUID branchId, UUID paymentId, UUID transactionId);

	/**
	 * A short-lived signed URL of the evidence linked when the Refund was completed (API 05 §3.4, BH8, BE #203).
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND}, {@code REFUND_NOT_FOUND},
	 * {@code PAYMENT_EVIDENCE_NOT_FOUND} when it has none or it is no longer usable
	 */
	EvidenceLink refundEvidence(UUID branchId, UUID paymentId, UUID refundId);

	record ReviewPage(List<ReviewItem> items, long totalItems) {
	}

	record ReviewItem(UUID paymentId, UUID orderId, List<String> labels, String method,
			long requiredPrepaymentAmount, long verifiedNetPaidAmount, List<ReportedTransaction> reportedTransactions,
			Instant paymentDueAt, OpenRefund openRefund) {
	}

	/**
	 * The oldest open Refund of a queue row (API 05 §3.1, BE #231).
	 * @param requestedByUserId null for a SYSTEM refund (G6)
	 * @param openRefundCount the Payment's open refunds, this one included
	 */
	record OpenRefund(UUID refundId, long amount, String status, String method, UUID requestedByUserId,
			Instant createdAt, UUID approvedByUserId, Instant approvedAt, int openRefundCount) {
	}

	/** @param evidenceUsedElsewhere the same evidence is linked to a transaction of another Payment */
	record ReportedTransaction(UUID transactionId, String transactionCode, long amount, Instant reportedAt,
			boolean hasEvidence, boolean evidenceUsedElsewhere) {
	}

	/** API 05 §1 as Staff see it. */
	record StaffPayment(UUID paymentId, UUID orderId, UUID branchId, String method, String prepaymentRequirement,
			long payableAmount, long requiredPrepaymentAmount, long paidAmount, long refundedAmount,
			long verifiedNetPaidAmount, long outstandingAmount, long refundableAmount, String settlementStatus,
			String workflowState, Instant paymentDueAt, List<String> labels, List<StaffTransaction> transactions,
			List<StaffHold> holds, List<StaffRefund> refunds, long version) {
	}

	/**
	 * A Refund of the Payment, as Staff see it (API 05 §3.4, BK4).
	 * @param processingStartedAt when start-processing ran (BK7); {@code null} before
	 * @param failReason why paying back failed; only when {@code FAILED}
	 * @param hasEvidence whether evidence is linked (only on {@code COMPLETED}); open it with
	 * {@link PaymentReviews#refundEvidence}
	 */
	record StaffRefund(UUID refundId, String refundCode, long amount, String status, String method, String reasonCode,
			String reasonText, String providerReference, UUID requestedByUserId, UUID approvedByUserId,
			Instant createdAt, Instant approvedAt, Instant processingStartedAt, Instant completedAt, String failReason,
			boolean hasEvidence) {
	}

	/** An active Staff hold (Decision BJ7). */
	record StaffHold(UUID holdId, String reason, Instant holdUntil, UUID heldByUserId, Instant createdAt) {
	}

	record StaffTransaction(UUID transactionId, String transactionCode, String method, long amount, String status,
			Instant customerReportedAt, Instant verifiedAt, Instant expiresAt, boolean hasEvidence,
			String providerReference, String failureReason, Long receivedAmount) {
	}

	record EvidenceLink(URI url, Instant expiresAt) {
	}

}
