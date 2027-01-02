package vn.hayi.shop.order.application;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.branch.api.BranchDirectory;
import vn.hayi.shop.branch.api.BranchDirectory.BranchLabel;
import vn.hayi.shop.customer.api.CustomerProfiles;
import vn.hayi.shop.order.domain.Order;
import vn.hayi.shop.order.domain.OrderErrorCode;
import vn.hayi.shop.order.domain.OrderItem;
import vn.hayi.shop.order.domain.OrderRepository;
import vn.hayi.shop.order.domain.OrderStatus;
import vn.hayi.shop.payment.api.OrderPayments;
import vn.hayi.shop.payment.api.OrderPayments.PaymentState;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * A Customer's order history and order detail (API 04 §1–§2). Only the caller's own Orders: whose they are comes
 * from the session's user, never from the request (API README §3.2). The payment part is composed from Payment
 * (Order §7.5).
 */
@Service
public class CustomerOrderQueries {

	private final OrderRepository orders;

	private final CustomerProfiles customers;

	private final OrderPayments payments;

	private final BranchDirectory branches;

	private final Clock clock;

	CustomerOrderQueries(OrderRepository orders, CustomerProfiles customers, OrderPayments payments,
			BranchDirectory branches, Clock clock) {
		this.orders = orders;
		this.customers = customers;
		this.payments = payments;
		this.branches = branches;
		this.clock = clock;
	}

	/** A keyset position in the history: the last Order of the previous page. */
	public record Position(Instant placedAt, UUID orderId) {
	}

	/** @param next where the next page starts; {@code null} when there is none */
	public record HistoryPage(List<Summary> items, Position next) {
	}

	/** API 04 §2 history item; {@code paymentSettlementStatus} from Payment. */
	public record Summary(UUID orderId, String orderCode, String branchName, String status, LocalDate requestedDate,
			LocalTime slotStart, long grandTotal, int itemCount, String paymentSettlementStatus) {
	}

	/** API 04 §1; {@code allowedActions} computed here (S5: {@code CANCEL} only). */
	public record Detail(UUID orderId, String orderCode, String orderType, String source, BranchLabel branch,
			String status, String fulfillmentType, String fulfillmentTiming, LocalDate requestedDate,
			LocalTime slotStart, LocalTime slotEnd, String recipientName, String recipientPhone, String customerNote,
			List<Line> items, List<Discount> discounts, Totals totals, PaymentState payment, List<Step> timeline,
			List<String> allowedActions, Instant selfCancelDeadline, long version) {
	}

	/** A Promotion as the Order kept it (BE #262): it never changes when the Promotion is edited later. */
	public record Discount(String promotionName, String scope, long amount) {
	}

	public record Line(UUID orderItemId, int lineNo, String productName, String variantName, List<LineOption> options,
			String note, int quantity, long unitPrice, long grossLineTotal, long productDiscountAmount,
			long orderDiscountAllocated, long netLineTotal) {
	}

	public record LineOption(String optionGroupName, String optionItemName, long extraPrice) {
	}

	public record Totals(long grossProductSubtotal, long productDiscountTotal, long orderDiscountTotal,
			long deliveryFee, long deliveryDiscountTotal, long grandTotal) {
	}

	public record Step(String status, Instant at) {
	}

