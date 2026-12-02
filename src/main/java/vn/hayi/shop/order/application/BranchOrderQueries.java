package vn.hayi.shop.order.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.branch.api.BranchDirectory;
import vn.hayi.shop.order.domain.Order;
import vn.hayi.shop.order.domain.OrderBoardQuery;
import vn.hayi.shop.order.domain.OrderErrorCode;
import vn.hayi.shop.order.domain.OrderRepository;
import vn.hayi.shop.order.domain.OrderStatus;
import vn.hayi.shop.payment.api.OrderPayments;
import vn.hayi.shop.payment.api.OrderPayments.PaymentState;
import vn.hayi.shop.shared.error.DomainException;

/**
 * The Order Board and the Staff view of one Order (API 04 §3.1, Staff Ops §16.3), with the rules of API 04 §3.1
 * "Quy tắc Board (BE #137)". The Board composes Order and Payment but owns neither (§16.3); the payment part is a
 * projection (Decision C).
 */
@Service
public class BranchOrderQueries {

	private static final Pattern FOUR_DIGITS = Pattern.compile("\\d{4}");

	private static final Pattern CODE = Pattern.compile("[A-Z0-9]+");

	private static final Set<OrderStatus> UNFINISHED = EnumSet.of(OrderStatus.PENDING, OrderStatus.CONFIRMED,
			OrderStatus.PREPARING);

	private final OrderBoardQuery board;

	private final OrderRepository orders;

	private final OrderPayments payments;

	private final BranchDirectory branches;

	private final Clock clock;

	BranchOrderQueries(OrderBoardQuery board, OrderRepository orders, OrderPayments payments, BranchDirectory branches,
			Clock clock) {
		this.board = board;
		this.orders = orders;
		this.payments = payments;
		this.branches = branches;
		this.clock = clock;
	}

	/** What the caller may do at this Branch (API 01-security §7), for {@code allowedActions} (API 04 §3.2). */
	public record StaffAbilities(boolean confirm, boolean prepare, boolean complete, boolean cancel,
			boolean cancelPrivileged) {
	}

	/**
	 * The Board's filters, as the request gave them; {@code null} or empty = no filter.
	 * @param view {@code SLOT} or {@code STATUS}
	 * @param paymentStates Payment {@code settlementStatus} values
	 */
	public record BoardQuery(String view, Set<String> statuses, LocalDate requestedDate, LocalTime slotStart,
			Set<String> paymentStates, String q, int page, int size) {
	}

	public record BoardPage(List<BoardItem> items, int page, int size, long totalItems) {
	}

	/** API 04 §3.1 Board item; {@code recipientPhone} is the stored E.164 phone, masked by the caller. */
	public record BoardItem(UUID orderId, String orderCode, String status, LocalDate requestedDate, LocalTime slotStart,
			LocalTime slotEnd, long minutesToSlot, boolean late, int itemCount, long grandTotal, String recipientName,
			String recipientPhone, BoardPayment payment, int checklistDone, int checklistTotal,
			List<String> allowedActions) {
	}

	/** The prepayment projection (Decision C); with {@code PAY_AT_STORE} only (S6) always eligible. */
	public record BoardPayment(String method, String settlementStatus, String workflowState,
			boolean eligibleForConfirmation, List<String> ineligibleReasons) {
	}

