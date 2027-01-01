package vn.hayi.shop.order.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.order.domain.Order;
import vn.hayi.shop.order.domain.OrderRepository;
import vn.hayi.shop.payment.api.PaymentReviews;
import vn.hayi.shop.payment.api.PaymentHolds;
import vn.hayi.shop.payment.api.PaymentObligations;
import vn.hayi.shop.payment.api.PaymentRefunds;
import vn.hayi.shop.payment.api.PaymentSettlements;
import vn.hayi.shop.payment.api.PaymentReviews.EvidenceLink;
import vn.hayi.shop.payment.api.PaymentReviews.ReviewItem;
import vn.hayi.shop.payment.api.PaymentReviews.StaffPayment;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;
import vn.hayi.shop.staff.api.StaffProfiles;

/**
 * The Payment Review screens of a Branch (API 05 §3.1–§3.2, BE #161): Payment gives the Payments, Order adds what the
 * queue shows of each Order, one query per page. The caller has checked {@code PAYMENT_VIEW} at the Branch.
 */
@Service
public class BranchPaymentReviews {

	private final PaymentReviews reviews;

	private final PaymentSettlements settlements;

	private final OrderRepository orders;

	private final PaymentObligations obligations;

	private final PaymentHolds holds;

	private final PaymentRefunds refunds;

	private final StaffProfiles staff;

	BranchPaymentReviews(PaymentReviews reviews, PaymentSettlements settlements, PaymentObligations obligations,
			PaymentHolds holds, PaymentRefunds refunds, OrderRepository orders, StaffProfiles staff) {
		this.staff = staff;
		this.holds = holds;
		this.refunds = refunds;
		this.reviews = reviews;
		this.settlements = settlements;
		this.obligations = obligations;
		this.orders = orders;
	}

	/** @param staffNames names of the Staff who created or approved the row's open Refund, by user id (BE #231) */
	public record QueueItem(ReviewItem payment, String orderCode, String orderStatus, LocalTime slotStart,
			LocalDate requestedDate, Map<UUID, String> staffNames) {
	}

	public record QueuePage(List<QueueItem> items, long totalItems) {
	}

	public record BranchPayment(StaffPayment payment, String orderCode) {
	}

	@Transactional(readOnly = true)
	public QueuePage queue(UUID branchId, String label, int page, int size) {
		PaymentReviews.ReviewPage found = this.reviews.queue(branchId, label, page, size);
		Map<UUID, Order> byId = this.orders.findByIdIn(found.items().stream().map(ReviewItem::orderId).toList())
			.stream()
			.collect(Collectors.toMap(Order::getId, Function.identity()));
		// One lookup for the whole page: the queue's query count must not grow with its rows (BE #231).
		Set<UUID> staffIds = new HashSet<>();
		found.items().stream().map(ReviewItem::openRefund).filter(Objects::nonNull).forEach(r -> {
			if (r.requestedByUserId() != null) {
				staffIds.add(r.requestedByUserId());
			}
			if (r.approvedByUserId() != null) {
				staffIds.add(r.approvedByUserId());
			}
		});
		Map<UUID, String> names = staffIds.isEmpty() ? Map.of() : this.staff.fullNames(staffIds);
		return new QueuePage(found.items().stream().map(item -> {
			Order order = byId.get(item.orderId());
			if (order == null) {
				// Every Payment is created for an Order (E1): a missing one is a data inconsistency, not a 404.
				throw new IllegalStateException(
						"Payment " + item.paymentId() + " has no Order " + item.orderId());
			}
			return new QueueItem(item, order.getOrderCode(), order.getStatus().name(), order.getSlotStart(),
					order.getRequestedDate(), names);
		}).toList(), found.totalItems());
	}

	@Transactional(readOnly = true)
	public BranchPayment payment(UUID branchId, UUID paymentId) {
		StaffPayment payment = this.reviews.payment(branchId, paymentId);
		String orderCode = this.orders.findById(payment.orderId())
			.map(Order::getOrderCode)
			.orElseThrow(() -> new IllegalStateException("Payment " + paymentId + " has no Order"));
		return new BranchPayment(payment, orderCode);
	}

	public EvidenceLink evidence(UUID branchId, UUID paymentId, UUID transactionId) {
		return this.reviews.evidence(branchId, paymentId, transactionId);
	}

	/** The evidence of a completed Refund (BE #203); the caller has checked {@code PAYMENT_VIEW}. */
	public EvidenceLink refundEvidence(UUID branchId, UUID paymentId, UUID refundId) {
		return this.reviews.refundEvidence(branchId, paymentId, refundId);
	}

	/** The Payment after a Staff command, and whether its Order may now be confirmed (Payment §9.12, Decision C). */
	public record Settled(BranchPayment payment, boolean orderEligibleForConfirmation) {
	}

	/**
	 * {@code READ_COMMITTED}: once the Payment lock is granted, the second command must see what the first committed.
	 * Under an idempotency key it joins that transaction, which the controller opens with the same isolation.
	 */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public Settled verify(UUID branchId, UUID paymentId, UUID transactionId, PaymentSettlements.Verify input,
			PaymentSettlements.Actor actor) {
		this.settlements.verify(branchId, paymentId, transactionId, input, actor);
		return settled(branchId, paymentId);
	}

