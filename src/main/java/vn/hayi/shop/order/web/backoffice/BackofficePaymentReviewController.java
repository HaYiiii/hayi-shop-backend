package vn.hayi.shop.order.web.backoffice;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.order.application.BranchPaymentReviews;
import vn.hayi.shop.payment.api.PaymentReviews.EvidenceLink;
import vn.hayi.shop.payment.api.PaymentSettlements;
import vn.hayi.shop.platform.idempotency.IdempotentCommands;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.security.ClientInfo;
import vn.hayi.shop.platform.web.spec.backoffice.model.CollectPaymentRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PaymentSettledDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.RejectTransactionRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.VerifyTransactionRequestDto;
import vn.hayi.shop.payment.api.PaymentReviews.OpenRefund;
import vn.hayi.shop.payment.api.PaymentReviews.ReviewItem;
import vn.hayi.shop.platform.web.spec.backoffice.model.PaymentReviewOpenRefundDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PaymentReviewRefundApproverDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PaymentReviewRefundCreatorDto;
import vn.hayi.shop.payment.api.PaymentReviews.StaffPayment;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.platform.security.RequiresPermission;
import vn.hayi.shop.platform.web.spec.backoffice.api.PaymentReviewApi;
import vn.hayi.shop.platform.web.spec.backoffice.model.BranchPaymentHoldDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.BranchPaymentDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.BranchRefundDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.RefundMethodDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.RefundStatusDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PaymentHoldResultDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PlacePaymentHoldRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.BranchPaymentTransactionDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.DownloadLinkDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderStatusDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PaymentReviewItemDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PaymentReviewLabelDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PaymentReviewPageDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ProductPagePageDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ReportedTransactionDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.SettlementStatusDto;

/**
 * The Payment Review screens (API 05 §3.1–§3.2, BE #161). Served by Order because the queue shows Order fields and
 * Order may call {@code payment.api}, not the other way round (as the Customer payment endpoints, BE #159).
 */
@RestController
class BackofficePaymentReviewController implements PaymentReviewApi {

	private final BranchPaymentReviews reviews;

	private final IdempotentCommands idempotent;

	private final HttpServletRequest request;

	BackofficePaymentReviewController(BranchPaymentReviews reviews, IdempotentCommands idempotent,
			HttpServletRequest request) {
		this.reviews = reviews;
		this.idempotent = idempotent;
		this.request = request;
	}

	@Override
	@RequiresPermission(Permission.PAYMENT_VIEW)
	public ResponseEntity<PaymentReviewPageDto> listPaymentReviewQueue(UUID branchId, PaymentReviewLabelDto label,
			String sort, Integer page, Integer size) {
		// One order only (API 05 section 3.1): the spec pattern lets nothing else through, so there is nothing to choose.
		int pageNumber = (page != null) ? page : 0;
		int pageSize = (size != null) ? size : 50;
		BranchPaymentReviews.QueuePage queue = this.reviews.queue(branchId, (label != null) ? label.getValue() : null,
				pageNumber, pageSize);
		int totalPages = (int) ((queue.totalItems() + pageSize - 1) / pageSize);
		return ResponseEntity.ok(new PaymentReviewPageDto(
				queue.items().stream().map(BackofficePaymentReviewController::toDto).toList(),
				new ProductPagePageDto(pageNumber, pageSize, queue.totalItems(), totalPages)));
	}

	@Override
	@RequiresPermission(Permission.PAYMENT_VIEW)
	public ResponseEntity<BranchPaymentDto> getBranchPayment(UUID branchId, UUID paymentId) {
		return ResponseEntity.ok(toDto(this.reviews.payment(branchId, paymentId)));
	}

	@Override
	@RequiresPermission(Permission.PAYMENT_VERIFY)
	public ResponseEntity<PaymentSettledDto> verifyPaymentTransaction(UUID branchId, UUID paymentId,
			UUID transactionId, VerifyTransactionRequestDto body, String xCsrfToken, String idempotencyKey) {
		PaymentSettlements.Actor actor = actor();
		PaymentSettlements.Verify input = new PaymentSettlements.Verify(body.getReceivedAmount(),
				body.getProviderReference(), body.getNote());
		return this.idempotent.required("PAYMENT_VERIFY", idempotencyKey, body, PaymentSettledDto.class,
				Isolation.READ_COMMITTED,
				() -> ResponseEntity.ok(toDto(this.reviews.verify(branchId, paymentId, transactionId, input, actor))));
	}

