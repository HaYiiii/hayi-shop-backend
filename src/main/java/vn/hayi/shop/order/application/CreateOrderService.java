package vn.hayi.shop.order.application;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.random.RandomGenerator;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.cart.api.CheckoutForOrders;
import vn.hayi.shop.cart.api.CheckoutForOrders.OrderCheckout;
import vn.hayi.shop.cart.api.CheckoutForOrders.OrderLine;
import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.cart.api.CheckoutPreview.PricingResult;
import vn.hayi.shop.fulfillment.api.SlotClaims;
import vn.hayi.shop.fulfillment.api.SlotClaims.SlotClaim;
import vn.hayi.shop.order.domain.Order;
import vn.hayi.shop.order.domain.OrderCode;
import vn.hayi.shop.order.domain.OrderErrorCode;
import vn.hayi.shop.order.domain.OrderItem;
import vn.hayi.shop.order.domain.OrderItemOption;
import vn.hayi.shop.order.domain.OrderRepository;
import vn.hayi.shop.payment.api.PaymentObligations;
import vn.hayi.shop.payment.api.PaymentObligations.PaymentSummary;
import vn.hayi.shop.platform.outbox.OutboxWriter;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * Create Order for a PICKUP order paid at the store (API 03 §3, AGGREGATE-MAP T1, Decision E1, BA). One transaction:
 * reprice the Cart like the preview, check the acknowledgement, claim the slot, create the Order {@code PENDING} and
 * its Payment, write {@code OrderCreated} to the outbox. After the commit the Cart becomes {@code CONVERTED}
 * ({@link CartConversion}, Decision BA4). Any failure rolls everything back, so the Cart is unchanged.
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

	private final ApplicationEventPublisher events;

	private final Clock clock;

	private final RandomGenerator random = new SecureRandom();

	CreateOrderService(CheckoutForOrders checkout, SlotClaims slots, PaymentObligations payments,
			OrderRepository orders, OutboxWriter outbox, ApplicationEventPublisher events, Clock clock) {
		this.checkout = checkout;
		this.slots = slots;
		this.payments = payments;
		this.orders = orders;
		this.outbox = outbox;
		this.events = events;
		this.clock = clock;
	}

	/**
	 * The Customer's order input, already checked by the web layer (S5: PICKUP {@code SCHEDULED}, no coupon).
	 * @param acknowledgedFingerprint the preview fingerprint the Customer agreed to, or {@code null}
	 */
	public record Command(UUID branchId, long cartVersion, CheckoutPreview.Request request, String customerNote,
			String acknowledgedFingerprint) {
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
		if (pricing.pricingResult() == PricingResult.BLOCKED) {
			throw new CheckoutBlockedException(pricing.issues());
		}
		if (pricing.pricingResult() == PricingResult.REQUIRES_ACKNOWLEDGMENT
				&& !pricing.fingerprint().equals(command.acknowledgedFingerprint())) {
			throw new PricingAckRequiredException(pricing);
		}
		if (priced.lines().stream().anyMatch(line -> line.unitPrice() == null || line.productName() == null)) {
			// Not blocked, yet a price is missing: never guess one (Canonical §1.8).
			throw new DomainException(OrderErrorCode.PRICING_UNAVAILABLE,
					"A line of Cart " + priced.cartId() + " has no price");
		}
		CheckoutPreview.Recipient recipient = pricing.recipient();
		if (recipient.phone() == null) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new RuleViolationsException.Violation("recipient.phone", "REQUIRED")));
		}

		Instant now = this.clock.instant();
		UUID orderId = UuidV7.generate();
		LocalDate date = command.request().requestedDate();
		int itemCount = priced.lines().stream().mapToInt(OrderLine::quantity).sum();
		SlotClaim claim = this.slots.claim(command.branchId(), date, command.request().slotStart(), itemCount, orderId);
		Instant slotStart = ZonedDateTime.of(date, command.request().slotStart(), BranchTime.DEFAULT_ZONE).toInstant();
		Instant selfCancelDeadline = (claim.customerCancelCutoffMinutes() != null)
				? slotStart.minus(Duration.ofMinutes(claim.customerCancelCutoffMinutes())) : null;

		Order order = Order.placePickup(new Order.Placement(orderId, newOrderCode(now), priced.customerId(),
				command.branchId(), date, command.request().slotStart(), claim.slotEnd(), slotStart, claim.claimId(),
				recipient.name(), recipient.phone(), command.customerNote(), items(priced.lines(), now),
				selfCancelDeadline), userId, now);
		this.orders.saveAndFlush(order);

		PaymentSummary payment = this.payments.openPayAtStore(orderId, command.branchId(), priced.customerId(),
				order.getGrandTotal());
		this.outbox.append(ORDER_CREATED, "order", "Order", orderId,
				new OrderCreated(orderId, order.getOrderCode(), priced.customerId(), command.branchId(),
						order.getGrandTotal(), payment.method(), date, command.request().slotStart().toString(),
						now));
		this.events.publishEvent(new OrderPlaced(orderId, priced.cartId()));
		return new Placed(orderId, order.getOrderCode(), order.getStatus().name(), order.getGrandTotal(), payment);
	}

	/** The {@code OrderCreated} outbox payload: explicit fields, never the entity (ERD 16). */
	public record OrderCreated(UUID orderId, String orderCode, UUID customerId, UUID branchId, long grandTotal,
			String paymentMethod, LocalDate requestedDate, String slotStart, Instant placedAt) {
	}

	/** Published inside the transaction; {@link CartConversion} acts on it after the commit. */
	record OrderPlaced(UUID orderId, UUID cartId) {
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
