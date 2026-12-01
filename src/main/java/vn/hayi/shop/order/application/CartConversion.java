package vn.hayi.shop.order.application;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import vn.hayi.shop.cart.api.CheckoutForOrders;
import vn.hayi.shop.order.application.CreateOrderService.OrderPlaced;

/**
 * Decision BA4: once an Order is committed, its Cart becomes {@code CONVERTED}, in the same process, idempotently. A
 * failure here leaves the Order as it is (the Customer simply still sees the Cart); from S6 the outbox relay's
 * {@code OrderCreated} consumer takes this over.
 */
@Component
class CartConversion {

	private static final Logger LOG = LoggerFactory.getLogger(CartConversion.class);

	private final CheckoutForOrders checkout;

	CartConversion(CheckoutForOrders checkout) {
		this.checkout = checkout;
	}

	@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
	void onOrderPlaced(OrderPlaced placed) {
		try {
			this.checkout.convert(placed.cartId(), placed.orderId());
		}
		catch (RuntimeException ex) {
			LOG.warn("Cart {} of Order {} not converted", placed.cartId(), placed.orderId(), ex);
		}
	}

}