	/**
	 * One page of the user's history, newest first.
	 * @param statuses empty = any status
	 * @param branchId {@code null} = every Branch
	 * @param after {@code null} for the first page
	 */
	@Transactional(readOnly = true)
	public HistoryPage history(UUID userId, Set<String> statuses, UUID branchId, Position after, int limit) {
		UUID customerId = this.customers.findByUser(userId).map(CustomerProfiles.Summary::customerId).orElse(null);
		if (customerId == null) {
			return new HistoryPage(List.of(), null);
		}
		Collection<OrderStatus> wanted = statuses.isEmpty() ? EnumSet.allOf(OrderStatus.class)
				: statuses.stream().map(OrderStatus::valueOf).toList();
		// One more than asked tells whether another page follows.
		List<Order> found = this.orders.history(customerId, wanted, branchId,
				(after != null) ? after.placedAt() : null, (after != null) ? after.orderId() : null,
				Limit.of(limit + 1));
		List<Order> page = found.subList(0, Math.min(limit, found.size()));
		List<UUID> ids = page.stream().map(Order::getId).toList();
		Map<UUID, String> settlement = this.payments.settlementStatuses(ids);
		Map<UUID, BranchLabel> labels = this.branches
			.labels(page.stream().map(Order::getBranchId).distinct().toList());
		List<Summary> items = page.stream()
			.map(order -> new Summary(order.getId(), order.getOrderCode(), label(labels, order.getBranchId()).name(),
					order.getStatus().name(), order.getRequestedDate(), order.getSlotStart(), order.getGrandTotal(),
					order.getItemCount(), settlement.get(order.getId())))
			.toList();
		Position next = null;
		if (found.size() > limit) {
			Order last = page.getLast();
			next = new Position(last.getPlacedAt(), last.getId());
		}
		return new HistoryPage(items, next);
	}

	/** @throws DomainException {@code ORDER_NOT_FOUND} when the Order is unknown or another Customer's */
	@Transactional(readOnly = true)
	public Detail detail(UUID userId, UUID orderId) {
		Order order = this.customers.findByUser(userId)
			.flatMap(customer -> this.orders.findByIdAndCustomerId(orderId, customer.customerId()))
			.orElseThrow(() -> new DomainException(OrderErrorCode.ORDER_NOT_FOUND, "No Order " + orderId));
		PaymentState payment = this.payments.forOrder(order.getId())
			.orElseThrow(() -> new IllegalStateException("Order " + orderId + " has no Payment"));
		BranchLabel branch = label(this.branches.labels(List.of(order.getBranchId())), order.getBranchId());
		List<String> allowed = order.selfCancellable(this.clock.instant()) ? List.of("CANCEL") : List.of();
		return detailOf(order, payment, branch, allowed);
	}

	/**
	 * API 04 §1 for any reader: the Customer here, Staff in {@link BranchOrderQueries}; only {@code allowedActions}
	 * (and how the caller shows the phone) differ.
	 */
	static Detail detailOf(Order order, PaymentState payment, BranchLabel branch, List<String> allowed) {
		return new Detail(order.getId(), order.getOrderCode(), order.getOrderType(), order.getSource(), branch,
				order.getStatus().name(), order.getFulfillmentType(), order.getFulfillmentTiming(),
				order.getRequestedDate(), order.getSlotStart(), order.getSlotEnd(), order.getRecipientName(),
				order.getRecipientPhone(), order.getCustomerNote(),
				order.getItems().stream().map(CustomerOrderQueries::line).toList(),
				order.getDiscounts()
					.stream()
					.map(one -> new Discount(one.getPromotionName(), one.getScope(), one.getAmount()))
					.toList(),
				new Totals(order.getGrossProductSubtotal(), order.getProductDiscountTotal(),
						order.getOrderDiscountTotal(), order.getDeliveryFee(), order.getDeliveryDiscountTotal(),
						order.getGrandTotal()),
				payment,
				order.getTimeline()
					.stream()
					.map(step -> new Step(step.getToStatus().name(), step.getOccurredAt()))
					.toList(),
				allowed, order.getSelfCancelDeadline(), order.getVersion());
	}

	private static Line line(OrderItem item) {
		return new Line(item.getId(), item.getLineNo(), item.getProductName(), item.getVariantName(),
				item.getOptions()
					.stream()
					.map(option -> new LineOption(option.getOptionGroupName(), option.getOptionItemName(),
							option.getExtraPrice()))
					.toList(),
				item.getNote(), item.getQuantity(), item.getUnitPrice(), item.getGrossLineTotal(),
				item.getProductDiscountAmount(), item.getOrderDiscountAllocated(), item.getNetLineTotal());
	}

	/** Branches are never deleted (Branch §4.5); the fallback only guards against a broken reference. */
	static BranchLabel label(Map<UUID, BranchLabel> labels, UUID branchId) {
		return labels.getOrDefault(branchId, new BranchLabel(branchId, "", BranchTime.DEFAULT_ZONE.getId()));
	}

}
