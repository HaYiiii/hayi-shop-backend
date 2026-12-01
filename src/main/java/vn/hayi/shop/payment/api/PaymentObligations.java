package vn.hayi.shop.payment.api;

import java.time.Instant;
import java.util.UUID;

/**
 * Opens the Payment obligation of a new Order (Payment §9.5–§9.6, AGGREGATE-MAP T1), in the caller's transaction.
 * Order and Payment talk only through this port; the Order status never carries the payment state (Order §7.5).
 * Implemented by the Payment module.
 */
public interface PaymentObligations {

	/**
	 * A {@code PAY_AT_STORE} Payment of {@code payableAmount}: nothing to prepay, {@code UNPAID}, no due time (S5 only
	 * offers this method, Decision BA5).
	 */
	PaymentSummary openPayAtStore(UUID orderId, UUID branchId, UUID payerCustomerId, long payableAmount);

	/**
	 * The Order was cancelled (AGGREGATE-MAP T5): a Payment with nothing collected becomes {@code CANCELLED}, in the
	 * caller's transaction. A Payment that collected money needs a Refund (Decision G6, S8); until then it is refused.
	 * @throws IllegalStateException when money was collected
	 */
	void cancelForOrder(UUID orderId);

	/**
	 * What a Customer sees of a Payment (API 03 §3).
	 * @param paymentDueAt {@code null} for {@code PAY_AT_STORE}
	 */
	record PaymentSummary(UUID paymentId, String method, String settlementStatus, long requiredPrepaymentAmount,
			Instant paymentDueAt) {
	}

}
