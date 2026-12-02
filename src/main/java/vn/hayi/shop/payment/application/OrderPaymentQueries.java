package vn.hayi.shop.payment.application;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.payment.api.OrderPayments;
import vn.hayi.shop.payment.domain.Payment;
import vn.hayi.shop.payment.domain.PaymentRepository;
import vn.hayi.shop.payment.domain.SettlementStatus;

/** Reads Payments for the Order screens (API 04 §1–§2). */
@Service
class OrderPaymentQueries implements OrderPayments {

	private final PaymentRepository payments;

	OrderPaymentQueries(PaymentRepository payments) {
		this.payments = payments;
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<PaymentState> forOrder(UUID orderId) {
		return this.payments.findByOrderId(orderId).map(OrderPaymentQueries::state);
	}

	@Override
	@Transactional(readOnly = true)
	public Map<UUID, String> settlementStatuses(Collection<UUID> orderIds) {
		if (orderIds.isEmpty()) {
			return Map.of();
		}
		return this.payments.findByOrderIdIn(orderIds)
			.stream()
			.collect(Collectors.toMap(Payment::getOrderId, payment -> payment.getSettlementStatus().name()));
	}

	@Override
	@Transactional(readOnly = true)
	public Map<UUID, PaymentState> forOrders(Collection<UUID> orderIds) {
		if (orderIds.isEmpty()) {
			return Map.of();
		}
		return this.payments.findByOrderIdIn(orderIds)
			.stream()
			.collect(Collectors.toMap(Payment::getOrderId, OrderPaymentQueries::state));
	}

	@Override
	@Transactional(readOnly = true)
	public Set<UUID> orderIdsAt(UUID branchId, Collection<String> settlementStatuses) {
		if (settlementStatuses.isEmpty()) {
			return Set.of();
		}
		return Set.copyOf(this.payments.orderIdsAt(branchId,
				settlementStatuses.stream().map(SettlementStatus::valueOf).toList()));
	}

	private static PaymentState state(Payment payment) {
		return new PaymentState(payment.getId(), payment.getPaymentMethod().name(),
				payment.getSettlementStatus().name(), payment.getWorkflowState(), payment.getPayableAmount(),
				payment.getPaidAmount(), payment.getRefundedAmount(), payment.getOutstandingAmount());
	}

}
