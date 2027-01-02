package vn.hayi.shop.cart.application;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.cart.api.CheckoutPreview.AppliedPromotion;
import vn.hayi.shop.cart.api.CheckoutPreview.Coupon;
import vn.hayi.shop.cart.api.CheckoutPreview.Issue;
import vn.hayi.shop.cart.api.CheckoutPreview.Line;
import vn.hayi.shop.cart.api.CheckoutPreview.PaymentOption;
import vn.hayi.shop.cart.api.CheckoutPreview.PriceChange;
import vn.hayi.shop.cart.api.CheckoutPreview.PricingResult;
import vn.hayi.shop.cart.api.CheckoutPreview.Recipient;
import vn.hayi.shop.cart.api.CheckoutPreview.Request;
import vn.hayi.shop.cart.api.CheckoutPreview.Severity;
import vn.hayi.shop.cart.domain.Cart;
import vn.hayi.shop.cart.domain.CartItem;
import vn.hayi.shop.cart.domain.CartItemOption;
import vn.hayi.shop.cart.domain.CartRepository;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.ResolvedLine;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.SelectionRequest;
import vn.hayi.shop.customer.api.CustomerErrorCode;
import vn.hayi.shop.customer.api.CustomerProfiles;
import vn.hayi.shop.fulfillment.api.OrderType;
import vn.hayi.shop.fulfillment.api.PickupSlot;
import vn.hayi.shop.fulfillment.api.PickupSlots;
import vn.hayi.shop.fulfillment.api.SlotCalendar;
import vn.hayi.shop.fulfillment.api.SlotDay;
import vn.hayi.shop.fulfillment.api.SlotQuery;
import vn.hayi.shop.identity.api.CustomerContacts;
import vn.hayi.shop.payment.api.PaymentMethodConfigs;
import vn.hayi.shop.payment.api.PaymentMethodConfigs.PaymentQuote;
import vn.hayi.shop.promotion.api.PromotionPricing;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.hash.Fingerprint;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * Checkout pricing of the caller's Cart for a PICKUP order (Cart & Pricing §6.4–§6.7, API 03 §2, Decision AZ). The
 * preview and Create Order (S5) price the same way, through {@link #evaluate}: everything is recomputed from the
 * Cart, no slot is claimed and nothing is written.
 */
@Service
public class CheckoutPreviewService {

	public static final String PAY_AT_STORE = "PAY_AT_STORE";

	private final CartRepository carts;

	private final CatalogSelectionResolver resolver;

	private final PickupSlots slots;

	private final CustomerProfiles customers;

	private final CustomerContacts contacts;

	private final PaymentMethodConfigs paymentMethods;

	private final PromotionPricing pricing;

	private final Clock clock;

	/**
	 * Off until Create Order gives the same discounts (BE #262): a preview must never show a total lower than the
	 * Order placed from it (API 03, Decision BT2).
	 */

	CheckoutPreviewService(CartRepository carts, CatalogSelectionResolver resolver, PickupSlots slots,
			CustomerProfiles customers, CustomerContacts contacts, PaymentMethodConfigs paymentMethods,
			PromotionPricing pricing, Clock clock) {
		this.pricing = pricing;
		this.clock = clock;
		this.carts = carts;
		this.resolver = resolver;
		this.slots = slots;
		this.customers = customers;
		this.contacts = contacts;
		this.paymentMethods = paymentMethods;
	}

	/**
	 * @param request the checkout input, already checked by the web layer
	 * @throws DomainException {@code BRANCH_NOT_FOUND}; {@code VALIDATION_FAILED} when {@code slotStart} is not the
	 * start of a slot that day
	 */
	@Transactional(readOnly = true)
	public CheckoutPreview preview(UUID userId, UUID branchId, Request request) {
		CustomerProfiles.Summary profile = profile(userId);
		Cart cart = this.carts.findActive(profile.customerId(), branchId).orElse(null);
		List<Item> items = (cart != null) ? cart.getItems().stream().map(Item::of).toList() : List.of();
		// The same Promotions Create Order applies, as if the order were placed now (Decisions BT, BU1).
		return evaluate(profile.customerId(), (cart != null) ? cart.getId() : null,
				(cart != null) ? cart.getVersion() : 0, items, branchId, request, defaultRecipient(userId, profile),
				new Promotions((cart != null) ? cart.getCouponCode() : null, this.clock.instant()))
			.preview();
	}

	/**
	 * The Cart's coupon, used when the request names none (BT1), and the instant the order is placed at: every
	 * Promotion time rule goes by it (BU1), and Create Order decides the whole request at one instant.
	 */
	record Promotions(String cartCoupon, Instant orderedAt) {
	}

	/** Without a {@code recipient}, the Customer's profile name and login phone (API 03 §2). */
	Recipient defaultRecipient(UUID userId, CustomerProfiles.Summary profile) {
		return new Recipient(profile.displayName(), this.contacts.loginPhone(userId).orElse(null));
	}

	/**
	 * One thing to price: a Cart item, or a line Staff typed for an order on behalf (no Cart, BE #142).
	 * @param ref the Cart item id, or a fresh id per typed line
	 * @param lastSeenUnitPrice what the Customer last saw; {@code null} = nothing to compare (no price-change issue)
	 */
	record Item(UUID ref, UUID productId, UUID variantId, List<UUID> optionItemIds, int quantity, String note,
			Long lastSeenUnitPrice) {

		Item {
			optionItemIds = List.copyOf(optionItemIds);
		}

		static Item of(CartItem item) {
			return new Item(item.getId(), item.getProductId(), item.getVariantId(),
					item.getOptions().stream().map(CartItemOption::optionItemId).toList(), item.getQuantity(),
					item.getNote(), item.getLastSeenUnitPrice());
		}

	}

	/**
	 * Prices {@code cart} (or no Cart) for {@code request} with its coupon, as placed at {@code orderedAt} (Create Order); the
	 * caller decides how the Cart was loaded.
	 */
	Evaluation evaluate(Cart cart, UUID branchId, Request request, Recipient defaultRecipient, Instant orderedAt) {
		List<Item> items = (cart != null) ? cart.getItems().stream().map(Item::of).toList() : List.of();
		return evaluate((cart != null) ? cart.getCustomerId() : null, (cart != null) ? cart.getId() : null,
				(cart != null) ? cart.getVersion() : 0, items, branchId, request, defaultRecipient,
				new Promotions((cart != null) ? cart.getCouponCode() : null, orderedAt));
	}

	/** As {@link #evaluate(UUID, UUID, long, List, UUID, Request, Recipient, Promotions)}, without a Cart coupon. */
	Evaluation evaluate(UUID customerId, UUID cartId, long cartVersion, List<Item> items, UUID branchId,
			Request request, Recipient defaultRecipient, Instant orderedAt) {
		return evaluate(customerId, cartId, cartVersion, items, branchId, request, defaultRecipient,
				new Promotions(null, orderedAt));
	}

	/** The Customer profile of {@code userId}, else {@code CUSTOMER_PROFILE_NOT_FOUND}. */
	CustomerProfiles.Summary profile(UUID userId) {
		return this.customers.findByUser(userId)
			.orElseThrow(() -> new DomainException(CustomerErrorCode.CUSTOMER_PROFILE_NOT_FOUND,
					"User " + userId + " has no Customer profile"));
	}

	/** A priced checkout, with what the Catalog resolved for each item (for the Order's snapshot). */
	/** @param promotions what the Promotions took off, {@code null} when they were not priced (no slot) */
	record Evaluation(CheckoutPreview preview, Map<UUID, ResolvedLine> resolved, List<Item> items,
			PromotionPricing.Result promotions) {
	}

	/**
	 * Prices {@code items} for {@code request}: the Cart's, or the lines of an order on behalf ({@code cartId}
	 * {@code null}).
	 * @param customerId whose order it is, part of the fingerprint: a preview for one Customer never places an order
	 * for another (review of PR #143)
	 * @param defaultRecipient used when the request has no recipient
	 */
	Evaluation evaluate(UUID customerId, UUID cartId, long cartVersion, List<Item> items, UUID branchId,
			Request request, Recipient defaultRecipient, Promotions promotions) {
		int itemCount = items.stream().mapToInt(Item::quantity).sum();
		List<Issue> issues = new ArrayList<>();
		if (items.isEmpty()) {
			issues.add(new Issue("CART_EMPTY", Severity.BLOCKING, null));
		}

		// Items are priced and checked at the start of the chosen slot (AZ2, Decision AK).
		Instant at = request.scheduled()
				? ZonedDateTime.of(request.requestedDate(), request.slotStart(), BranchTime.DEFAULT_ZONE).toInstant()
				: null;
		Map<UUID, ResolvedLine> resolved = new HashMap<>();
		Map<String, ResolvedLine> byRef = new HashMap<>();
		this.resolver.resolve(branchId, items.stream().map(CheckoutPreviewService::selection).toList(), at)
			.lines()
			.forEach(line -> byRef.put(line.ref(), line));
		List<Line> lines = new ArrayList<>();
		List<Issue> lineIssues = new ArrayList<>();
		for (Item item : items) {
			ResolvedLine line = byRef.get(item.ref().toString());
			resolved.put(item.ref(), line);
			Line priced = line(item, line);
			lines.add(priced);
			lineIssues.addAll(priced.issues());
		}
		issues.addAll(lineIssues);

		CheckoutPreview.Fulfillment fulfillment = fulfillment(branchId, request, itemCount, issues);

		long gross = lines.stream().map(Line::grossLineTotal).filter(Objects::nonNull).mapToLong(Long::longValue).sum();
		List<AppliedPromotion> applied = List.of();
		Coupon coupon = null;
		long productDiscount = 0;
		long orderDiscount = 0;
		String couponCode = (request.couponCode() != null) ? request.couponCode() : promotions.cartCoupon();
		PromotionPricing.Result promoted = null;
		if (at != null) {
			Map<UUID, UUID> products = new HashMap<>();
			items.forEach(item -> products.put(item.ref(), item.productId()));
			// Decision BU1: every time rule goes by when the order is placed (now); the slot only prices the items.
			PromotionPricing.Result priced = this.pricing.price(new PromotionPricing.Basket(branchId, customerId,
					promotions.orderedAt(), at, "PICKUP", "INDIVIDUAL",
					lines.stream()
						.filter(line -> line.grossLineTotal() != null)
						.map(line -> new PromotionPricing.Line(line.cartItemId(), products.get(line.cartItemId()),
								line.quantity(), line.unitPrice(), line.grossLineTotal()))
						.toList(),
					couponCode));
			applied = priced.applied()
				.stream()
				.map(one -> new AppliedPromotion(one.promotionId(), one.name(), one.scope(), one.amount(),
						one.viaCoupon()))
				.toList();
			promoted = priced;
			productDiscount = priced.productDiscountTotal();
			orderDiscount = priced.orderDiscountTotal();
			lines = lines.stream()
				.map(line -> discounted(line, priced.productDiscountByRef(), priced.orderDiscountByRef()))
				.toList();
			if (priced.coupon() != null) {
				coupon = new Coupon(priced.coupon().code(), priced.coupon().status().name(), priced.coupon().reason());
				if (priced.coupon().reason() != null) {
					// Lost since the previous preview → the total went up: not silently (BT2).
					issues.add(new Issue(priced.coupon().reason(),
							request.couponAppliedBefore() ? Severity.ACK_REQUIRED : Severity.INFO, null));
				}
			}
		}
		CheckoutPreview.Totals totals = new CheckoutPreview.Totals(gross, productDiscount, orderDiscount, 0, 0,
				gross - productDiscount - orderDiscount);

		// Payment computes what each method asks of this total, as it will when the Order is placed (Payment §9.6).
		String method = (request.paymentMethod() != null) ? request.paymentMethod() : PAY_AT_STORE;
		List<PaymentQuote> quotes = this.paymentMethods.quotes(branchId, totals.grandTotal());
		PaymentQuote chosen = quotes.stream()
			.filter(quote -> quote.method().equals(method))
			.findFirst()
			.orElseThrow(() -> new IllegalArgumentException("Unknown payment method " + method));
		if (!chosen.enabled()) {
			// The Branch does not offer it, possibly no method at all (Decision BC10).
			issues.add(new Issue("PAYMENT_METHOD_NOT_AVAILABLE", Severity.BLOCKING, null));
		}
		PaymentOption payment = option(chosen);
		List<PaymentOption> available = quotes.stream()
			.filter(PaymentQuote::enabled)
			.map(CheckoutPreviewService::option)
			.toList();

		Recipient recipient = (request.recipient() != null) ? request.recipient() : defaultRecipient;

		PricingResult result = issues.stream().anyMatch(issue -> issue.severity() == Severity.BLOCKING)
				? PricingResult.BLOCKED
				: issues.stream().anyMatch(issue -> issue.severity() == Severity.ACK_REQUIRED)
						? PricingResult.REQUIRES_ACKNOWLEDGMENT : PricingResult.VALID;
		String fingerprint = fingerprint(customerId, cartId, cartVersion, items, lines, applied, coupon, totals,
				fulfillment, recipient, payment, issues);
		return new Evaluation(new CheckoutPreview(result, fingerprint, cartVersion, lines, applied, coupon, totals,
				fulfillment, recipient, payment, available, issues), resolved, items, promoted);
	}

	/** The line with its product discounts and its share of the order discounts; a line without a price has none. */
	private static Line discounted(Line line, Map<UUID, Long> products, Map<UUID, Long> shares) {
		if (line.grossLineTotal() == null) {
			return line;
		}
		long product = products.getOrDefault(line.cartItemId(), 0L);
		long share = shares.getOrDefault(line.cartItemId(), 0L);
		return new Line(line.cartItemId(), line.quantity(), line.unitPrice(), line.previousUnitPrice(),
				line.priceChange(), line.grossLineTotal(), product, share, line.grossLineTotal() - product - share,
				line.issues());
	}

	private static PaymentOption option(PaymentQuote quote) {
		return new PaymentOption(quote.method(), quote.prepaymentRequirement(), quote.requiredPrepaymentAmount(),
				quote.paymentDueInMinutes());
	}

	private CheckoutPreview.Fulfillment fulfillment(UUID branchId, Request request, int itemCount, List<Issue> issues) {
		if (!request.scheduled()) {
			issues.add(new Issue("FULFILLMENT_TYPE_NOT_AVAILABLE", Severity.BLOCKING, null));
			return new CheckoutPreview.Fulfillment(false, null, null, null);
		}
		LocalDate date = request.requestedDate();
		SlotCalendar calendar;
		try {
			calendar = this.slots
				.resolve(new SlotQuery(branchId, date, 1, OrderType.INDIVIDUAL, (itemCount > 0) ? itemCount : null));
		}
		catch (RuleViolationsException ex) {
			// Only the two horizon violations are the Customer's to fix; anything else is a bug (review of #128).
			Set<String> codes = Set.copyOf(ex.violations().stream().map(RuleViolationsException.Violation::code).toList());
			String code = codes.contains("DATE_IN_PAST") ? "SLOT_CUTOFF_PASSED"
					: codes.contains("BEYOND_HORIZON") ? "BEYOND_ADVANCE_HORIZON" : null;
			if (code == null) {
				throw ex;
			}
			issues.add(new Issue(code, Severity.BLOCKING, null));
			return new CheckoutPreview.Fulfillment(false, date, request.slotStart(), null);
		}
		if (!calendar.pickupEnabled()) {
			// The Branch does not offer PICKUP at all, rather than being closed that day (review of #128).
			issues.add(new Issue("FULFILLMENT_TYPE_NOT_AVAILABLE", Severity.BLOCKING, null));
			return new CheckoutPreview.Fulfillment(false, date, request.slotStart(), null);
		}
		SlotDay day = calendar.days().getFirst();
		if (!day.open()) {
			issues.add(new Issue("BRANCH_CLOSED_ON_DATE", Severity.BLOCKING, null));
			return new CheckoutPreview.Fulfillment(false, date, request.slotStart(), null);
		}
		PickupSlot slot = day.slots()
			.stream()
			.filter(candidate -> candidate.start().equals(request.slotStart()))
			.findFirst()
			.orElseThrow(() -> new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new RuleViolationsException.Violation("fulfillment.slotStart", "NOT_A_SLOT"))));
		String code = switch (slot.status()) {
			case FULL -> "SLOT_FULL";
			case CUTOFF_PASSED -> "SLOT_CUTOFF_PASSED";
			case CLOSED -> "BRANCH_CLOSED_ON_DATE";
			case AVAILABLE, NEARLY_FULL -> null;
		};
		if (code != null) {
			issues.add(new Issue(code, Severity.BLOCKING, null));
		}
		return new CheckoutPreview.Fulfillment(code == null, date, slot.start(), slot.end());
	}

	private static Line line(Item item, ResolvedLine resolved) {
		List<Issue> issues = new ArrayList<>();
		resolved.issues()
			.forEach(issue -> issues.add(new Issue(issue.code().name(), Severity.BLOCKING, item.ref())));
		Long unitPrice = resolved.unitPrice();
		Long previous = item.lastSeenUnitPrice();
		PriceChange change = PriceChange.UNCHANGED;
		if (unitPrice != null && previous != null && !unitPrice.equals(previous)) {
			change = (unitPrice > previous) ? PriceChange.INCREASED : PriceChange.DECREASED;
			issues.add((change == PriceChange.INCREASED)
					? new Issue("PRICE_INCREASED", Severity.ACK_REQUIRED, item.ref())
					: new Issue("PRICE_DECREASED", Severity.INFO, item.ref()));
		}
		Long gross = resolved.lineTotal();
		return new Line(item.ref(), item.quantity(), unitPrice, previous, change, gross, 0, 0, gross, issues);
	}

	private static SelectionRequest selection(Item item) {
		return new SelectionRequest(item.ref().toString(), item.productId(), item.variantId(), item.optionItemIds(),
				item.quantity());
	}

	/**
	 * SHA-256 of everything the Customer agrees to (Decision AZ5), in a fixed order, every field length-prefixed so a
	 * recipient name with {@code |} or a newline cannot collide (review of #128).
	 */
	private static String fingerprint(UUID customerId, UUID cartId, long cartVersion, List<Item> items,
			List<Line> lines, List<AppliedPromotion> applied, Coupon coupon, CheckoutPreview.Totals totals,
			CheckoutPreview.Fulfillment fulfillment, Recipient recipient, PaymentOption payment, List<Issue> issues) {
		// v4: what each line is, not only its ref, and whose order it is, so lines without a Cart (BE #142) cannot
		// change, nor go to another Customer, unseen. v5: the chosen payment's rule, not only its method (BE #158).
		// v6: the Promotions applied, the coupon and each line's share (BE #260).
		Fingerprint fingerprint = Fingerprint.of("checkout-v6")
			.add(customerId)
			.add(cartId)
			.add(cartVersion)
			.add(lines.size());
		for (int i = 0; i < lines.size(); i++) {
			Item item = items.get(i);
			fingerprint.add(item.productId()).add(item.variantId()).add(item.optionItemIds().size());
			item.optionItemIds().forEach(fingerprint::add);
			fingerprint.add(item.note());
			Line line = lines.get(i);
			fingerprint.add(line.cartItemId())
				.add(line.quantity())
				.add(line.unitPrice())
				.add(line.previousUnitPrice())
				.add(line.orderDiscountAllocated())
				.add(line.issues().size());
			line.issues().forEach(issue -> fingerprint.add(issue.code()));
		}
		fingerprint.add(applied.size());
		applied.forEach(one -> fingerprint.add(one.promotionId()).add(one.amount()).add(one.viaCoupon() ? "C" : "A"));
		fingerprint.add((coupon != null) ? coupon.code() : null)
			.add((coupon != null) ? coupon.status() : null)
			.add((coupon != null) ? coupon.reason() : null);
		fingerprint.add(totals.grossProductSubtotal())
			.add(totals.productDiscountTotal())
			.add(totals.orderDiscountTotal())
			.add(totals.deliveryFee())
			.add(totals.deliveryDiscountTotal())
			.add(totals.grandTotal())
			.add(fulfillment.requestedDate())
			.add(fulfillment.slotStart())
			.add(fulfillment.ok() ? "OK" : "BLOCKED")
			.add(recipient.name())
			.add(recipient.phone())
			.add(payment.method())
			.add(payment.prepaymentRequirement())
			.add(payment.requiredPrepaymentAmount())
			.add(payment.paymentDueInMinutes())
			.add(issues.size());
		issues.forEach(issue -> fingerprint.add(issue.code()).add(issue.severity()).add(issue.cartItemId()));
		return fingerprint.sha256Hex();
	}

}
