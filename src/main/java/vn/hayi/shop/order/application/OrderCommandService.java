package vn.hayi.shop.order.application;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.audit.api.AuditEntry;
import vn.hayi.shop.audit.api.AuditRecorder;
import vn.hayi.shop.audit.api.AuditSource;
import vn.hayi.shop.fulfillment.api.SlotClaims;
import vn.hayi.shop.order.application.CancelOrderService.OrderCancelled;
import vn.hayi.shop.order.domain.Order;
import vn.hayi.shop.order.domain.OrderErrorCode;
import vn.hayi.shop.order.domain.OrderRepository;
import vn.hayi.shop.order.domain.OrderStatus;
import vn.hayi.shop.payment.api.PaymentObligations;
import vn.hayi.shop.payment.api.PaymentObligations.PrepaymentEligibility;
import vn.hayi.shop.platform.outbox.OutboxWriter;
import vn.hayi.shop.promotion.api.PromotionUsage;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.staff.api.PreparationChecklists;

/**
 * Staff semantic commands on one Order (API 04 §3.2, Order §7.4–§7.6, §7.11–§7.12), each in one transaction: the
 * Order row is locked first ({@code FOR UPDATE}), then the change, its timeline step and the outbox event
 * {@code OrderStatusChanged}; a cancel also releases the slot and the Payment like T5. Lock order Order → slot → claim,
 * as in the Customer's self-cancel.
 */
@Service
public class OrderCommandService {

	static final String ORDER_STATUS_CHANGED = "OrderStatusChanged";

	private final OrderRepository orders;

	private final PaymentObligations payments;

	private final SlotClaims slots;

	private final OutboxWriter outbox;

	private final AuditRecorder audit;

	private final Clock clock;

	private final PromotionUsage usage;

	private final PreparationChecklists checklists;

	OrderCommandService(OrderRepository orders, PaymentObligations payments, SlotClaims slots, OutboxWriter outbox,
			AuditRecorder audit, Clock clock, PreparationChecklists checklists, PromotionUsage usage) {
		this.usage = usage;
		this.orders = orders;
		this.payments = payments;
		this.slots = slots;
		this.outbox = outbox;
		this.audit = audit;
		this.clock = clock;
		this.checklists = checklists;
	}

