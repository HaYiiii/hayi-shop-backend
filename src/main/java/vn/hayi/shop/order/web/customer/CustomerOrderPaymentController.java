package vn.hayi.shop.order.web.customer;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.order.application.CustomerOrderPayments;
import vn.hayi.shop.payment.api.CustomerPayments.PaymentDetail;
import vn.hayi.shop.payment.api.CustomerPayments.QrTransfer;
import vn.hayi.shop.platform.idempotency.IdempotentCommands;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.web.spec.customer.api.PaymentsApi;
import vn.hayi.shop.platform.web.spec.customer.model.CustomerPaymentDto;
import vn.hayi.shop.platform.web.spec.customer.model.CustomerRefundDto;
import vn.hayi.shop.platform.web.spec.customer.model.PaymentTransactionDto;
import vn.hayi.shop.platform.web.spec.customer.model.QrReceiverInfoDto;
import vn.hayi.shop.platform.web.spec.customer.model.QrTransactionDto;
import vn.hayi.shop.platform.web.spec.customer.model.ReportTransferredRequestDto;
import vn.hayi.shop.platform.web.spec.customer.model.SettlementStatusDto;

/**
 * The Payment of the signed-in Customer's own Order and its VietQR transfers (API 05 §1–§2, BE #159). The paths are
 * under the Order, so Order checks whose it is and asks Payment for the rest.
 */
@RestController
class CustomerOrderPaymentController implements PaymentsApi {

	private final CustomerOrderPayments payments;

	private final IdempotentCommands idempotent;

	CustomerOrderPaymentController(CustomerOrderPayments payments, IdempotentCommands idempotent) {
		this.payments = payments;
		this.idempotent = idempotent;
	}

	@Override
	public ResponseEntity<CustomerPaymentDto> getMyOrderPayment(UUID orderId) {
		CustomerOrderPayments.OrderPayment found = this.payments.payment(AuthenticatedSession.require().userId(),
				orderId);
		return ResponseEntity.ok(toDto(orderId, found.orderCode(), found.payment()));
	}

	@Override
	public ResponseEntity<QrTransactionDto> createQrTransaction(UUID orderId, String xCsrfToken,
			String idempotencyKey) {
		UUID userId = AuthenticatedSession.require().userId();
		// READ_COMMITTED: once the Payment lock is granted, the waiter must see the transaction the winner committed
		// (under REPEATABLE READ its snapshot, taken at the ownership read, would not).
		return this.idempotent.required("PAYMENT_QR_CREATE", idempotencyKey, null, QrTransactionDto.class,
				Isolation.READ_COMMITTED, () -> {
			QrTransfer qr = this.payments.requestQr(userId, orderId);
			return ResponseEntity.status(qr.created() ? HttpStatus.CREATED : HttpStatus.OK).body(toDto(orderId, qr));
		});
	}

	@Override
	public ResponseEntity<CustomerPaymentDto> reportQrTransferred(UUID orderId, UUID transactionId, String xCsrfToken,
			String idempotencyKey, ReportTransferredRequestDto body) {
		UUID userId = AuthenticatedSession.require().userId();
		UUID evidence = (body != null) ? body.getEvidenceObjectId() : null;
		return this.idempotent.optional("PAYMENT_REPORT_TRANSFERRED", idempotencyKey, body,
				CustomerPaymentDto.class, Isolation.READ_COMMITTED, () -> {
			CustomerOrderPayments.OrderPayment reported = this.payments.reportTransferred(userId, orderId,
					transactionId, evidence);
			return ResponseEntity.ok(toDto(orderId, reported.orderCode(), reported.payment()));
		});
	}

	@Override
	public ResponseEntity<Resource> getQrTransactionImage(UUID orderId, UUID transactionId) {
		byte[] png = this.payments.qrImage(AuthenticatedSession.require().userId(), orderId, transactionId);
		return ResponseEntity.ok()
			.contentType(MediaType.IMAGE_PNG)
			.cacheControl(CacheControl.noCache().cachePrivate())
			.body(new ByteArrayResource(png));
	}

	private static QrTransactionDto toDto(UUID orderId, QrTransfer qr) {
		return new QrTransactionDto(qr.transactionId(), qr.transactionCode(), qr.amount(), utc(qr.expiresAt()),
				new QrReceiverInfoDto(qr.receiver().bankCode(), qr.receiver().bankName(), qr.receiver().accountNo(),
						qr.receiver().accountName()),
				qr.transferContent(), qr.qrPayload(), CustomerOrderController.ORDERS + orderId
						+ "/payment/qr-transactions/" + qr.transactionId() + "/qr.png");
	}

	private static CustomerPaymentDto toDto(UUID orderId, String orderCode, PaymentDetail payment) {
		return new CustomerPaymentDto(payment.paymentId(), orderId, orderCode,
				CustomerPaymentDto.MethodEnum.fromValue(payment.method()),
				CustomerPaymentDto.PrepaymentRequirementEnum.fromValue(payment.prepaymentRequirement()),
				payment.payableAmount(), payment.requiredPrepaymentAmount(), payment.paidAmount(),
				payment.refundedAmount(), payment.verifiedNetPaidAmount(), payment.outstandingAmount(),
				SettlementStatusDto.fromValue(payment.settlementStatus()),
				CustomerPaymentDto.WorkflowStateEnum.fromValue(payment.workflowState()), utc(payment.paymentDueAt()),
				payment.transactions()
					.stream()
					.map(t -> new PaymentTransactionDto(t.transactionId(), t.transactionCode(),
							PaymentTransactionDto.MethodEnum.fromValue(t.method()), t.amount(),
							PaymentTransactionDto.StatusEnum.fromValue(t.status()), utc(t.customerReportedAt()),
							utc(t.verifiedAt()), utc(t.expiresAt())))
					.toList(),
				payment.refunds()
					.stream()
					.map(r -> new CustomerRefundDto(r.refundId(), r.refundCode(), r.amount(),
							CustomerRefundDto.StatusEnum.fromValue(r.status()),
							CustomerRefundDto.MethodEnum.fromValue(r.method()), utc(r.createdAt()), utc(r.completedAt())))
					.toList(),
				payment.version());
	}

	private static OffsetDateTime utc(Instant instant) {
		return (instant != null) ? instant.atOffset(ZoneOffset.UTC) : null;
	}

}
