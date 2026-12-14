package vn.hayi.shop.payment.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Opens the Payment obligation of a new Order (Payment §9.5–§9.6, AGGREGATE-MAP T1), in the caller's transaction.
 * Order and Payment talk only through this port; the Order status never carries the payment state (Order §7.5).
 * Implemented by the Payment module.
 */
public interface PaymentObligations {

	/**
	 * A {@code UNPAID} Payment of {@code payableAmount} by {@code method}, with the Branch's prepayment rule for it at
	 * this moment (API 05 §3.5): {@code PAY_AT_STORE} has nothing to prepay and no due time; {@code MANUAL_QR_TRANSFER}
	 * requires its share and is due {@code dueMinutes} from now.
	 * @param method {@code PAY_AT_STORE} or {@code MANUAL_QR_TRANSFER}
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_METHOD_NOT_AVAILABLE} when the Branch does not
	 * offer it (the checkout already blocks this; a config changed in between lands here)
	 */
	PaymentSummary open(UUID orderId, UUID branchId, UUID payerCustomerId, String method, long payableAmount);

	/**
	 * The Order was cancelled (AGGREGATE-MAP T5): a Payment with nothing collected becomes {@code CANCELLED}, in the
	 * caller's transaction. A Payment that collected money needs a Refund (Decision G6, S8); until then it is refused.
	 * @throws IllegalStateException when money was collected
	 */
	void cancelForOrder(UUID orderId);

	/**
	 * Payment.GetPrepaymentEligibility (Order §7.11–§7.12, Decision C): may the Order be confirmed or prepared now?
	 * With {@code PAY_AT_STORE} only (S6) nothing is required beforehand, so it is always eligible; S7 adds the QR rule.
	 */
	PrepaymentEligibility prepaymentEligibility(UUID orderId);

	/**
	 * @param reasons why not, e.g. {@code PAYMENT_PENDING_VERIFICATION}; empty when eligible
	 */
	record PrepaymentEligibility(boolean eligible, long requiredPrepaymentAmount, long verifiedNetPaidAmount,
			List<String> reasons) {

		public PrepaymentEligibility {
			reasons = List.copyOf(reasons);
		}

	}

	/**
	 * What a Customer sees of a Payment (API 03 §3).
	 * @param paymentDueAt {@code null} for {@code PAY_AT_STORE}
	 * @param nextAction {@code PAY_BY_QR} for {@code MANUAL_QR_TRANSFER}, else {@code null}
	 */
	record PaymentSummary(UUID paymentId, String method, String settlementStatus, long requiredPrepaymentAmount,
			Instant paymentDueAt, String nextAction) {
	}

}
