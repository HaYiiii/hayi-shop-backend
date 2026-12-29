package vn.hayi.shop.order.web.backoffice;

import java.util.Map;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.order.application.BranchPaymentReviews;
import vn.hayi.shop.payment.api.PaymentRefunds;
import vn.hayi.shop.payment.api.PaymentReviews.EvidenceLink;
import vn.hayi.shop.payment.api.PaymentSettlements;
import vn.hayi.shop.platform.idempotency.IdempotentCommands;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.security.ClientInfo;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.platform.security.RequiresPermission;
import vn.hayi.shop.platform.security.RequiresStepUp;
import vn.hayi.shop.platform.web.VersionTags;
import vn.hayi.shop.platform.web.spec.backoffice.api.RefundsApi;
import vn.hayi.shop.platform.web.spec.backoffice.model.AdjustRefundRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CompleteRefundRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.DownloadLinkDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.FailRefundRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.RefundRequestedDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.RefundResultDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.RejectRefundRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.RequestRefundRequestDto;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;

/**
 * Refunds of a Payment (API 05 §3.4, BE #184). Served by Order, as the Payment Review screens, because the answer is
 * the Payment as Staff see it with its Order code.
 */
@RestController
class BackofficeRefundController implements RefundsApi {

	private final BranchPaymentReviews reviews;

	private final IdempotentCommands idempotent;

	private final HttpServletRequest request;

	BackofficeRefundController(BranchPaymentReviews reviews, IdempotentCommands idempotent,
			HttpServletRequest request) {
		this.reviews = reviews;
		this.idempotent = idempotent;
		this.request = request;
	}

	@Override
	@RequiresPermission(Permission.REFUND_REQUEST)
	public ResponseEntity<RefundRequestedDto> requestRefund(UUID branchId, UUID paymentId,
			RequestRefundRequestDto body, String xCsrfToken, String idempotencyKey) {
		PaymentSettlements.Actor actor = actor();
		PaymentRefunds.Request input = new PaymentRefunds.Request(body.getAmount(), body.getMethod().getValue(),
				body.getReasonCode().getValue(), body.getReasonText());
		return this.idempotent.required("REFUND_REQUEST", idempotencyKey, body, RefundRequestedDto.class,
				Isolation.READ_COMMITTED, () -> {
					BranchPaymentReviews.RefundResult requested = this.reviews.requestRefund(branchId, paymentId,
							input, actor);
					return ResponseEntity.status(HttpStatus.CREATED)
						.eTag(VersionTags.of(requested.payment().payment().version()))
						.body(new RefundRequestedDto(requested.refundId(),
								BackofficePaymentReviewController.toDto(requested.payment())));
				});
	}

	@Override
	@RequiresPermission(Permission.REFUND_APPROVE)
	@RequiresStepUp
	public ResponseEntity<RefundResultDto> approveRefund(UUID branchId, UUID paymentId, UUID refundId, String ifMatch,
			String xCsrfToken, String idempotencyKey) {
		ExpectedVersion expected = VersionTags.optional(ifMatch);
		PaymentSettlements.Actor actor = actor();
		return this.idempotent.optional("REFUND_APPROVE", idempotencyKey, Map.of(), RefundResultDto.class,
				Isolation.READ_COMMITTED,
				() -> answer(this.reviews.approveRefund(branchId, paymentId, refundId, expected, actor)));
	}

	@Override
	@RequiresPermission(Permission.REFUND_APPROVE)
	@RequiresStepUp
	public ResponseEntity<RefundResultDto> adjustRefund(UUID branchId, UUID paymentId, UUID refundId,
			AdjustRefundRequestDto body, String ifMatch, String xCsrfToken, String idempotencyKey) {
		ExpectedVersion expected = VersionTags.optional(ifMatch);
		PaymentSettlements.Actor actor = actor();
		String method = (body.getMethod() != null) ? body.getMethod().getValue() : null;
		return this.idempotent.optional("REFUND_ADJUST", idempotencyKey, body, RefundResultDto.class,
				Isolation.READ_COMMITTED, () -> answer(this.reviews.adjustRefund(branchId, paymentId, refundId,
						body.getAmount(), method, body.getAdjustReason(), expected, actor)));
	}

