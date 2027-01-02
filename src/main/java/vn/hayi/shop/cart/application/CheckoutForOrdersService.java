package vn.hayi.shop.cart.application;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.cart.api.CheckoutForOrders;
import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.cart.domain.Cart;
import vn.hayi.shop.cart.domain.CartErrorCode;
import vn.hayi.shop.cart.domain.CartRepository;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.ResolvedLine;
import vn.hayi.shop.customer.api.CustomerProfiles;
import vn.hayi.shop.promotion.api.PromotionPricing;
import vn.hayi.shop.shared.error.DomainException;

/** Cart & Pricing's side of Create Order (T1, Decision BA4). */
@Service
class CheckoutForOrdersService implements CheckoutForOrders {

	private final CheckoutPreviewService checkout;

	private final CartRepository carts;

	private final Clock clock;

	CheckoutForOrdersService(CheckoutPreviewService checkout, CartRepository carts, Clock clock) {
		this.checkout = checkout;
		this.carts = carts;
		this.clock = clock;
	}

	/**
	 * Joins the Order's transaction, which must be {@code READ_COMMITTED} like every Cart write (the lazy items would
	 * otherwise be read from a snapshot older than the lock).
	 */
	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public OrderCheckout price(UUID userId, UUID branchId, long cartVersion, CheckoutPreview.Request request) {
		CustomerProfiles.Summary profile = this.checkout.profile(userId);
		Cart cart = this.carts.findActiveLocked(profile.customerId(), branchId)
			.filter(locked -> locked.getVersion() == cartVersion)
			.orElseThrow(() -> new DomainException(CartErrorCode.CART_CHANGED,
					"Cart of " + profile.customerId() + " at " + branchId + " is not at version " + cartVersion));
		// One instant for the whole create: Promotion rules, usage and the Order (BU1).
		Instant at = this.clock.instant();
		CheckoutPreviewService.Evaluation evaluation = this.checkout.evaluate(cart, branchId, request,
				this.checkout.defaultRecipient(userId, profile), at);
		List<OrderLine> lines = orderLines(evaluation);
		// Reserve the Cart for this Order: a concurrent create of the same Cart (another key) waits on the lock and
		// then finds another version → CART_CHANGED, instead of a second Order (review of PR #131).
		if (this.carts.reserve(cart.getId(), cartVersion) != 1) {
			throw new DomainException(CartErrorCode.CART_CHANGED, "Cart " + cart.getId() + " moved while placing");
		}
		return new OrderCheckout(cart.getId(), profile.customerId(), evaluation.preview(), lines, at,
				promotions(evaluation));
	}

	/** No transaction of its own: it reads only through other modules' ports and joins the create's when there is one. */
	@Override
	public OrderCheckout priceLines(UUID customerId, UUID branchId, List<LineInput> lines,
			CheckoutPreview.Request request) {
		List<CheckoutPreviewService.Item> items = new ArrayList<>();
		for (int i = 0; i < lines.size(); i++) {
			LineInput line = lines.get(i);
			// No Cart, so nothing was "last seen": no price-change issue; the fingerprint guards changes (BE #142).
			items.add(new CheckoutPreviewService.Item(CheckoutForOrders.lineRef(i), line.productId(), line.variantId(),
					line.optionItemIds(), line.quantity(), line.note(), null));
		}
		Instant at = this.clock.instant();
		CheckoutPreviewService.Evaluation evaluation = this.checkout.evaluate(customerId, null, 0, items, branchId, request,
				null, at);
		return new OrderCheckout(null, customerId, evaluation.preview(), orderLines(evaluation), at,
				promotions(evaluation));
	}

	private static List<PromotionPricing.Applied> promotions(CheckoutPreviewService.Evaluation evaluation) {
		return (evaluation.promotions() != null) ? evaluation.promotions().applied() : List.of();
	}

	/** The Order's snapshot of each priced item, in order, with its discounts. */
	static List<OrderLine> orderLines(CheckoutPreviewService.Evaluation evaluation) {
		PromotionPricing.Result promoted = evaluation.promotions();
		return evaluation.items().stream().map(item -> {
			ResolvedLine resolved = evaluation.resolved().get(item.ref());
			List<OrderLineOption> options = resolved.options()
				.stream()
				.map(option -> new OrderLineOption(option.optionGroupId(), option.optionGroupName(),
						option.optionItemId(), option.optionItemName(), option.extraPrice()))
				.toList();
			long optionsPrice = options.stream().mapToLong(OrderLineOption::extraPrice).sum();
			long product = (promoted != null) ? promoted.productDiscountByRef().getOrDefault(item.ref(), 0L) : 0;
			long order = (promoted != null) ? promoted.orderDiscountByRef().getOrDefault(item.ref(), 0L) : 0;
			return new OrderLine(item.ref(), item.productId(), item.variantId(), resolved.productName(),
					resolved.variantName(), item.quantity(), resolved.unitPrice(), optionsPrice, item.note(), options,
					product, order);
		}).toList();
	}

	@Override
	@Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
	public void convert(UUID cartId, UUID orderId) {
		this.carts.findByIdLocked(cartId).ifPresent(cart -> cart.convert(orderId, this.clock.instant()));
	}

}
