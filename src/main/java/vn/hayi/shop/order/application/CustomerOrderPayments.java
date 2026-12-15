package vn.hayi.shop.order.application;

import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.customer.api.CustomerProfiles;
import vn.hayi.shop.order.domain.Order;
import vn.hayi.shop.order.domain.OrderErrorCode;
import vn.hayi.shop.order.domain.OrderRepository;
import vn.hayi.shop.payment.api.CustomerPayments;
import vn.hayi.shop.payment.api.CustomerPayments.PaymentDetail;
import vn.hayi.shop.payment.api.CustomerPayments.QrTransfer;
import vn.hayi.shop.shared.error.DomainException;

/**
 * The Payment of the signed-in Customer's own Order (API 05 §2): Order checks whose Order it is, Payment does the rest.
 * Another Customer's Order, or an unknown one, is {@code 404 ORDER_NOT_FOUND} (API README §3.2).
 */
@Service
public class CustomerOrderPayments {

	private final OrderRepository orders;

	private final CustomerProfiles customers;

	private final CustomerPayments payments;

	CustomerOrderPayments(OrderRepository orders, CustomerProfiles customers, CustomerPayments payments) {
		this.orders = orders;
		this.customers = customers;
		this.payments = payments;
	}

	/** API 05 §1 with the Order's code. */
	public record OrderPayment(String orderCode, PaymentDetail payment) {
	}

	@Transactional(readOnly = true)
	public OrderPayment payment(UUID userId, UUID orderId) {
		Order order = own(userId, orderId);
		return new OrderPayment(order.getOrderCode(), this.payments.ofOrder(order.getId()));
	}

	/** Joins the caller's transaction (the idempotency one), where Payment locks the Payment. */
	@Transactional
	public QrTransfer requestQr(UUID userId, UUID orderId) {
		return this.payments.requestQr(own(userId, orderId).getId());
	}

	/**
	 * "Đã chuyển" (API 05 §2). {@code READ_COMMITTED}: once the Payment lock is granted, a second report must see the
	 * transaction the first one committed. Under an idempotency key it joins that transaction, which the controller
	 * opens with the same isolation.
	 */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public OrderPayment reportTransferred(UUID userId, UUID orderId, UUID transactionId, UUID evidenceObjectId) {
		Order order = own(userId, orderId);
		return new OrderPayment(order.getOrderCode(),
				this.payments.reportTransferred(order.getId(), transactionId, evidenceObjectId, userId));
	}

	@Transactional(readOnly = true)
	public byte[] qrImage(UUID userId, UUID orderId, UUID transactionId) {
		return this.payments.qrImage(own(userId, orderId).getId(), transactionId);
	}

	private Order own(UUID userId, UUID orderId) {
		return this.customers.findByUser(userId)
			.flatMap(customer -> this.orders.findByIdAndCustomerId(orderId, customer.customerId()))
			.orElseThrow(() -> new DomainException(OrderErrorCode.ORDER_NOT_FOUND, "No Order " + orderId));
	}

}