	/**
	 * Ticks (or unticks) one cup on the Barista Screen (API 04 §3.4): only while the Order is {@code PREPARING}, under
	 * the Order row lock, so ticks of one Order never interleave. Idempotent.
	 * @throws DomainException {@code ORDER_NOT_FOUND}, {@code ORDER_INVALID_TRANSITION}; {@code VALIDATION_FAILED}
	 * for a line or cup the Order does not have
	 */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public void markUnit(UUID branchId, UUID orderId, UUID orderItemId, int unitIndex, boolean done, UUID userId) {
		Order order = this.orders.lockByIdAndBranchId(orderId, branchId)
			.orElseThrow(() -> new DomainException(OrderErrorCode.ORDER_NOT_FOUND,
					"No Order " + orderId + " at Branch " + branchId));
		order.requirePreparing(done ? "ChecklistDone" : "ChecklistUndo");
		boolean known = order.getItems()
			.stream()
			.anyMatch(item -> item.getId().equals(orderItemId) && unitIndex >= 1 && unitIndex <= item.getQuantity());
		if (!known) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new RuleViolationsException.Violation("unitIndex", "NOT_IN_ORDER")));
		}
		this.checklists.mark(orderId, orderItemId, unitIndex, done, userId);
	}

	public enum Command {

		CONFIRM, START_PREPARING, MARK_READY, COMPLETE, CANCEL

	}

	/**
	 * The command's input; fields a command does not use are ignored.
	 * @param reason free text: the override reason of {@code MARK_READY}, the cancel text of {@code CANCEL}
	 * @param mayOverride the caller holds {@code ORDER_READY_OVERRIDE} at the Branch
	 * @param mayCancelPrivileged the caller holds {@code ORDER_CANCEL_PRIVILEGED} at the Branch
	 */
	public record Input(String reasonCode, String reason, boolean override, boolean mayOverride,
			boolean mayCancelPrivileged) {
	}

	/** The payload of {@code OrderStatusChanged} (AGGREGATE-MAP §5): explicit fields, never the entity. */
	public record OrderStatusChanged(UUID orderId, String orderCode, UUID branchId, UUID customerId, String fromStatus,
			String toStatus, String command, String actorType, UUID actorUserId, Instant at) {
	}

	/**
	 * @param expected from {@code If-Match}; {@code null} when not sent (API README §8, O5)
	 * @throws DomainException {@code ORDER_NOT_FOUND}, {@code VERSION_CONFLICT}, {@code ORDER_INVALID_TRANSITION},
	 * {@code PREPAYMENT_NOT_SATISFIED}, {@code CHECKLIST_INCOMPLETE}, {@code CANCEL_REASON_REQUIRED},
	 * {@code PERMISSION_DENIED}
	 */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public void execute(UUID branchId, UUID orderId, Command command, Input input, ExpectedVersion expected,
			UUID userId) {
		Order order = this.orders.lockByIdAndBranchId(orderId, branchId)
			.orElseThrow(() -> new DomainException(OrderErrorCode.ORDER_NOT_FOUND,
					"No Order " + orderId + " at Branch " + branchId));
		if (expected != null) {
			expected.verify(order.getVersion());
		}
		Instant now = this.clock.instant();
		OrderStatus from = order.getStatus();
		switch (command) {
			case CONFIRM -> {
				requirePrepayment(order, from == OrderStatus.PENDING);
				order.confirm(userId, now);
			}
			case START_PREPARING -> {
				requirePrepayment(order, from == OrderStatus.CONFIRMED);
				order.startPreparing(userId, now);
				// One unit per cup to tick on the Barista Screen (Staff Ops §16.5, BE #139).
				this.checklists.open(orderId, branchId, order.getItems()
					.stream()
					.map(item -> new PreparationChecklists.Line(item.getId(), item.getQuantity()))
					.toList());
			}
			case MARK_READY -> {
				if (input.override() && !input.mayOverride()) {
					throw new DomainException(CommonErrorCode.PERMISSION_DENIED,
							"Marking Order " + orderId + " ready by override needs ORDER_READY_OVERRIDE");
				}
				if (input.override() && input.reason() == null) {
					throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
							List.of(new RuleViolationsException.Violation("reason", "REQUIRED")));
				}
				boolean checklistDone = this.checklists.done(orderId);
				order.markReady(checklistDone, input.override(), input.reason(), userId, now);
				if (input.override() && !checklistDone) {
					this.checklists.recordOverride(orderId, userId, input.reason());
				}
			}
			case COMPLETE -> order.complete(userId, now);
			case CANCEL -> {
				if (order.staffCancelIsPrivileged() && !input.mayCancelPrivileged()) {
					throw new DomainException(CommonErrorCode.PERMISSION_DENIED,
							"Cancelling Order " + orderId + " after PREPARING needs ORDER_CANCEL_PRIVILEGED");
				}
				order.cancelByStaff(input.reasonCode(), input.reason(), userId, now);
			}
		}
		// Lock order Order → slot → claim (PR #135).
		this.orders.saveAndFlush(order);
		if (command == Command.CANCEL) {
			this.slots.releaseForCancellation(order.getCapacityClaimId(), orderId);
			this.usage.restoreForCancellation(orderId, now);
			this.payments.cancelForOrder(orderId);
			this.outbox.append(CancelOrderService.ORDER_CANCELLED, "order", "Order", orderId,
					new OrderCancelled(orderId, order.getOrderCode(), order.getCustomerId(), branchId, from.name(),
							input.reasonCode(), "STAFF", now));
		}
		this.outbox.append(ORDER_STATUS_CHANGED, "order", "Order", orderId,
				new OrderStatusChanged(orderId, order.getOrderCode(), branchId, order.getCustomerId(), from.name(),
						order.getStatus().name(), command.name(), "USER", userId, now));
		if (command == Command.CANCEL || (command == Command.MARK_READY && input.override())) {
			Map<String, Object> newValue = new LinkedHashMap<>();
			newValue.put("status", order.getStatus().name());
			if (input.reasonCode() != null && command == Command.CANCEL) {
				newValue.put("reasonCode", input.reasonCode());
			}
			this.audit.record(AuditEntry
				.of(ActorContext.staff(userId, null), AuditSource.BACKOFFICE_WEB,
						(command == Command.CANCEL) ? "ORDER_CANCEL" : "ORDER_READY_OVERRIDE", "Order", orderId)
				.withBranch(branchId)
				.withOldValue(Map.of("status", from.name()))
				.withNewValue(newValue)
				.withReason(input.reason()));
		}
	}

	/**
	 * Order §7.11–§7.12 through the Payment port; only checked when the transition itself is allowed. Read under the
	 * Payment lock (BE #189): since refunds, the verified money can go down while the Order is being confirmed.
	 */
	private void requirePrepayment(Order order, boolean transitionAllowed) {
		if (!transitionAllowed) {
			return;
		}
		PrepaymentEligibility eligibility = this.payments.lockedPrepaymentEligibility(order.getId());
		if (!eligibility.eligible()) {
			throw new PrepaymentNotSatisfiedException(order.getId(), eligibility);
		}
	}

}
