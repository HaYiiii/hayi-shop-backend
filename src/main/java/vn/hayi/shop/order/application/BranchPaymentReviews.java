package vn.hayi.shop.order.application;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.order.domain.Order;
import vn.hayi.shop.order.domain.OrderRepository;
import vn.hayi.shop.payment.api.PaymentReviews;
import vn.hayi.shop.payment.api.PaymentReviews.EvidenceLink;
import vn.hayi.shop.payment.api.PaymentReviews.ReviewItem;
import vn.hayi.shop.payment.api.PaymentReviews.StaffPayment;

/**
 * The Payment Review screens of a Branch (API 05 §3.1–§3.2, BE #161): Payment gives the Payments, Order adds what the
 * queue shows of each Order, one query per page. The caller has checked {@code PAYMENT_VIEW} at the Branch.
 */
@Service
public class BranchPaymentReviews {

	private final PaymentReviews reviews;

	private final OrderRepository orders;

	BranchPaymentReviews(PaymentReviews reviews, OrderRepository orders) {
		this.reviews = reviews;
		this.orders = orders;
	}

	public record QueueItem(ReviewItem payment, String orderCode, String orderStatus, LocalTime slotStart,
			LocalDate requestedDate) {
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
		return new QueuePage(found.items().stream().map(item -> {
			Order order = byId.get(item.orderId());
			return new QueueItem(item, order.getOrderCode(), order.getStatus().name(), order.getSlotStart(),
					order.getRequestedDate());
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

}
