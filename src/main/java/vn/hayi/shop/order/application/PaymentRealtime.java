package vn.hayi.shop.order.application;

import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import vn.hayi.shop.order.domain.Order;
import vn.hayi.shop.order.domain.OrderRepository;
import vn.hayi.shop.platform.outbox.OutboxHandler;
import vn.hayi.shop.platform.outbox.OutboxMessage;
import vn.hayi.shop.platform.realtime.RealtimeHub;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;

/**
 * Turns Payment's {@code PaymentChanged} into the SSE signal {@code payment.changed} (API 15 §4, Decision BI11): to
 * the Order's Branch stream and to its Customer's stream. Order sends it because only Order knows the Customer of the
 * stream; the data is the Payment's state as the event recorded it, with its version, so clients can drop an older
 * one and reload over REST.
 */
@Component
class PaymentRealtime implements OutboxHandler {

	/** The event type Payment writes ({@code PaymentSettlementService.PAYMENT_CHANGED}). */
	static final String PAYMENT_CHANGED = "PaymentChanged";

	private static final Logger LOG = LoggerFactory.getLogger(PaymentRealtime.class);

	private final OrderRepository orders;

	private final RealtimeHub hub;

	private final JsonMapper mapper;

	PaymentRealtime(OrderRepository orders, RealtimeHub hub, JsonMapper mapper) {
		this.orders = orders;
		this.hub = hub;
		this.mapper = mapper;
	}

	@Override
	public String name() {
		return "order.PaymentRealtime";
	}

	@Override
	public boolean handles(String eventType) {
		return PAYMENT_CHANGED.equals(eventType);
	}

	@Override
	@Transactional(readOnly = true)
	public void handle(OutboxMessage message) {
		JsonNode payload = this.mapper.readTree(message.payload());
		UUID orderId = UUID.fromString(payload.path("orderId").asString());
		Order order = this.orders.findById(orderId).orElse(null);
		if (order == null) {
			LOG.warn("PaymentChanged {} names Order {}, which does not exist; no signal sent", message.eventId(),
					orderId);
			return;
		}
		RealtimeHub.Event event = new RealtimeHub.Event(message.eventId().toString(), "payment.changed",
				Map.of("orderId", orderId, "paymentId", message.aggregateId(), "settlementStatus",
						payload.path("settlementStatus").asString(), "workflowState",
						payload.path("workflowState").asString(), "version", payload.path("version").asLong()));
		this.hub.publish(Channel.branch(order.getBranchId()), event);
		this.hub.publish(Channel.customer(order.getCustomerId()), event);
	}

}
