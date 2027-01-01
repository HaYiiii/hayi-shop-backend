package vn.hayi.shop.order.application;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.order.api.OrderStatuses;
import vn.hayi.shop.order.domain.Order;
import vn.hayi.shop.order.domain.OrderRepository;

@Service
class OrderStatusQuery implements OrderStatuses {

	private final OrderRepository orders;

	OrderStatusQuery(OrderRepository orders) {
		this.orders = orders;
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<String> statusOf(UUID orderId) {
		return this.orders.findById(orderId).map(order -> order.getStatus().name());
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<LocalTime> pickupTimeOf(UUID orderId) {
		return this.orders.findById(orderId).map(Order::getSlotStart);
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<LocalDate> requestedDateOf(UUID orderId) {
		return this.orders.findById(orderId).map(Order::getRequestedDate);
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<String> codeOf(UUID orderId) {
		return this.orders.findById(orderId).map(Order::getOrderCode);
	}

}
