package vn.hayi.shop.order.application;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.order.domain.Order;
import vn.hayi.shop.order.domain.OrderRepository;
import vn.hayi.shop.platform.outbox.OutboxHandler;
import vn.hayi.shop.platform.outbox.OutboxMessage;
import vn.hayi.shop.platform.realtime.RealtimeHub;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;

/**
 * Turns committed Order events into the SSE signal {@code order.changed} (API 15 §4): to the Order's Branch stream and
 * to its Customer's stream, never anyone else's. The signal carries the Order's status and version as they are now,
 * so a late or repeated delivery never shows an older state; clients reload over REST.
 */
@Component
class OrderRealtime implements OutboxHandler {

	private static final Set<String> TYPES = Set.of(CreateOrderService.ORDER_CREATED,
			OrderCommandService.ORDER_STATUS_CHANGED);

	private final OrderRepository orders;

	private final RealtimeHub hub;

	OrderRealtime(OrderRepository orders, RealtimeHub hub) {
		this.orders = orders;
		this.hub = hub;
	}

	@Override
	public String name() {
		return "order.Realtime";
	}

	@Override
	public boolean handles(String eventType) {
		return TYPES.contains(eventType);
	}

	@Override
	@Transactional(readOnly = true)
	public void handle(OutboxMessage message) {
		UUID orderId = message.aggregateId();
		Order order = this.orders.findById(orderId).orElse(null);
		if (order == null) {
			return;
		}
		RealtimeHub.Event event = new RealtimeHub.Event(message.eventId().toString(), "order.changed",
				Map.of("orderId", orderId, "status", order.getStatus().name(), "version", order.getVersion()));
		this.hub.publish(Channel.branch(order.getBranchId()), event);
		this.hub.publish(Channel.customer(order.getCustomerId()), event);
	}

}
