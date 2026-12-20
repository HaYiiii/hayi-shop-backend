package vn.hayi.shop.payment.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A Customer's view of the Payment of an Order and paying it by VietQR (API 05 §1–§2, Payment §9.7). Whose Order it
 * is, is checked by the caller (the Order module) before calling: Payment knows Orders only by id.
 */
public interface CustomerPayments {

	/**
	 * The Payment of the Order, with its transactions oldest first.
	 * @throws IllegalStateException when the Order has no Payment (Decision E1: never for a committed Order)
	 */
	PaymentDetail ofOrder(UUID orderId);

	/**
	 * The QR transaction still open for the Order's Payment, or a new one for what is due now (API 05 §2). The
	 * caller's transaction must be {@code READ_COMMITTED} so concurrent requests open one transaction.
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_METHOD_NOT_AVAILABLE},
	 * {@code PAYMENT_TRANSACTION_INVALID_STATE}, {@code PAYMENT_ALREADY_SETTLED}
	 */
	QrTransfer requestQr(UUID orderId);

	/**
	 * The QR code of one of the Order's transactions, as a PNG; only while it is open ({@code CREATED}, not expired).
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_TRANSACTION_NOT_FOUND},
	 * {@code PAYMENT_TRANSACTION_INVALID_STATE} when it is no longer open,
	 * {@code PAYMENT_METHOD_NOT_AVAILABLE} when the Branch has no usable receiver any more
	 */
	byte[] qrImage(UUID orderId, UUID transactionId);

	/**
	 * "Đã chuyển" (API 05 §2, Payment §9.7): the transaction becomes {@code CUSTOMER_REPORTED} and the Payment waits
	 * for Staff ({@code PENDING_VERIFICATION}); nothing is paid. Again → no change. Answers the Payment.
	 * @param evidenceObjectId optional; must be {@code userId}'s own {@code ACTIVE} {@code PAYMENT_EVIDENCE}
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_TRANSACTION_NOT_FOUND},
	 * {@code PAYMENT_TRANSACTION_INVALID_STATE}; {@code VALIDATION_FAILED} for evidence that cannot be used
	 */
	PaymentDetail reportTransferred(UUID orderId, UUID transactionId, UUID evidenceObjectId, UUID userId);

	/** API 05 §1. */
	record PaymentDetail(UUID paymentId, String method, String prepaymentRequirement, long payableAmount,
			long requiredPrepaymentAmount, long paidAmount, long refundedAmount, long verifiedNetPaidAmount,
			long outstandingAmount, String settlementStatus, String workflowState, Instant paymentDueAt,
			List<Transaction> transactions, List<CustomerRefund> refunds, long version) {
	}

	/** A Refund as the Customer sees it: no Staff reason or user ids (API 05 §1). */
	record CustomerRefund(UUID refundId, String refundCode, long amount, String status, String method,
			Instant createdAt, Instant completedAt) {
	}

	record Transaction(UUID transactionId, String transactionCode, String method, long amount, String status,
			Instant customerReportedAt, Instant verifiedAt, Instant expiresAt) {
	}

	/**
	 * API 05 §2 "Tạo QR — response", without the image URL (a web path).
	 * @param created {@code false} when the open transaction is answered again
	 */
	record QrTransfer(boolean created, UUID transactionId, String transactionCode, long amount, Instant expiresAt,
			Receiver receiver, String transferContent, String qrPayload) {
	}

	record Receiver(String bankCode, String bankName, String accountNo, String accountName) {
	}

}
