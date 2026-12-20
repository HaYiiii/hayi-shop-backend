package vn.hayi.shop.payment.api;

import java.util.UUID;

/**
 * Refunds of a Payment by Staff (API 05 §3.4, Payment §9.9). The caller has checked the permission at {@code branchId};
 * a Payment of another Branch is unknown here. The caller's transaction must be {@code READ_COMMITTED}: after the
 * Payment lock is granted, the open Refunds read must include what another command just committed.
 */
public interface PaymentRefunds {

	/** The code of the Refund made when a paid Order is cancelled; set by the system only (Decision G6). */
	String ORDER_CANCELLED = "ORDER_CANCELLED";

	/** The reason codes Staff may give (Decision BK1); {@code OTHER} needs a reason text. */
	java.util.Set<String> STAFF_REASON_CODES = java.util.Set.of("CUSTOMER_REQUEST", "OVERPAYMENT", "OUT_OF_STOCK",
			"STORE_ISSUE", "OTHER");

	/**
	 * A new Refund {@code REQUESTED}; the Payment's amounts do not move.
	 * @return the new Refund's id
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND},
	 * {@code REFUND_AMOUNT_EXCEEDS_REFUNDABLE}; {@code VALIDATION_FAILED} for a reason code not of
	 * {@link #STAFF_REASON_CODES}, {@code OTHER} without a reason text, or a reason text too long
	 */
	UUID request(UUID branchId, UUID paymentId, Request input, PaymentSettlements.Actor actor);

	/**
	 * {@code REQUESTED} → {@code APPROVED} (Decision G7: the requester too). The caller has checked step-up.
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND}, {@code REFUND_NOT_FOUND},
	 * {@code REFUND_INVALID_TRANSITION}
	 */
	void approve(UUID branchId, UUID paymentId, UUID refundId, PaymentSettlements.Actor actor);

	/**
	 * A new amount while {@code REQUESTED}.
	 * @param adjustReason required; trimmed
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND}, {@code REFUND_NOT_FOUND},
	 * {@code REFUND_INVALID_TRANSITION}, {@code REFUND_AMOUNT_EXCEEDS_REFUNDABLE}; {@code VALIDATION_FAILED} without a
	 * reason
	 */
	void adjust(UUID branchId, UUID paymentId, UUID refundId, long amount, String adjustReason,
			PaymentSettlements.Actor actor);

	/**
	 * {@code REQUESTED} → {@code CANCELLED}.
	 * @param reason required; trimmed
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND}, {@code REFUND_NOT_FOUND},
	 * {@code REFUND_INVALID_TRANSITION}; {@code VALIDATION_FAILED} without a reason
	 */
	void reject(UUID branchId, UUID paymentId, UUID refundId, String reason, PaymentSettlements.Actor actor);

	/**
	 * @param method {@code MANUAL_BANK_TRANSFER} or {@code CASH}
	 * @param reasonText optional; trimmed
	 */
	record Request(long amount, String method, String reasonCode, String reasonText) {
	}

}
