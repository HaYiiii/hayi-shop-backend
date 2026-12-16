package vn.hayi.shop.order.application;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.audit.api.AuditEntry;
import vn.hayi.shop.audit.api.AuditRecorder;
import vn.hayi.shop.audit.api.AuditSource;
import vn.hayi.shop.customer.api.CustomerProfiles;
import vn.hayi.shop.fulfillment.api.SlotClaims;
import vn.hayi.shop.order.domain.Order;
import vn.hayi.shop.order.domain.OrderErrorCode;
import vn.hayi.shop.order.domain.OrderRepository;
import vn.hayi.shop.order.domain.OrderStatus;
import vn.hayi.shop.payment.api.PaymentObligations;
import vn.hayi.shop.platform.outbox.OutboxWriter;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;
import vn.hayi.shop.shared.error.DomainException;

/**
 * The Customer cancels their own Order (API 04 §2, Order §7.6, AGGREGATE-MAP T5). One transaction: the Order becomes
 * {@code CANCELLED} with its timeline step, the slot claim is released, the uncollected Payment becomes
 * {@code CANCELLED}, {@code OrderCancelled} goes to the outbox, and the cancellation is audited. Promotion usage
 * is restored from S11; collected money gets a Refund from S8 (Decision G6).
 */
@Service
public class CancelOrderService {

	static final String ORDER_CANCELLED = "OrderCancelled";

	private final OrderRepository orders;

	private final CustomerProfiles customers;

	private final SlotClaims slots;

	private final PaymentObligations payments;

	private final OutboxWriter outbox;

	private final AuditRecorder audit;

	private final Clock clock;

	CancelOrderService(OrderRepository orders, CustomerProfiles customers, SlotClaims slots,
			PaymentObligations payments, OutboxWriter outbox, AuditRecorder audit, Clock clock) {
		this.orders = orders;
		this.customers = customers;
		this.slots = slots;
		this.payments = payments;
		this.outbox = outbox;
		this.audit = audit;
		this.clock = clock;
	}

	/**
	 * @param reasonCode {@code CHANGED_MIND} or {@code OTHER} (Decision BA2), checked by the caller
	 * @param expected from {@code If-Match}; {@code null} when not sent (API README §8, O5)
	 * @throws DomainException {@code ORDER_NOT_FOUND} when unknown or another Customer's,
	 * {@code ORDER_SELF_CANCEL_NOT_ALLOWED} when too late, {@code VERSION_CONFLICT} on a stale {@code If-Match}
	 */
	@Transactional(isolation = Isolation.READ_COMMITTED) // like T1: no gap locks on the slot claim (PR #135 review)
	public void cancel(UUID userId, UUID orderId, ExpectedVersion expected, String reasonCode, String reasonText) {
		Order order = this.customers.findByUser(userId)
			.flatMap(customer -> this.orders.lockByIdAndCustomerId(orderId, customer.customerId()))
			.orElseThrow(() -> new DomainException(OrderErrorCode.ORDER_NOT_FOUND, "No Order " + orderId));
		if (expected != null) {
			expected.verify(order.getVersion());
		}
		Instant now = this.clock.instant();
		String from = order.getStatus().name();
		order.cancelByCustomer(reasonCode, reasonText, userId, now);
		refuseWhenMoneyHeld(this.payments, orderId);
		// Lock order: Order row (above), then slot row, then claim row; Create Order takes slot then claim and only
		// inserts its Order, so the two never wait on each other in a cycle.
		this.orders.saveAndFlush(order);
		this.slots.releaseForCancellation(order.getCapacityClaimId(), orderId);
		this.payments.cancelForOrder(orderId);
		this.outbox.append(ORDER_CANCELLED, "order", "Order", orderId, new OrderCancelled(orderId,
				order.getOrderCode(), order.getCustomerId(), order.getBranchId(), from, reasonCode, "CUSTOMER", now));
		// Every status change is published for the Board and the Customer's tracking (BE #138, #140).
		this.outbox.append(OrderCommandService.ORDER_STATUS_CHANGED, "order", "Order", orderId,
				new OrderCommandService.OrderStatusChanged(orderId, order.getOrderCode(), order.getBranchId(),
						order.getCustomerId(), from, "CANCELLED", "CANCEL", "USER", userId, now));
		this.audit.record(AuditEntry
			.of(ActorContext.customer(userId), AuditSource.CUSTOMER_WEB, "ORDER_CANCEL", "Order", orderId)
			.withBranch(order.getBranchId())
			.withOldValue(Map.of("status", from))
			.withNewValue(Map.of("status", "CANCELLED", "reasonCode", reasonCode))
			.withReason(reasonText));
	}

