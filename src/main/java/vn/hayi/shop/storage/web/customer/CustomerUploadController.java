package vn.hayi.shop.storage.web.customer;

import java.net.URI;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.web.spec.customer.api.UploadsApi;
import vn.hayi.shop.platform.web.spec.customer.model.UploadFinalizedDto;
import vn.hayi.shop.platform.web.spec.customer.model.UploadIntentConstraintsDto;
import vn.hayi.shop.platform.web.spec.customer.model.UploadIntentDto;
import vn.hayi.shop.platform.web.spec.customer.model.UploadIntentRequestDto;
import vn.hayi.shop.platform.web.spec.customer.model.UploadIntentUploadDto;
import vn.hayi.shop.storage.application.UploadService;

/**
 * Customer uploads (API 06 §1, BE #160): payment evidence only. The request schema limits purpose, type, size and
 * checksum format, so anything else is a {@code 400} before it reaches the service. The Customer is the session's
 * user; only they may finalize their upload.
 */
@RestController
class CustomerUploadController implements UploadsApi {

	private final UploadService uploads;

	CustomerUploadController(UploadService uploads) {
		this.uploads = uploads;
	}

	@Override
	public ResponseEntity<UploadIntentDto> createCustomerUpload(UploadIntentRequestDto body, String xCsrfToken) {
		UploadService.UploadIntent intent = this.uploads.createCustomerIntent(body.getPurpose().getValue(),
				body.getFileName(),
				body.getContentType().getValue(), body.getSizeBytes(), body.getChecksumSha256(),
				AuthenticatedSession.require().userId());
		return ResponseEntity.created(URI.create("/api/customer/v1/uploads/" + intent.storedObjectId()))
			.body(new UploadIntentDto(intent.storedObjectId(),
					new UploadIntentUploadDto(UploadIntentUploadDto.MethodEnum.PUT, intent.url(), intent.headers(),
							intent.expiresAt().atOffset(ZoneOffset.UTC)),
					new UploadIntentConstraintsDto(intent.maxSizeBytes(), intent.allowedMimeTypes())));
	}

	@Override
	public ResponseEntity<UploadFinalizedDto> finalizeCustomerUpload(UUID storedObjectId, String xCsrfToken) {
		UploadService.FinalizedUpload done = this.uploads.finalizeUpload(storedObjectId,
				AuthenticatedSession.require().userId());
		return ResponseEntity.ok(new UploadFinalizedDto(done.storedObjectId(),
				UploadFinalizedDto.StatusEnum.fromValue(done.status()), done.detectedMimeType(), done.sizeBytes(),
				done.width(), done.height(), done.publicUrl()));
	}

}
