package vn.hayi.shop.order.application;

import static org.assertj.core.api.Assertions.assertThatCode;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import vn.hayi.shop.cart.api.CheckoutForOrders;
import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.order.application.CreateOrderService.OrderPlaced;

/** Decision BA4: the Cart conversion after the commit never undoes or fails the committed Order. */
class CartConversionTest {

	@Test
	void aFailingConversionIsLoggedNotThrown() {
		CartConversion conversion = new CartConversion(new CheckoutForOrders() {

			@Override
			public OrderCheckout price(UUID userId, UUID branchId, long cartVersion, CheckoutPreview.Request request) {
				throw new UnsupportedOperationException();
			}

			@Override
			public OrderCheckout priceLines(UUID customerId, UUID branchId, List<LineInput> lines,
					CheckoutPreview.Request request) {
				throw new UnsupportedOperationException();
			}

			@Override
			public void convert(UUID cartId, UUID orderId) {
				throw new IllegalStateException("database down");
			}

		});

		assertThatCode(() -> conversion.onOrderPlaced(new OrderPlaced(UUID.randomUUID(), UUID.randomUUID())))
			.doesNotThrowAnyException();
	}

}