	@Override
	@RequiresPermission(Permission.REFUND_APPROVE)
	@RequiresStepUp
	public ResponseEntity<RefundResultDto> rejectRefund(UUID branchId, UUID paymentId, UUID refundId,
			RejectRefundRequestDto body, String ifMatch, String xCsrfToken, String idempotencyKey) {
		ExpectedVersion expected = VersionTags.optional(ifMatch);
		PaymentSettlements.Actor actor = actor();
		return this.idempotent.optional("REFUND_REJECT", idempotencyKey, body, RefundResultDto.class,
				Isolation.READ_COMMITTED, () -> answer(
						this.reviews.rejectRefund(branchId, paymentId, refundId, body.getReason(), expected, actor)));
	}

	@Override
	@RequiresPermission(Permission.REFUND_PROCESS)
	public ResponseEntity<RefundResultDto> startRefundProcessing(UUID branchId, UUID paymentId, UUID refundId,
			String ifMatch, String xCsrfToken, String idempotencyKey) {
		ExpectedVersion expected = VersionTags.optional(ifMatch);
		PaymentSettlements.Actor actor = actor();
		return this.idempotent.optional("REFUND_START_PROCESSING", idempotencyKey, Map.of(), RefundResultDto.class,
				Isolation.READ_COMMITTED,
				() -> answer(this.reviews.startRefundProcessing(branchId, paymentId, refundId, expected, actor)));
	}

	@Override
	@RequiresPermission(Permission.REFUND_PROCESS)
	public ResponseEntity<RefundResultDto> completeRefund(UUID branchId, UUID paymentId, UUID refundId,
			CompleteRefundRequestDto body, String ifMatch, String xCsrfToken, String idempotencyKey) {
		ExpectedVersion expected = VersionTags.optional(ifMatch);
		PaymentSettlements.Actor actor = actor();
		PaymentRefunds.Completion input = new PaymentRefunds.Completion(body.getProviderReference(),
				body.getEvidenceObjectId());
		// A financial effect: the key is required, so a retried complete never pays back twice (Decision BK7).
		return this.idempotent.required("REFUND_COMPLETE", idempotencyKey, body, RefundResultDto.class,
				Isolation.READ_COMMITTED,
				() -> answer(this.reviews.completeRefund(branchId, paymentId, refundId, input, expected, actor)));
	}

	@Override
	@RequiresPermission(Permission.REFUND_PROCESS)
	public ResponseEntity<RefundResultDto> failRefund(UUID branchId, UUID paymentId, UUID refundId,
			FailRefundRequestDto body, String ifMatch, String xCsrfToken, String idempotencyKey) {
		ExpectedVersion expected = VersionTags.optional(ifMatch);
		PaymentSettlements.Actor actor = actor();
		return this.idempotent.optional("REFUND_FAIL", idempotencyKey, body, RefundResultDto.class,
				Isolation.READ_COMMITTED, () -> answer(
						this.reviews.failRefund(branchId, paymentId, refundId, body.getReason(), expected, actor)));
	}

	@Override
	@RequiresPermission(Permission.PAYMENT_VIEW)
	public ResponseEntity<DownloadLinkDto> getRefundEvidence(UUID branchId, UUID paymentId, UUID refundId) {
		EvidenceLink link = this.reviews.refundEvidence(branchId, paymentId, refundId);
		return ResponseEntity.ok()
			.cacheControl(CacheControl.noStore())
			.body(new DownloadLinkDto(link.url().toString(), BackofficePaymentReviewController.utc(link.expiresAt())));
	}

	/** The Refund and the Payment after the change; the {@code ETag} is the Payment version (BE #205, O4). */
	private static ResponseEntity<RefundResultDto> answer(BranchPaymentReviews.RefundResult result) {
		return ResponseEntity.ok()
			.eTag(VersionTags.of(result.payment().payment().version()))
			.body(new RefundResultDto(result.refundId(), BackofficePaymentReviewController.toDto(result.payment())));
	}

	private PaymentSettlements.Actor actor() {
		ClientInfo client = ClientInfo.from(this.request);
		return new PaymentSettlements.Actor(AuthenticatedSession.require().userId(), client.ipAddress(),
				client.userAgent());
	}

}
