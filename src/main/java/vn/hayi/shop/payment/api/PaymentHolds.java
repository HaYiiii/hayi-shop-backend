package vn.hayi.shop.payment.api;

import java.time.Instant;
import java.util.UUID;

/**
 * Staff holds on a Payment of a Branch (API 05 §3.3, Payment §9.8, Decision BJ). Each command locks the Payment and
 * records the business audit and the {@code PaymentChanged} outbox event in the caller's transaction. The caller has
 * checked {@code PAYMENT_HOLD} at {@code branchId}. A hold only pauses the review auto-cancel.
 */
public interface PaymentHolds {

	/**
	 * A hold until {@code holdUntil} (Decision BJ5).
	 * @throws vn.hayi.shop.shared.error.RuleViolationsException {@code VALIDATION_FAILED}: {@code reason} blank or
	 * longer than 500 after trimming, {@code holdUntil} not after now
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND};
	 * {@code PAYMENT_TRANSACTION_INVALID_STATE} when the Payment is paid, cancelled or refunded
	 * @return the new hold's id
	 */
	UUID place(UUID branchId, UUID paymentId, String reason, Instant holdUntil, PaymentSettlements.Actor actor);

	/**
	 * Ends an active hold now (Decision BJ6); one already released or past its {@code holdUntil} is left as it is.
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND}, {@code PAYMENT_HOLD_NOT_FOUND}
	 */
	void release(UUID branchId, UUID paymentId, UUID holdId, PaymentSettlements.Actor actor);

}