	@Transactional(readOnly = true)
	public BoardPage board(UUID branchId, BoardQuery query, StaffAbilities abilities) {
		Set<UUID> byPayment = (query.paymentStates() == null || query.paymentStates().isEmpty()) ? null
				: this.payments.orderIdsAt(branchId, query.paymentStates());
		String q = (query.q() != null) ? query.q().strip() : "";
		String phoneSuffix = null;
		String codePrefix = null;
		String code = null;
		if (FOUR_DIGITS.matcher(q).matches()) {
			phoneSuffix = q;
		}
		else if (!q.isEmpty()) {
			String upper = q.toUpperCase();
			if (upper.length() >= 6 && CODE.matcher(upper).matches()) {
				codePrefix = upper;
			}
			else {
				code = upper;
			}
		}
		Set<OrderStatus> statuses = (query.statuses() == null) ? Set.of()
				: Set.copyOf(query.statuses().stream().map(OrderStatus::valueOf).toList());
		OrderBoardQuery.Page found = this.board.find(
				new OrderBoardQuery.Filter(branchId, statuses, query.requestedDate(), query.slotStart(), byPayment,
						phoneSuffix, codePrefix, code),
				"STATUS".equals(query.view()) ? OrderBoardQuery.View.STATUS : OrderBoardQuery.View.SLOT, query.page(),
				query.size());
		Map<UUID, Order> loaded = new HashMap<>();
		if (!found.orderIds().isEmpty()) {
			this.orders.findByIdIn(found.orderIds()).forEach(order -> loaded.put(order.getId(), order));
		}
		Map<UUID, PaymentState> paymentsById = this.payments.forOrders(found.orderIds());
		Instant now = this.clock.instant();
		List<BoardItem> items = new ArrayList<>();
		for (UUID id : found.orderIds()) {
			Order order = loaded.get(id);
			items.add(item(order, paymentsById.get(id), abilities, now));
		}
		return new BoardPage(items, query.page(), query.size(), found.total());
	}

	/** @throws DomainException {@code ORDER_NOT_FOUND} when unknown or of another Branch (API README §3.1) */
	@Transactional(readOnly = true)
	public CustomerOrderQueries.Detail detail(UUID branchId, UUID orderId, StaffAbilities abilities) {
		Order order = this.orders.findByIdAndBranchId(orderId, branchId)
			.orElseThrow(() -> new DomainException(OrderErrorCode.ORDER_NOT_FOUND,
					"No Order " + orderId + " at Branch " + branchId));
		PaymentState payment = this.payments.forOrder(orderId)
			.orElseThrow(() -> new IllegalStateException("Order " + orderId + " has no Payment"));
		return CustomerOrderQueries.detailOf(order, payment,
				CustomerOrderQueries.label(this.branches.labels(List.of(branchId)), branchId),
				staffActions(order.getStatus(), abilities));
	}

	/**
	 * API 04 §3.1 rules, §3.2 guards: what Staff may do now. The prepayment guard always passes while only
	 * {@code PAY_AT_STORE} exists (S6); cancelling after {@code PREPARING} starts needs the privileged permission
	 * (Order §7.6).
	 */
	static List<String> staffActions(OrderStatus status, StaffAbilities can) {
		List<String> actions = new ArrayList<>();
		switch (status) {
			case PENDING -> {
				add(actions, can.confirm(), "CONFIRM");
				add(actions, can.cancel(), "CANCEL");
			}
			case CONFIRMED -> {
				add(actions, can.prepare(), "START_PREPARING");
				add(actions, can.cancel(), "CANCEL");
			}
			case PREPARING -> {
				add(actions, can.prepare(), "MARK_READY");
				add(actions, can.cancelPrivileged(), "CANCEL");
			}
			case READY -> {
				add(actions, can.complete(), "COMPLETE");
				add(actions, can.cancelPrivileged(), "CANCEL");
			}
			default -> {
				// DELIVERING is not used (PICKUP only); COMPLETED and CANCELLED are final.
			}
		}
		return List.copyOf(actions);
	}

	private static void add(List<String> actions, boolean allowed, String action) {
		if (allowed) {
			actions.add(action);
		}
	}

	private static BoardItem item(Order order, PaymentState payment, StaffAbilities abilities, Instant now) {
		Instant slotStart = order.getRequestedStartAt();
		// Whole minutes, cut toward zero: 42.9 min ahead → 42, 5.4 min late → −5.
		long minutesToSlot = Duration.between(now, slotStart).toMinutes();
		boolean late = now.isAfter(slotStart) && UNFINISHED.contains(order.getStatus());
		BoardPayment projection = new BoardPayment(payment.method(), payment.settlementStatus(),
				payment.workflowState(), true, List.of());
		return new BoardItem(order.getId(), order.getOrderCode(), order.getStatus().name(), order.getRequestedDate(),
				order.getSlotStart(), order.getSlotEnd(), minutesToSlot, late, order.getItemCount(),
				order.getGrandTotal(), order.getRecipientName(), order.getRecipientPhone(), projection, 0,
				order.getItemCount(), staffActions(order.getStatus(), abilities));
	}

}
