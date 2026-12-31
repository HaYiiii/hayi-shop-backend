package vn.hayi.shop.notification.application;

import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import vn.hayi.shop.platform.outbox.OutboxHandler;
import vn.hayi.shop.platform.outbox.OutboxMessage;

/**
 * The S10 tracer (BE #226): an Order that becomes {@code READY} tells its Customer, once. Reads Order's
 * {@code OrderStatusChanged} from the outbox; any other status is not a meaningful notification (§14.3). An Order no
 * longer {@code READY} when the event is handled (completed, cancelled …) gets nothing: a stale notification is
 * suppressed (§14.9).
 */
@Component
class OrderReadyNotifier implements OutboxHandler {

	/** The event type Order writes (Order's {@code OrderCommandService.ORDER_STATUS_CHANGED}). */
	static final String ORDER_STATUS_CHANGED = "OrderStatusChanged";

	static final String TYPE = "ORDER_READY";

	private final OrderNotices notices;

	private final JsonMapper mapper;

	OrderReadyNotifier(OrderNotices notices, JsonMapper mapper) {
		this.notices = notices;
		this.mapper = mapper;
	}

	@Override
	public String name() {
		return "notification.OrderReady";
	}

	@Override
	public boolean handles(String eventType) {
		return ORDER_STATUS_CHANGED.equals(eventType);
	}

	@Override
	public void handle(OutboxMessage message) {
		JsonNode payload = this.mapper.readTree(message.payload());
		if (!"READY".equals(payload.path("toStatus").asString())) {
			return;
		}
		UUID orderId = UUID.fromString(payload.path("orderId").asString());
		if (!this.notices.isNow(orderId, "READY")) {
			return; // stale: the Order has moved on since (§14.9)
		}
		this.notices.tell(TYPE, orderId, payload.path("orderCode").asString(),
				UUID.fromString(payload.path("customerId").asString()),
				UUID.fromString(payload.path("branchId").asString()), Map.of());
	}

}
