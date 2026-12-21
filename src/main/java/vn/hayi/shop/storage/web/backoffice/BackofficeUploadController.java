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
 * Backoffice uploads (API 06 §1, Decision AF): images, and refund evidence since BE #186. The request schema limits
 * purpose, type, size and checksum format (AF1), so anything else is a {@code 400} before it reaches the service. The
 * permission follows the purpose, at any scope (API 06 §1.1, M1): images are catalog master data
 * ({@code CATALOG_MANAGE}); refund evidence is for who pays Refunds back ({@code REFUND_PROCESS}).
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
	@RequiresPermission(value = { Permission.CATALOG_MANAGE, Permission.REFUND_PROCESS }, anyOf = true)
	public ResponseEntity<UploadIntentDto> createUpload(UploadIntentRequestDto body, String xCsrfToken) {
		UUID userId = AuthenticatedSession.require().userId();
		// API 06 §1.1 (BE #186): the purpose says which permission, at any Branch.
		Permission needed = (body.getPurpose() == UploadPurposeDto.REFUND_EVIDENCE) ? Permission.REFUND_PROCESS
				: Permission.CATALOG_MANAGE;
		if (this.permissions.evaluate(userId, needed, Optional.empty()) != AccessDecision.GRANTED) {
			throw new DomainException(CommonErrorCode.PERMISSION_DENIED, "Missing permission " + needed);
		}
		UploadService.UploadIntent intent = this.uploads.createIntent(body.getPurpose().getValue(), body.getFileName(),
				body.getContentType().getValue(), body.getSizeBytes(), body.getChecksumSha256(), userId);
		return ResponseEntity.created(URI.create("/api/backoffice/v1/uploads/" + intent.storedObjectId()))
			.body(new UploadIntentDto(intent.storedObjectId(),
					new UploadIntentUploadDto(UploadIntentUploadDto.MethodEnum.PUT, intent.url(), intent.headers(),
							intent.expiresAt().atOffset(ZoneOffset.UTC)),
					new UploadIntentConstraintsDto(intent.maxSizeBytes(), intent.allowedMimeTypes())));
	}

	/** Only the uploader finalizes (Decision AF2), so holding either upload permission is enough here. */
	@Override
	@RequiresPermission(value = { Permission.CATALOG_MANAGE, Permission.REFUND_PROCESS }, anyOf = true)
	public ResponseEntity<UploadFinalizedDto> finalizeUpload(UUID storedObjectId, String xCsrfToken) {
		UploadService.FinalizedUpload done = this.uploads.finalizeUpload(storedObjectId,
				AuthenticatedSession.require().userId());
		return ResponseEntity.ok(new UploadFinalizedDto(done.storedObjectId(),
				UploadFinalizedDto.StatusEnum.fromValue(done.status()), done.detectedMimeType(), done.sizeBytes(),
				done.width(), done.height(), done.publicUrl()));
	}

}