	@Override
	@RequiresPermission(Permission.PAYMENT_VERIFY)
	public ResponseEntity<PaymentSettledDto> rejectPaymentTransaction(UUID branchId, UUID paymentId,
			UUID transactionId, RejectTransactionRequestDto body, String xCsrfToken, String idempotencyKey) {
		PaymentSettlements.Actor actor = actor();
		return this.idempotent.optional("PAYMENT_REJECT", idempotencyKey, body, PaymentSettledDto.class,
				Isolation.READ_COMMITTED, () -> ResponseEntity
					.ok(toDto(this.reviews.reject(branchId, paymentId, transactionId, body.getReason(), actor))));
	}

	@Override
	@RequiresPermission(Permission.PAYMENT_VERIFY)
	public ResponseEntity<PaymentSettledDto> collectPayment(UUID branchId, UUID paymentId,
			CollectPaymentRequestDto body, String xCsrfToken, String idempotencyKey) {
		PaymentSettlements.Actor actor = actor();
		PaymentSettlements.Collect input = new PaymentSettlements.Collect(body.getMethod().getValue(),
				body.getAmount(), body.getProviderReference(), body.getNote());
		return this.idempotent.required("PAYMENT_COLLECT", idempotencyKey, body, PaymentSettledDto.class,
				Isolation.READ_COMMITTED,
				() -> ResponseEntity.ok(toDto(this.reviews.collect(branchId, paymentId, input, actor))));
	}

	@Override
	@RequiresPermission(Permission.PAYMENT_HOLD)
	public ResponseEntity<PaymentHoldResultDto> placePaymentHold(UUID branchId, UUID paymentId,
			PlacePaymentHoldRequestDto body, String xCsrfToken) {
		BranchPaymentReviews.BranchPayment held = this.reviews.hold(branchId, paymentId, body.getReason(),
				body.getHoldUntil().toInstant(), actor());
		return ResponseEntity.status(HttpStatus.CREATED).body(new PaymentHoldResultDto(toDto(held)));
	}

	@Override
	@RequiresPermission(Permission.PAYMENT_HOLD)
	public ResponseEntity<PaymentHoldResultDto> releasePaymentHold(UUID branchId, UUID paymentId, UUID holdId,
			String xCsrfToken) {
		return ResponseEntity
			.ok(new PaymentHoldResultDto(toDto(this.reviews.releaseHold(branchId, paymentId, holdId, actor()))));
	}

	private PaymentSettlements.Actor actor() {
		ClientInfo client = ClientInfo.from(this.request);
		return new PaymentSettlements.Actor(AuthenticatedSession.require().userId(), client.ipAddress(),
				client.userAgent());
	}

	private static PaymentSettledDto toDto(BranchPaymentReviews.Settled settled) {
		return new PaymentSettledDto(toDto(settled.payment()), settled.orderEligibleForConfirmation());
	}

