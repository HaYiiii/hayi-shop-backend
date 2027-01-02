package vn.hayi.shop.cart.api;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import vn.hayi.shop.promotion.api.PromotionPricing;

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
	 * Prices lines Staff typed for an order on behalf (API 04 §3.5, BE #142) exactly like a Cart, without any Cart:
	 * the preview and the create of an order on behalf both call it. Writes nothing. Line {@code i} gets the same
	 * {@code cartItemId} every time ({@link #lineRef(int)}), so the fingerprint of the preview and of the create match
	 * when nothing changed.
	 * @param customerId the Customer the order is for (the recipient is in {@code request})
	 * @param lines at least one
	 * @return {@code cartId} {@code null}
	 * @throws vn.hayi.shop.shared.error.DomainException {@code BRANCH_NOT_FOUND}
	 */
	OrderCheckout priceLines(UUID customerId, UUID branchId, List<LineInput> lines, CheckoutPreview.Request request);

	/** The stable id of typed line {@code index} (0-based) in a priced order on behalf. */
	static UUID lineRef(int index) {
		return UUID.nameUUIDFromBytes(("order-on-behalf-line:" + index).getBytes(StandardCharsets.UTF_8));
	}

	/** One line Staff typed: what the Customer asked for, as the Cart's add-item would take it. */
	record LineInput(UUID productId, UUID variantId, List<UUID> optionItemIds, int quantity, String note) {

		public LineInput {
			optionItemIds = List.copyOf(optionItemIds);
		}

	}

	/**
	 * Marks the Cart {@code CONVERTED} for {@code orderId}, in a transaction of its own. Idempotent: a Cart already
	 * converted, or no longer {@code ACTIVE}, is left alone.
	 */
	void convert(UUID cartId, UUID orderId);

	/**
	 * @param cartId {@code null} for an order on behalf
	 * @param pricing the priced checkout; when it is {@code BLOCKED} the {@code lines} may lack prices
	 * @param lines one per Cart item (or typed line), in order, with the Catalog's snapshot for the Order
	 * @param pricedAt the one instant the whole create was decided at: Promotion time rules and usage (BU1)
	 * @param promotions the Promotions applied, keyed by {@code cartItemId}; empty when none
	 */
	record OrderCheckout(UUID cartId, UUID customerId, CheckoutPreview pricing, List<OrderLine> lines,
			Instant pricedAt, List<PromotionPricing.Applied> promotions) {

		public OrderCheckout {
			lines = List.copyOf(lines);
			promotions = List.copyOf(promotions);
		}

	}

	/**
	 * One Cart item as the Catalog resolved it at the slot's start.
	 * @param unitPrice base + options; {@code null} when the Product or size is unknown
	 * @param productDiscountAmount what product Promotions took off it
	 * @param orderDiscountAllocated its share of the order Promotions
	 */
	record OrderLine(UUID cartItemId, UUID productId, UUID variantId, String productName, String variantName,
			int quantity, Long unitPrice, long unitOptionsPrice, String note, List<OrderLineOption> options,
			long productDiscountAmount, long orderDiscountAllocated) {

		public OrderLine {
			options = List.copyOf(options);
		}

	}

	record OrderLineOption(UUID optionGroupId, String optionGroupName, UUID optionItemId, String optionItemName,
			long extraPrice) {
	}

}