	@Transactional(isolation = Isolation.READ_COMMITTED)
	public Settled reject(UUID branchId, UUID paymentId, UUID transactionId, String reason,
			PaymentSettlements.Actor actor) {
		this.settlements.reject(branchId, paymentId, transactionId, reason, actor);
		return settled(branchId, paymentId);
	}

	@Transactional(isolation = Isolation.READ_COMMITTED)
	public Settled collect(UUID branchId, UUID paymentId, PaymentSettlements.Collect input,
			PaymentSettlements.Actor actor) {
		this.settlements.collect(branchId, paymentId, input, actor);
		return settled(branchId, paymentId);
	}

	/** A Staff hold (API 05 §3.3, Decision BJ5); the caller has checked {@code PAYMENT_HOLD}. */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public BranchPayment hold(UUID branchId, UUID paymentId, String reason, Instant holdUntil,
			PaymentSettlements.Actor actor) {
		this.holds.place(branchId, paymentId, reason, holdUntil, actor);
		return payment(branchId, paymentId);
	}

	/** Decision BJ6. */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public BranchPayment releaseHold(UUID branchId, UUID paymentId, UUID holdId, PaymentSettlements.Actor actor) {
		this.holds.release(branchId, paymentId, holdId, actor);
		return payment(branchId, paymentId);
	}

	/** The new Refund and the Payment with it (API 05 §3.4). */
	public record RefundResult(UUID refundId, BranchPayment payment) {
	}

	/** A Staff Refund request (BE #184); the caller has checked {@code REFUND_REQUEST}. */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public RefundResult requestRefund(UUID branchId, UUID paymentId, PaymentRefunds.Request input,
			PaymentSettlements.Actor actor) {
		UUID refundId = this.refunds.request(branchId, paymentId, input, actor);
		return new RefundResult(refundId, payment(branchId, paymentId));
	}

	/** API 05 §3.4, Decision G7; the caller has checked {@code REFUND_APPROVE} and step-up. */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public RefundResult approveRefund(UUID branchId, UUID paymentId, UUID refundId,
			ExpectedVersion expected, PaymentSettlements.Actor actor) {
		this.refunds.approve(branchId, paymentId, refundId, expected, actor);
		return new RefundResult(refundId, payment(branchId, paymentId));
	}

	/** API 05 §3.4; the caller has checked {@code REFUND_APPROVE}. */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public RefundResult adjustRefund(UUID branchId, UUID paymentId, UUID refundId, Long amount, String method,
			String reason, ExpectedVersion expected, PaymentSettlements.Actor actor) {
		this.refunds.adjust(branchId, paymentId, refundId, amount, method, reason, expected, actor);
		return new RefundResult(refundId, payment(branchId, paymentId));
	}

	/** API 05 §3.4; the caller has checked {@code REFUND_APPROVE}. */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public RefundResult rejectRefund(UUID branchId, UUID paymentId, UUID refundId, String reason,
			ExpectedVersion expected, PaymentSettlements.Actor actor) {
		this.refunds.reject(branchId, paymentId, refundId, reason, expected, actor);
		return new RefundResult(refundId, payment(branchId, paymentId));
	}

	/** API 05 §3.4, Decision BK7; the caller has checked {@code REFUND_PROCESS}. */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public RefundResult startRefundProcessing(UUID branchId, UUID paymentId, UUID refundId,
			ExpectedVersion expected, PaymentSettlements.Actor actor) {
		this.refunds.startProcessing(branchId, paymentId, refundId, expected, actor);
		return new RefundResult(refundId, payment(branchId, paymentId));
	}

	/** API 05 §3.4, Decisions BK6–BK7; the caller has checked {@code REFUND_PROCESS}. */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public RefundResult completeRefund(UUID branchId, UUID paymentId, UUID refundId,
			PaymentRefunds.Completion input, ExpectedVersion expected, PaymentSettlements.Actor actor) {
		this.refunds.complete(branchId, paymentId, refundId, input, expected, actor);
		return new RefundResult(refundId, payment(branchId, paymentId));
	}

	/** API 05 §3.4, Decision BK7; the caller has checked {@code REFUND_PROCESS}. */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public RefundResult failRefund(UUID branchId, UUID paymentId, UUID refundId, String reason,
			ExpectedVersion expected, PaymentSettlements.Actor actor) {
		this.refunds.fail(branchId, paymentId, refundId, reason, expected, actor);
		return new RefundResult(refundId, payment(branchId, paymentId));
	}

	private Settled settled(UUID branchId, UUID paymentId) {
		BranchPayment found = payment(branchId, paymentId);
		// The same answer the confirm guard gives (Order §7.11–§7.12).
		// A cancelled Order is never confirmed, whatever a late verify brought in (Decision BR3).
		boolean cancelled = this.orders.findById(found.payment().orderId())
			.map(order -> order.getStatus() == vn.hayi.shop.order.domain.OrderStatus.CANCELLED)
			.orElse(false);
		boolean eligible = !cancelled && !"CANCELLED".equals(found.payment().settlementStatus())
				&& this.obligations.prepaymentEligibility(found.payment().orderId()).eligible();
		return new Settled(found, eligible);
	}

}