	/** Also the answer of the Refund commands ({@link BackofficeRefundController}). */
	static BranchPaymentDto toDto(BranchPaymentReviews.BranchPayment found) {
		StaffPayment p = found.payment();
		return new BranchPaymentDto(p.paymentId(), p.orderId(), found.orderCode(), p.branchId(),
				BranchPaymentDto.MethodEnum.fromValue(p.method()),
				BranchPaymentDto.PrepaymentRequirementEnum.fromValue(p.prepaymentRequirement()), p.payableAmount(),
				p.requiredPrepaymentAmount(), p.paidAmount(), p.refundedAmount(), p.verifiedNetPaidAmount(),
				p.outstandingAmount(), p.refundableAmount(), SettlementStatusDto.fromValue(p.settlementStatus()),
				BranchPaymentDto.WorkflowStateEnum.fromValue(p.workflowState()), utc(p.paymentDueAt()),
				labels(p.labels()),
				p.transactions()
					.stream()
					.map(t -> new BranchPaymentTransactionDto(t.transactionId(), t.transactionCode(),
							BranchPaymentTransactionDto.MethodEnum.fromValue(t.method()), t.amount(),
							t.receivedAmount(), BranchPaymentTransactionDto.StatusEnum.fromValue(t.status()),
							utc(t.customerReportedAt()), utc(t.verifiedAt()), utc(t.expiresAt()), t.hasEvidence(),
							t.providerReference(), t.failureReason()))
					.toList(),
				p.holds()
					.stream()
					.map(h -> new BranchPaymentHoldDto(h.holdId(), h.reason(), utc(h.holdUntil()), h.heldByUserId(),
							utc(h.createdAt())))
					.toList(),
				p.refunds()
					.stream()
					.map(r -> new BranchRefundDto(r.refundId(), r.refundCode(), r.amount(),
							RefundStatusDto.fromValue(r.status()), RefundMethodDto.fromValue(r.method()), r.reasonCode(),
							r.reasonText(), r.providerReference(), r.requestedByUserId(), r.approvedByUserId(),
							utc(r.createdAt()), utc(r.approvedAt()), utc(r.processingStartedAt()), utc(r.completedAt()),
							r.failReason(), r.hasEvidence()))
					.toList(),
				p.version());
	}

	@Override
	@RequiresPermission(Permission.PAYMENT_VIEW)
	public ResponseEntity<DownloadLinkDto> getTransactionEvidence(UUID branchId, UUID paymentId, UUID transactionId) {
		EvidenceLink link = this.reviews.evidence(branchId, paymentId, transactionId);
		return ResponseEntity.ok()
			.cacheControl(CacheControl.noStore())
			.body(new DownloadLinkDto(link.url().toString(), utc(link.expiresAt())));
	}

	private static PaymentReviewItemDto toDto(BranchPaymentReviews.QueueItem item) {
		ReviewItem p = item.payment();
		return new PaymentReviewItemDto(p.paymentId(), p.orderId(), item.orderCode(), labels(p.labels()),
				PaymentReviewItemDto.MethodEnum.fromValue(p.method()), p.requiredPrepaymentAmount(),
				p.verifiedNetPaidAmount(),
				p.reportedTransactions()
					.stream()
					.map(t -> new ReportedTransactionDto(t.transactionId(), t.transactionCode(), t.amount(),
							utc(t.reportedAt()), t.hasEvidence(), t.evidenceUsedElsewhere()))
					.toList(),
				utc(p.paymentDueAt()), OrderStatusDto.fromValue(item.orderStatus()), item.slotStart().toString(),
				item.requestedDate(), openRefund(p.openRefund(), item.staffNames()));
	}

	private static PaymentReviewOpenRefundDto openRefund(OpenRefund r, Map<UUID, String> names) {
		if (r == null) {
			return null;
		}
		boolean system = r.requestedByUserId() == null;
		PaymentReviewRefundCreatorDto createdBy = new PaymentReviewRefundCreatorDto(
				system ? PaymentReviewRefundCreatorDto.TypeEnum.SYSTEM : PaymentReviewRefundCreatorDto.TypeEnum.STAFF,
				system ? null : names.get(r.requestedByUserId()));
		PaymentReviewRefundApproverDto approvedBy = (r.approvedByUserId() != null)
				? new PaymentReviewRefundApproverDto(names.get(r.approvedByUserId())) : null;
		return new PaymentReviewOpenRefundDto(r.refundId(), r.amount(),
				PaymentReviewOpenRefundDto.StatusEnum.fromValue(r.status()), RefundMethodDto.fromValue(r.method()),
				createdBy, utc(r.createdAt()), approvedBy, utc(r.approvedAt()), r.openRefundCount());
	}

	private static List<PaymentReviewLabelDto> labels(List<String> labels) {
		return labels.stream().map(PaymentReviewLabelDto::fromValue).toList();
	}

	static OffsetDateTime utc(Instant instant) {
		return (instant != null) ? instant.atOffset(ZoneOffset.UTC) : null;
	}

}
