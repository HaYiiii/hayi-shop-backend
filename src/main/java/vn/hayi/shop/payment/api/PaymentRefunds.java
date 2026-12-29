package vn.hayi.shop.payment.api;

import java.util.UUID;

import vn.hayi.shop.shared.concurrency.ExpectedVersion;

/**
 * Refunds of a Payment by Staff (API 05 §3.4, Payment §9.9). The caller has checked the permission at {@code branchId};
 * a Payment of another Branch is unknown here. The caller's transaction must be {@code READ_COMMITTED}: after the
 * Payment lock is granted, the open Refunds read must include what another command just committed.
 * <p>
 * Every command on an existing Refund takes the {@code expected} Payment version from {@code If-Match} (API README §8,
 * Decision O5, BE #205): {@code null} when not sent; otherwise checked under the Payment lock before anything changes,
 * {@code VERSION_CONFLICT} when stale, so Staff never approve an amount someone else just adjusted.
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
	void approve(UUID branchId, UUID paymentId, UUID refundId, ExpectedVersion expected,
			PaymentSettlements.Actor actor);

	/**
	 * A new amount and/or method while {@code REQUESTED} (Decision BK9).
	 * @param amount {@code null} → unchanged
	 * @param method {@code MANUAL_BANK_TRANSFER} or {@code CASH}; {@code null} → unchanged
	 * @param adjustReason required; trimmed
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND}, {@code REFUND_NOT_FOUND},
	 * {@code REFUND_INVALID_TRANSITION}, {@code REFUND_AMOUNT_EXCEEDS_REFUNDABLE}; {@code VALIDATION_FAILED} without a
	 * reason or with neither {@code amount} nor {@code method}
	 */
	void adjust(UUID branchId, UUID paymentId, UUID refundId, Long amount, String method, String adjustReason,
			ExpectedVersion expected, PaymentSettlements.Actor actor);

	/**
	 * {@code REQUESTED} → {@code CANCELLED}.
	 * @param reason required; trimmed
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND}, {@code REFUND_NOT_FOUND},
	 * {@code REFUND_INVALID_TRANSITION}; {@code VALIDATION_FAILED} without a reason
	 */
	void reject(UUID branchId, UUID paymentId, UUID refundId, String reason, ExpectedVersion expected,
			PaymentSettlements.Actor actor);

	/**
	 * {@code APPROVED} → {@code PROCESSING} (Decision BK7).
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND}, {@code REFUND_NOT_FOUND},
	 * {@code REFUND_INVALID_TRANSITION}
	 */
	void startProcessing(UUID branchId, UUID paymentId, UUID refundId, ExpectedVersion expected,
			PaymentSettlements.Actor actor);

	/**
	 * {@code PROCESSING} → {@code COMPLETED}: the money is back with the Customer, the Payment's refunded amount and
	 * settlement move (Decisions BK6–BK7), and {@code RefundCompleted} is written.
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND}, {@code REFUND_NOT_FOUND},
	 * {@code REFUND_INVALID_TRANSITION}; {@code VALIDATION_FAILED} for evidence that is not a usable
	 * {@code REFUND_EVIDENCE}, or a provider reference missing for a bank transfer or too long
	 */
	void complete(UUID branchId, UUID paymentId, UUID refundId, Completion input, ExpectedVersion expected,
			PaymentSettlements.Actor actor);

	/**
	 * {@code PROCESSING} → {@code FAILED}, final; its amount is refundable again.
	 * @param reason required; trimmed
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND}, {@code REFUND_NOT_FOUND},
	 * {@code REFUND_INVALID_TRANSITION}; {@code VALIDATION_FAILED} without a reason
	 */
	void fail(UUID branchId, UUID paymentId, UUID refundId, String reason, ExpectedVersion expected,
			PaymentSettlements.Actor actor);

	/**
	 * @param providerReference the bank's reference; required for {@code MANUAL_BANK_TRANSFER}, optional for
	 * {@code CASH}; trimmed
	 * @param evidenceObjectId a Staff {@code REFUND_EVIDENCE} upload, {@code ACTIVE} and on no other Refund
	 */
	record Completion(String providerReference, UUID evidenceObjectId) {
	}

	/**
	 * @param method {@code MANUAL_BANK_TRANSFER} or {@code CASH}
	 * @param reasonText optional; trimmed
	 */
	record Request(long amount, String method, String reasonCode, String reasonText) {
	}

}
