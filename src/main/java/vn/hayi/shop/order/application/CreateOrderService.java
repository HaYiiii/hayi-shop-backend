package vn.hayi.shop.order.application;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.random.RandomGenerator;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.cart.api.CheckoutForOrders;
import vn.hayi.shop.cart.api.CheckoutForOrders.LineInput;
import vn.hayi.shop.cart.api.CheckoutForOrders.OrderCheckout;
import vn.hayi.shop.cart.api.CheckoutForOrders.OrderLine;
import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.cart.api.CheckoutPreview.PricingResult;
import vn.hayi.shop.customer.api.CustomerErrorCode;
import vn.hayi.shop.customer.api.CustomerProfiles;
import vn.hayi.shop.fulfillment.api.SlotClaims;
import vn.hayi.shop.fulfillment.api.SlotClaims.SlotClaim;
import vn.hayi.shop.order.domain.Order;
import vn.hayi.shop.order.domain.OrderCode;
import vn.hayi.shop.order.domain.OrderDiscount;
import vn.hayi.shop.order.domain.OrderErrorCode;
import vn.hayi.shop.order.domain.OrderItem;
import vn.hayi.shop.order.domain.OrderItemOption;
import vn.hayi.shop.order.domain.OrderRepository;
import vn.hayi.shop.order.domain.OrderSource;
import vn.hayi.shop.payment.api.PaymentMethodConfigs.PaymentQuote;
import vn.hayi.shop.payment.api.PaymentObligations;
import vn.hayi.shop.payment.api.PaymentObligations.PaymentSummary;
import vn.hayi.shop.platform.outbox.OutboxWriter;
import vn.hayi.shop.promotion.api.PromotionUsage;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * Create Order for a PICKUP order paid at the store (API 03 §3, AGGREGATE-MAP T1, Decision E1, BA). One transaction:
 * reprice the Cart like the preview, check the acknowledgement, claim the slot, create the Order {@code PENDING} and
 * its Payment, write {@code OrderCreated} to the outbox. After the commit the Cart becomes {@code CONVERTED}
 * (the Cart module's {@code OrderCreated} outbox handler, Decision BA4). Any failure rolls everything back, so the Cart
 * is unchanged.
 */
@Service
public class CreateOrderService {

	static final String ORDER_CREATED = "OrderCreated";

	private static final int CODE_ATTEMPTS = 5;

	private final CheckoutForOrders checkout;

	private final SlotClaims slots;

	private final PaymentObligations payments;

	private final OrderRepository orders;

	private final OutboxWriter outbox;

	private final CustomerProfiles customers;

	private final PromotionUsage usage;

	private final RandomGenerator random = new SecureRandom();

	CreateOrderService(CheckoutForOrders checkout, SlotClaims slots, PaymentObligations payments,
			OrderRepository orders, OutboxWriter outbox, CustomerProfiles customers, PromotionUsage usage) {
		this.usage = usage;
		this.checkout = checkout;
		this.slots = slots;
		this.payments = payments;
		this.orders = orders;
		this.outbox = outbox;
		this.customers = customers;
	}

	/**
	 * The Customer's order input, already checked by the web layer (PICKUP {@code SCHEDULED}).
	 * @param acknowledgedFingerprint the preview fingerprint the Customer agreed to, or {@code null}
	 * @param expectedGrandTotal the preview's total the Customer saw, or {@code null}; only compared (BU8)
	 */
	public record Command(UUID branchId, long cartVersion, CheckoutPreview.Request request, String customerNote,
			String acknowledgedFingerprint, Long expectedGrandTotal) {
	}

	/** What the Customer gets back (API 03 §3 {@code 201}). */
	public record Placed(UUID orderId, String orderCode, String status, long grandTotal, PaymentSummary payment) {
	}

	/**
	 * Runs in the caller's transaction when there is one (the idempotency wrapper opens it {@code READ_COMMITTED},
	 * which the Cart lock needs).
	 * @throws DomainException {@code CART_CHANGED}, {@code CHECKOUT_BLOCKED} ({@link CheckoutBlockedException}),
	 * {@code PRICING_ACK_REQUIRED} ({@link PricingAckRequiredException}), {@code SLOT_FULL}, {@code PRICING_UNAVAILABLE}
	 */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public Placed create(UUID userId, Command command) {
		OrderCheckout priced = this.checkout.price(userId, command.branchId(), command.cartVersion(),
				command.request());
		CheckoutPreview pricing = priced.pricing();
		// A total above the one the Customer saw (a Promotion lost since the preview, say) needs their ack too (BU8).
		boolean raised = command.expectedGrandTotal() != null
				&& pricing.totals().grandTotal() > command.expectedGrandTotal();
		boolean ackMissing = (pricing.pricingResult() == PricingResult.REQUIRES_ACKNOWLEDGMENT || raised)
				&& !pricing.fingerprint().equals(command.acknowledgedFingerprint());
		return place(priced, ackMissing, command.branchId(), command.request(), command.customerNote(),
				OrderSource.CUSTOMER_WEB, userId);
	}

	/**
	 * What Staff send to place an order on a Customer's behalf (API 04 §3.5, BE #142), already checked by the web
	 * layer: at least one line, a recipient, PICKUP {@code SCHEDULED}, no coupon.
	 * @param acknowledgedFingerprint the preview's fingerprint, required
	 * @param storeWide the caller may place orders on behalf at every Branch: source {@code ADMIN}, else {@code STAFF}
	 */
	public record OnBehalfCommand(UUID customerId, UUID branchId, List<LineInput> lines, CheckoutPreview.Request request,
			String customerNote, String acknowledgedFingerprint, boolean storeWide) {

		public OnBehalfCommand {
			lines = List.copyOf(lines);
		}

	}

	/**
	 * The preview of an order on behalf: the same pricing as the create, nothing written.
	 * @throws DomainException {@code CUSTOMER_PROFILE_NOT_FOUND}, {@code BRANCH_NOT_FOUND}
	 */
	@Transactional(readOnly = true)
	public CheckoutPreview previewOnBehalf(UUID customerId, UUID branchId, List<LineInput> lines,
			CheckoutPreview.Request request) {
		requireCustomer(customerId);
		return this.checkout.priceLines(customerId, branchId, lines, request).pricing();
	}

	/**
	 * Places an order on a Customer's behalf through the same T1 as {@link #create} (API 04 §3.5), without a Cart.
	 * Without a Cart nothing was "last seen", so any change since the preview needs the new fingerprint (BE #142 (b)).
	 * @throws DomainException as {@link #create}, without {@code CART_CHANGED}; {@code CUSTOMER_PROFILE_NOT_FOUND}
	 */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public Placed createOnBehalf(UUID staffUserId, OnBehalfCommand command) {
		requireCustomer(command.customerId());
		OrderCheckout priced = this.checkout.priceLines(command.customerId(), command.branchId(), command.lines(),
				command.request());
		boolean ackMissing = !priced.pricing().fingerprint().equals(command.acknowledgedFingerprint());
		return place(priced, ackMissing, command.branchId(), command.request(), command.customerNote(),
				command.storeWide() ? OrderSource.ADMIN : OrderSource.STAFF, staffUserId);
	}

	private void requireCustomer(UUID customerId) {
		if (this.customers.findById(customerId).isEmpty()) {
			throw new DomainException(CustomerErrorCode.CUSTOMER_PROFILE_NOT_FOUND, "No Customer " + customerId);
		}
	}

	/** T1 from a priced checkout on: guards, slot claim, Order + Payment, outbox; one path for every source. */
	private Placed place(OrderCheckout priced, boolean ackMissing, UUID branchId, CheckoutPreview.Request request,
			String customerNote, OrderSource source, UUID userId) {
		CheckoutPreview pricing = priced.pricing();
		if (pricing.pricingResult() == PricingResult.BLOCKED) {
			throw new CheckoutBlockedException(pricing.issues());
		}
		if (ackMissing) {
			throw new PricingAckRequiredException(pricing);
		}
		if (priced.lines().stream().anyMatch(line -> line.unitPrice() == null || line.productName() == null)) {
			// Not blocked, yet a price is missing: never guess one (Canonical §1.8).
			throw new DomainException(OrderErrorCode.PRICING_UNAVAILABLE,
					"A line for Customer " + priced.customerId() + " has no price");
		}
		CheckoutPreview.Recipient recipient = pricing.recipient();
		if (recipient.phone() == null) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new RuleViolationsException.Violation("recipient.phone", "REQUIRED")));
		}

		// The instant the checkout was priced at decides the whole create (BU1).
		Instant now = priced.pricedAt();
		UUID orderId = UuidV7.generate();
		LocalDate date = request.requestedDate();
		int itemCount = priced.lines().stream().mapToInt(OrderLine::quantity).sum();
		SlotClaim claim = this.slots.claim(branchId, date, request.slotStart(), itemCount, orderId);
		Instant slotStart = ZonedDateTime.of(date, request.slotStart(), BranchTime.DEFAULT_ZONE).toInstant();
		Instant selfCancelDeadline = (claim.customerCancelCutoffMinutes() != null)
				? slotStart.minus(Duration.ofMinutes(claim.customerCancelCutoffMinutes())) : null;

		Order order = Order.placePickup(new Order.Placement(orderId, newOrderCode(now), priced.customerId(), branchId,
				date, request.slotStart(), claim.slotEnd(), slotStart, claim.claimId(), recipient.name(),
				recipient.phone(), customerNote, items(priced.lines(), now), selfCancelDeadline), source, userId, now);
		applyPromotions(order, priced);
		this.orders.saveAndFlush(order);
		// Usage is consumed in T1: a failed create rolls it back with the Order (Promotion §10.9).
		this.usage.consume(orderId, priced.customerId(), branchId, now, priced.promotions());

		// The rule Payment quoted for this pricing (and its fingerprint), not a second config read (BE #169, BE3–BE4).
		CheckoutPreview.PaymentOption quoted = pricing.payment();
		PaymentSummary payment = this.payments.open(orderId, branchId, priced.customerId(),
				new PaymentQuote(quoted.method(), true, quoted.prepaymentRequirement(),
						quoted.requiredPrepaymentAmount(), quoted.paymentDueInMinutes()),
				order.getGrandTotal());
		this.outbox.append(ORDER_CREATED, "order", "Order", orderId,
				new OrderCreated(orderId, order.getOrderCode(), priced.customerId(), branchId, order.getGrandTotal(),
						payment.method(), date, request.slotStart().toString(), now, priced.cartId()));
		return new Placed(orderId, order.getOrderCode(), order.getStatus().name(), order.getGrandTotal(), payment);
	}

	/** The lines' discounts and one snapshot per Promotion, mapped from the Cart's items to the Order's. */
	private static void applyPromotions(Order order, OrderCheckout priced) {
		Map<UUID, UUID> itemOf = new HashMap<>();
		Map<UUID, long[]> lineDiscounts = new HashMap<>();
		List<OrderItem> items = order.getItems();
		for (int i = 0; i < items.size(); i++) {
			OrderLine line = priced.lines().get(i);
			itemOf.put(line.cartItemId(), items.get(i).getId());
			lineDiscounts.put(items.get(i).getId(),
					new long[] { line.productDiscountAmount(), line.orderDiscountAllocated() });
		}
		List<OrderDiscount> discounts = priced.promotions().stream().map(one -> {
			Map<UUID, Long> byItem = new HashMap<>();
			one.byRef().forEach((ref, amount) -> byItem.put(itemOf.get(ref), amount));
			return OrderDiscount.of(one.promotionId(), one.couponCodeId(), one.name(),
					"ORDER".equals(one.scope()) ? "ORDER" : "PRODUCT", one.benefitType(), one.amount(), one.snapshot(),
					byItem);
		}).toList();
		CheckoutPreview.Coupon coupon = priced.pricing().coupon();
		String used = (coupon != null && "APPLIED".equals(coupon.status())) ? coupon.code() : null;
		order.applyDiscounts(lineDiscounts, discounts, used);
	}

	/**
	 * The {@code OrderCreated} outbox payload: explicit fields, never the entity (ERD 16).
	 * @param cartId the Cart the Order came from, for its conversion (Decision BA4, BE #149); {@code null} for an order
	 * placed by Staff without a Cart
	 */
	public record OrderCreated(UUID orderId, String orderCode, UUID customerId, UUID branchId, long grandTotal,
			String paymentMethod, LocalDate requestedDate, String slotStart, Instant placedAt, UUID cartId) {
	}

	private static List<OrderItem> items(List<OrderLine> lines, Instant now) {
		List<OrderItem> items = new ArrayList<>();
		int lineNo = 1;
		for (OrderLine line : lines) {
			items.add(OrderItem.of(lineNo++, line.productId(), line.variantId(), line.productName(),
					line.variantName(), line.quantity(), line.unitPrice(), line.unitOptionsPrice(), line.note(),
					line.options().stream()
						.map(option -> OrderItemOption.of(option.optionGroupId(), option.optionGroupName(),
								option.optionItemId(), option.optionItemName(), option.extraPrice()))
						.toList(),
					now));
		}
		return items;
	}

	private String newOrderCode(Instant now) {
		LocalDate today = BranchTime.localDate(now, BranchTime.DEFAULT_ZONE);
		for (int attempt = 0; attempt < CODE_ATTEMPTS; attempt++) {
			String code = OrderCode.generate(today, this.random);
			if (!this.orders.existsByOrderCode(code)) {
				return code;
			}
		}
		throw new IllegalStateException("No free order code after " + CODE_ATTEMPTS + " attempts");
	}

}
