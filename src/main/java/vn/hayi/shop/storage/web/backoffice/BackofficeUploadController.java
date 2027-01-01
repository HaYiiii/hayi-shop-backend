package vn.hayi.shop.storage.web.backoffice;

import java.net.URI;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.platform.security.AccessDecision;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.platform.security.PermissionEvaluator;
import vn.hayi.shop.platform.security.RequiresPermission;
import vn.hayi.shop.platform.web.spec.backoffice.api.UploadsApi;
import vn.hayi.shop.platform.web.spec.backoffice.model.UploadFinalizedDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.UploadIntentConstraintsDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.UploadIntentDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.UploadIntentRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.UploadIntentUploadDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.UploadPurposeDto;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.storage.application.UploadService;

/**
 * Backoffice uploads (API 06 §1, Decision AF): images, refund evidence since BE #186 and expense receipts since BE
 * #242. The request schema limits purpose, type, size and checksum format (AF1), so anything else is a {@code 400}
 * before it reaches the service. The permission follows the purpose (API 06 §1.1, M1): images are catalog master data
 * ({@code CATALOG_MANAGE}) and refund evidence is for who pays Refunds back ({@code REFUND_PROCESS}), both at any
 * scope; an expense receipt needs {@code EXPENSE_MANAGE} store-wide (Decision BP2).
 */
@RestController
class BackofficeUploadController implements UploadsApi {

	private final UploadService uploads;

	private final PermissionEvaluator permissions;

	BackofficeUploadController(UploadService uploads, PermissionEvaluator permissions) {
		this.uploads = uploads;
		this.permissions = permissions;
	}

	@Override
	@RequiresPermission(
			value = { Permission.CATALOG_MANAGE, Permission.REFUND_PROCESS, Permission.EXPENSE_MANAGE }, anyOf = true)
	public ResponseEntity<UploadIntentDto> createUpload(UploadIntentRequestDto body, String xCsrfToken) {
		UUID userId = AuthenticatedSession.require().userId();
		require(userId, body.getPurpose().getValue());
		UploadService.UploadIntent intent = this.uploads.createIntent(body.getPurpose().getValue(), body.getFileName(),
				body.getContentType().getValue(), body.getSizeBytes(), body.getChecksumSha256(), userId);
		return ResponseEntity.created(URI.create("/api/backoffice/v1/uploads/" + intent.storedObjectId()))
			.body(new UploadIntentDto(intent.storedObjectId(),
					new UploadIntentUploadDto(UploadIntentUploadDto.MethodEnum.PUT, intent.url(), intent.headers(),
							intent.expiresAt().atOffset(ZoneOffset.UTC)),
					new UploadIntentConstraintsDto(intent.maxSizeBytes(), intent.allowedMimeTypes())));
	}

	/**
	 * Only the uploader finalizes (Decision AF2), so holding any upload permission is enough here, except for an
	 * expense receipt, which needs its store-wide permission again (Decision BP2).
	 */
	@Override
	@RequiresPermission(
			value = { Permission.CATALOG_MANAGE, Permission.REFUND_PROCESS, Permission.EXPENSE_MANAGE }, anyOf = true)
	public ResponseEntity<UploadFinalizedDto> finalizeUpload(UUID storedObjectId, String xCsrfToken) {
		UUID userId = AuthenticatedSession.require().userId();
		this.uploads.purposeOf(storedObjectId)
			.filter(UploadPurposeDto.EXPENSE_RECEIPT.getValue()::equals)
			.ifPresent(purpose -> require(userId, purpose));
		UploadService.FinalizedUpload done = this.uploads.finalizeUpload(storedObjectId, userId);
		return ResponseEntity.ok(new UploadFinalizedDto(done.storedObjectId(),
				UploadFinalizedDto.StatusEnum.fromValue(done.status()), done.detectedMimeType(), done.sizeBytes(),
				done.width(), done.height(), done.publicUrl()));
	}

	/**
	 * The permission follows the purpose (API 06 §1): at any Branch for images and refund evidence (BE #186), from a
	 * STORE role only for an expense receipt (Decision BP2).
	 */
	private void require(UUID userId, String purpose) {
		boolean receipt = UploadPurposeDto.EXPENSE_RECEIPT.getValue().equals(purpose);
		Permission needed = receipt ? Permission.EXPENSE_MANAGE
				: UploadPurposeDto.REFUND_EVIDENCE.getValue().equals(purpose) ? Permission.REFUND_PROCESS
						: Permission.CATALOG_MANAGE;
		boolean granted = receipt ? this.permissions.scopeOf(userId, needed).everyBranch()
				: this.permissions.evaluate(userId, needed, Optional.empty()) == AccessDecision.GRANTED;
		if (!granted) {
			throw new DomainException(CommonErrorCode.PERMISSION_DENIED, "Missing permission " + needed);
		}
	}

}
