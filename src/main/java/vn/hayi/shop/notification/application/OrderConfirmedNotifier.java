package vn.hayi.shop.notification.application;

import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import vn.hayi.shop.platform.outbox.OutboxHandler;
import vn.hayi.shop.platform.outbox.OutboxMessage;

/**
 * BE #227: an Order that becomes {@code CONFIRMED} tells its Customer, once. Stale (§14.9) once the Order is past
 * preparing: {@code READY} has its own notice, and a cancelled or completed Order needs no "confirmed".
 */
@Component
class OrderConfirmedNotifier implements OutboxHandler {

	static final String TYPE = "ORDER_CONFIRMED";

	private final OrderNotices notices;

	private final JsonMapper mapper;

	OrderConfirmedNotifier(OrderNotices notices, JsonMapper mapper) {
		this.notices = notices;
		this.mapper = mapper;
	}

	@Override
	public String name() {
		return "notification.OrderConfirmed";
	}

	@Override
	public boolean handles(String eventType) {
		return OrderReadyNotifier.ORDER_STATUS_CHANGED.equals(eventType);
	}

	@Override
	public void handle(OutboxMessage message) {
		JsonNode payload = this.mapper.readTree(message.payload());
		if (!"CONFIRMED".equals(payload.path("toStatus").asString())) {
			return;
		}
		UUID orderId = UUID.fromString(payload.path("orderId").asString());
		if (!this.notices.isNow(orderId, "CONFIRMED", "PREPARING")) {
			return; // stale (§14.9)
		}
		this.notices.tell(TYPE, orderId, payload.path("orderCode").asString(),
				UUID.fromString(payload.path("customerId").asString()),
				UUID.fromString(payload.path("branchId").asString()),
				Map.of("pickupTime", this.notices.pickupTime(orderId)));
	}

}
