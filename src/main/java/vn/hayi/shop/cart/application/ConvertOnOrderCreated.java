package vn.hayi.shop.cart.application;

import java.util.UUID;

import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import vn.hayi.shop.cart.api.CheckoutForOrders;
import vn.hayi.shop.platform.outbox.OutboxHandler;
import vn.hayi.shop.platform.outbox.OutboxMessage;

/**
 * Decision BA4 from S6 (BE #149): once an Order is committed, the relay hands its {@code OrderCreated} here and the Cart
 * it came from becomes {@code CONVERTED}. Idempotent: a redelivery, a Cart already converted or gone, and an order
 * placed by Staff without a Cart ({@code cartId} null) change nothing. A failure is retried by the relay.
 */
@Component
class ConvertOnOrderCreated implements OutboxHandler {

	/** The event type Order writes (Order's {@code CreateOrderService.ORDER_CREATED}). */
	static final String ORDER_CREATED = "OrderCreated";

	private final CheckoutForOrders checkout;

	private final JsonMapper mapper;

	ConvertOnOrderCreated(CheckoutForOrders checkout, JsonMapper mapper) {
		this.checkout = checkout;
		this.mapper = mapper;
	}

	@Override
	public String name() {
		return "cart.ConvertOnOrderCreated";
	}

	@Override
	public boolean handles(String eventType) {
		return ORDER_CREATED.equals(eventType);
	}

	@Override
	public void handle(OutboxMessage message) {
		JsonNode payload = this.mapper.readTree(message.payload());
		JsonNode cartId = payload.path("cartId");
		if (cartId.isMissingNode() || cartId.isNull()) {
			return;
		}
		this.checkout.convert(UUID.fromString(cartId.asString()), UUID.fromString(payload.path("orderId").asString()));
	}

}
