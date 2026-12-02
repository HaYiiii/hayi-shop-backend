package vn.hayi.shop.payment.api;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * What the Order module shows of an Order's Payment (API 04 §1–§2): the Order status never carries the payment state,
 * so Order composes it from here (Order §7.5). Read-only. Implemented by the Payment module.
 */
public interface OrderPayments {

	/** The Payment of one Order; empty when the Order has none. */
	Optional<PaymentState> forOrder(UUID orderId);

	/** {@code settlementStatus} by {@code orderId}, in one read; Orders without a Payment are left out. */
	Map<UUID, String> settlementStatuses(Collection<UUID> orderIds);

	/** The Payments of many Orders by {@code orderId}, in one read, for the Order Board (API 04 §3.1). */
	Map<UUID, PaymentState> forOrders(Collection<UUID> orderIds);

	/**
	 * The Orders of a Branch whose Payment is in one of {@code settlementStatuses}, for the Board's
	 * {@code paymentState} filter (API 04 §3.1): Order never reads Payment tables itself.
	 */
	Set<UUID> orderIdsAt(UUID branchId, Collection<String> settlementStatuses);

	/**
	 * A Payment as API 04 §1 shows it.
	 * @param outstandingAmount {@code payableAmount} − net paid ({@code paid − refunded}), never below 0 (API 05)
	 */
	record PaymentState(UUID paymentId, String method, String settlementStatus, String workflowState,
			long payableAmount, long paidAmount, long refundedAmount, long outstandingAmount) {
	}

}
