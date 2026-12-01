package vn.hayi.shop.cart.api;

import java.util.List;
import java.util.UUID;

/**
 * What Create Order needs from Cart & Pricing (API 03 §3, AGGREGATE-MAP T1): the caller's Cart priced exactly like the
 * preview, inside the Order's transaction, and the Cart turned {@code CONVERTED} once the Order is committed
 * (Decision BA4). Implemented by the Cart module.
 */
public interface CheckoutForOrders {

	/**
	 * Locks the caller's {@code ACTIVE} Cart at the Branch, prices it as {@code request} and moves its version once,
	 * reserving it for this Order: another create of the same Cart then answers {@code CART_CHANGED}. Runs in the
	 * caller's transaction, so a failed Order leaves the Cart as it was.
	 * @throws vn.hayi.shop.shared.error.DomainException {@code CART_CHANGED} when there is no {@code ACTIVE} Cart or
	 * its version is not {@code cartVersion}; {@code CUSTOMER_PROFILE_NOT_FOUND}; {@code BRANCH_NOT_FOUND}
	 */
	OrderCheckout price(UUID userId, UUID branchId, long cartVersion, CheckoutPreview.Request request);

	/**
	 * Marks the Cart {@code CONVERTED} for {@code orderId}, in a transaction of its own. Idempotent: a Cart already
	 * converted, or no longer {@code ACTIVE}, is left alone.
	 */
	void convert(UUID cartId, UUID orderId);

	/**
	 * @param pricing the priced checkout; when it is {@code BLOCKED} the {@code lines} may lack prices
	 * @param lines one per Cart item, in Cart order, with the Catalog's snapshot for the Order
	 */
	record OrderCheckout(UUID cartId, UUID customerId, CheckoutPreview pricing, List<OrderLine> lines) {

		public OrderCheckout {
			lines = List.copyOf(lines);
		}

	}

	/**
	 * One Cart item as the Catalog resolved it at the slot's start.
	 * @param unitPrice base + options; {@code null} when the Product or size is unknown
	 */
	record OrderLine(UUID cartItemId, UUID productId, UUID variantId, String productName, String variantName,
			int quantity, Long unitPrice, long unitOptionsPrice, String note, List<OrderLineOption> options) {

		public OrderLine {
			options = List.copyOf(options);
		}

	}

	record OrderLineOption(UUID optionGroupId, String optionGroupName, UUID optionItemId, String optionItemName,
			long extraPrice) {
	}

}
