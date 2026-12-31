package vn.hayi.shop.notification.application;

import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import vn.hayi.shop.payment.api.OrderPayments;
import vn.hayi.shop.platform.outbox.OutboxHandler;
import vn.hayi.shop.platform.outbox.OutboxMessage;

/**
 * BE #227: an Order cancelled by someone other than its Customer (Staff, a job, the system) tells the Customer, once.
 * A Customer's own cancel is no news to them: they see the result on screen (§14.3). When the Payment had taken money,
 * the notice says it will be refunded (Decision G6: the cancel makes the Refund), never how much.
 */
@Component
class OrderCancelledNotifier implements OutboxHandler {

	/** The event type Order writes (Order's {@code CancelOrderService.ORDER_CANCELLED}). */
	static final String ORDER_CANCELLED_EVENT = "OrderCancelled";

	static final String TYPE = "ORDER_CANCELLED";

	static final String REFUND_NOTE = " Số tiền bạn đã trả sẽ được hoàn lại.";

	private final OrderNotices notices;

	private final OrderPayments payments;

	private final JsonMapper mapper;

	OrderCancelledNotifier(OrderNotices notices, OrderPayments payments, JsonMapper mapper) {
		this.notices = notices;
		this.payments = payments;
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
			return; // their own cancel (§14.3)
		}
		UUID orderId = UUID.fromString(payload.path("orderId").asString());
		boolean refunded = this.payments.forOrder(orderId)
			.map(payment -> payment.paidAmount() > 0 || payment.refundedAmount() > 0)
			.orElse(false);
		this.notices.tell(TYPE, orderId, payload.path("orderCode").asString(),
				UUID.fromString(payload.path("customerId").asString()),
				UUID.fromString(payload.path("branchId").asString()),
				Map.of("refundNote", refunded ? REFUND_NOTE : ""));
	}

}
