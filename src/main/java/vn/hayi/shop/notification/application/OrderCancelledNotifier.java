package vn.hayi.shop.notification.application;

import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import vn.hayi.shop.platform.outbox.OutboxHandler;
import vn.hayi.shop.platform.outbox.OutboxMessage;

/**
 * BE #227: an Order cancelled by someone other than its Customer (Staff, a job, the system) tells the Customer, once.
 * A Customer's own cancel tells no one: they see the result on screen (§14.3, Decision BQ1). The notice gives the
 * reason as the Customer reads it (never the code) and that paid money, if any, will be refunded (Decision G6), never
 * an amount (approved copy D3m).
 */
@Component
class OrderCancelledNotifier implements OutboxHandler {

	/** The event type Order writes (Order's {@code CancelOrderService.ORDER_CANCELLED}). */
	static final String ORDER_CANCELLED_EVENT = "OrderCancelled";

	static final String TYPE = "ORDER_CANCELLED";

	/** The Customer-facing label of each cancel reason someone else can give (API 04 §3, BJ1). */
	static final Map<String, String> REASONS = Map.of("CUSTOMER_REQUEST", "theo yêu cầu của bạn", "OUT_OF_STOCK",
			"tiệm đã hết món", "STORE_ISSUE", "tiệm gặp sự cố", "PAYMENT_REVIEW_EXPIRED",
			"chưa xác minh được thanh toán kịp thời", "OTHER", "tiệm không thể thực hiện đơn");

	static final String DEFAULT_REASON = "tiệm không thể thực hiện đơn";

	private final OrderNotices notices;

	private final JsonMapper mapper;

	OrderCancelledNotifier(OrderNotices notices, JsonMapper mapper) {
		this.notices = notices;
		this.mapper = mapper;
	}

	@Override
	public String name() {
		return "notification.OrderCancelled";
	}

	@Override
	public boolean handles(String eventType) {
		return ORDER_CANCELLED_EVENT.equals(eventType);
	}

	@Override
	public void handle(OutboxMessage message) {
		JsonNode payload = this.mapper.readTree(message.payload());
		if ("CUSTOMER".equals(payload.path("cancelledBy").asString())) {
			return; // their own cancel (§14.3, BQ1)
		}
		UUID orderId = UUID.fromString(payload.path("orderId").asString());
		this.notices.tell(TYPE, orderId, payload.path("orderCode").asString(),
				UUID.fromString(payload.path("customerId").asString()),
				UUID.fromString(payload.path("branchId").asString()),
				Map.of("cancelReason", REASONS.getOrDefault(payload.path("reasonCode").asString(), DEFAULT_REASON)));
	}

}