	/** What became of a cancellation Payment asked for (Decision BJ2). */
	public enum JobCancel {
		CANCELLED, ALREADY_CANCELLED, NOT_CANCELLABLE, MONEY_HELD, HELD, NOT_DUE, NOT_FOUND
	}

	/**
	 * Payment asked for the Order to be cancelled (Payment §9.8, Decision BJ1–BJ2): Order decides. Only before
	 * preparation starts, never while the Payment holds verified money (BI13), and only if, decided again under the
	 * Payment lock, the review is still expired without an active hold (BJ3, BJ4); then, as any cancel, the slot is
	 * released, the Payment cancelled, and {@code OrderCancelled} written, with {@code cancelledBy = JOB}.
	 */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public JobCancel cancelByJob(UUID orderId, UUID branchId, String reasonCode, String jobName) {
		Order order = this.orders.lockByIdAndBranchId(orderId, branchId).orElse(null);
		if (order == null) {
			return JobCancel.NOT_FOUND;
		}
		if (order.getStatus() == OrderStatus.CANCELLED) {
			return JobCancel.ALREADY_CANCELLED;
		}
		// Before the transition: the Order must not change when the cancel is refused.
		if (this.payments.holdsVerifiedMoney(orderId)) {
			return JobCancel.MONEY_HELD;
		}
		// The request was decided earlier: a hold placed since then, or a review that ended, wins (BJ3, BJ4).
		switch (this.payments.reviewCancellation(orderId)) {
			case HELD -> {
				return JobCancel.HELD;
			}
			case NOT_DUE -> {
				return JobCancel.NOT_DUE;
			}
			case DUE -> {
			}
		}
		Instant now = this.clock.instant();
		String from = order.getStatus().name();
		if (!order.cancelByJob(reasonCode, now)) {
			return JobCancel.NOT_CANCELLABLE;
		}
		this.orders.saveAndFlush(order);
		this.slots.releaseForCancellation(order.getCapacityClaimId(), orderId);
		this.payments.cancelForOrder(orderId);
		this.outbox.append(ORDER_CANCELLED, "order", "Order", orderId, new OrderCancelled(orderId,
				order.getOrderCode(), order.getCustomerId(), order.getBranchId(), from, reasonCode, "JOB", now));
		this.outbox.append(OrderCommandService.ORDER_STATUS_CHANGED, "order", "Order", orderId,
				new OrderCommandService.OrderStatusChanged(orderId, order.getOrderCode(), order.getBranchId(),
						order.getCustomerId(), from, "CANCELLED", "CANCEL", "JOB", null, now));
		this.audit.record(AuditEntry.of(ActorContext.job(jobName), AuditSource.JOB, "ORDER_CANCEL", "Order", orderId)
			.withBranch(order.getBranchId())
			.withOldValue(Map.of("status", from))
			.withNewValue(Map.of("status", "CANCELLED", "reasonCode", reasonCode)));
		return JobCancel.CANCELLED;
	}

	/**
	 * Decision BI13 (until S8 Refunds, G6): an Order whose Payment holds verified money is not cancelled, on any path.
	 * Checked after the transition itself is allowed, so a cancel that is refused for its own reason keeps that code.
	 * @throws DomainException {@code ORDER_CANCEL_REFUND_REQUIRED}
	 */
	static void refuseWhenMoneyHeld(PaymentObligations payments, UUID orderId) {
		if (payments.holdsVerifiedMoney(orderId)) {
			throw new DomainException(OrderErrorCode.ORDER_CANCEL_REFUND_REQUIRED,
					"Order " + orderId + " holds verified money; it needs a Refund (S8) before it can be cancelled");
		}
	}

	/** The {@code OrderCancelled} outbox payload (AGGREGATE-MAP §5): explicit fields, never the entity. */
	public record OrderCancelled(UUID orderId, String orderCode, UUID customerId, UUID branchId, String fromStatus,
			String reasonCode, String cancelledBy, Instant cancelledAt) {
	}

}
