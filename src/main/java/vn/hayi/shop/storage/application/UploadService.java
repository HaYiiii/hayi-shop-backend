package vn.hayi.shop.storage.application;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.error.RuleViolationsException.Violation;
import vn.hayi.shop.storage.domain.FileType;
import vn.hayi.shop.storage.domain.StorageErrorCode;
import vn.hayi.shop.storage.domain.StoredObject;
import vn.hayi.shop.storage.domain.StoredObjectRepository;
import vn.hayi.shop.storage.domain.StoredObjectStatus;
import vn.hayi.shop.storage.domain.UploadPurpose;
import vn.hayi.shop.storage.domain.Visibility;

/**
 * Upload intent and finalize (Storage §18.5–18.6, API 06 §1, Decision G8, AF1–AF2): the browser sends the bytes
 * straight to object storage, then the server checks them. No business Audit: the context that links the file
 * audits that (AF4).
 */
@Service
public class UploadService {

	private final StoredObjectRepository objects;

	private final ObjectStore store;

	private final Clock clock;

	private final TransactionTemplate transactions;

	private final CustomerUploadQuota customerQuota;

	UploadService(StoredObjectRepository objects, ObjectStore store, Clock clock,
			PlatformTransactionManager transactionManager, CustomerUploadQuota customerQuota) {
		this.objects = objects;
		this.store = store;
		this.clock = clock;
		this.transactions = new TransactionTemplate(transactionManager);
		this.customerQuota = customerQuota;
	}

	/**
	 * A Customer's intent (BE #160), within the per-Customer limits (BE #173).
	 * @throws vn.hayi.shop.shared.error.ThrottledException {@code 429 RATE_LIMITED} over a limit
	 */
	@Transactional
	public UploadIntent createCustomerIntent(String purpose, String fileName, String contentType, long sizeBytes,
			String checksumSha256, UUID customerUserId) {
		this.customerQuota.acquire(customerUserId);
		return createIntent(purpose, fileName, contentType, sizeBytes, checksumSha256, customerUserId);
	}

	/** A new intent with its pre-signed {@code PUT}; the web layer has checked the request against the policy. */
	@Transactional
	public UploadIntent createIntent(String purpose, String fileName, String contentType, long sizeBytes,
			String checksumSha256, UUID userId) {
		UploadPurpose uploadPurpose = UploadPurpose.valueOf(purpose);
		FileType type = FileType.ofMimeType(contentType)
			.orElseThrow(() -> new IllegalArgumentException("Not an accepted type: " + contentType));
		if (!uploadPurpose.allowedTypes().contains(type)) {
			// The Backoffice schema takes PDF for refund evidence only (API 06 §1): an image purpose refuses it.
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new Violation("contentType", "NOT_ALLOWED")));
		}
		Instant now = this.clock.instant();
		String bucket = (uploadPurpose.visibility() == Visibility.PUBLIC) ? this.store.publicBucket()
				: this.store.privateBucket();
		StoredObject object = StoredObject.intent(uploadPurpose, this.store.provider(), bucket, fileName, type,
				sizeBytes, checksumSha256, userId, now);
		this.objects.saveAndFlush(object);
		ObjectStore.PresignedPut put = this.store.presignPut(object.getBucket(), object.getObjectKey(),
				type.mimeType(), StoredObject.UPLOAD_TTL);
		return new UploadIntent(object.getId(), put.url().toString(), put.headers(), object.getUploadExpiresAt(),
				uploadPurpose.maxSizeBytes(),
				uploadPurpose.allowedTypes().stream().map(FileType::mimeType).toList());
	}

	/** The purpose of an upload, for a permission that depends on it; empty when there is no such upload. */
	@Transactional(readOnly = true)
	public Optional<String> purposeOf(UUID storedObjectId) {
		return this.objects.findById(storedObjectId).map(object -> object.getPurpose().name());
	}

	/**
	 * Checks the uploaded bytes (Decision AF2). A failed check is kept as {@code FAILED} although the request gets an
	 * error: the transaction commits first, then the error is thrown.
	 */
	public FinalizedUpload finalizeUpload(UUID storedObjectId, UUID userId) {
		Outcome outcome = this.transactions.execute(status -> check(storedObjectId, userId));
		if (outcome.rejection() != null) {
			throw outcome.rejection();
		}
		return outcome.upload();
	}

	/** Any exception rolls back; a failed check is returned instead, so its {@code FAILED} status is committed. */
	private Outcome check(UUID storedObjectId, UUID userId) {
		StoredObject object = this.objects.findById(storedObjectId)
			.orElseThrow(() -> new DomainException(StorageErrorCode.UPLOAD_NOT_FOUND,
					"No stored object " + storedObjectId));
		if (!object.getUploadedByUserId().equals(userId)) {
			throw new DomainException(CommonErrorCode.PERMISSION_DENIED,
					"Only the user who asked for upload " + storedObjectId + " may finalize it");
		}
		object.requirePendingUpload(this.clock.instant());
		ObjectStore.StoredBytes stored = this.store
			.read(object.getBucket(), object.getObjectKey(), object.getPurpose().maxSizeBytes())
			.orElseThrow(() -> new DomainException(StorageErrorCode.UPLOAD_NOT_FOUND_IN_STORAGE,
					"Nothing uploaded yet for " + storedObjectId));
		DomainException rejection = null;
		try {
			object.finalizeWith(stored.size(), (stored.bytes() != null) ? stored.bytes() : new byte[0],
					this.clock.instant());
		}
		catch (DomainException ex) {
			rejection = ex;
		}
		save(object);
		return new Outcome(FinalizedUpload.of(object, publicUrl(object)), rejection);
	}

	private record Outcome(FinalizedUpload upload, DomainException rejection) {
	}

	/** Two finalize calls at once: the later one loses the optimistic lock, which is the same as "already done". */
	private void save(StoredObject object) {
		try {
			this.objects.saveAndFlush(object);
		}
		catch (OptimisticLockingFailureException ex) {
			throw new DomainException(StorageErrorCode.UPLOAD_ALREADY_FINALIZED,
					"Stored object " + object.getId() + " was finalized concurrently");
		}
	}

	private String publicUrl(StoredObject object) {
		return (object.getStatus() == StoredObjectStatus.ACTIVE && object.getVisibility() == Visibility.PUBLIC)
				? this.store.publicUrl(object.getBucket(), object.getObjectKey()) : null;
	}

	public record UploadIntent(UUID storedObjectId, String url, Map<String, String> headers, Instant expiresAt,
			long maxSizeBytes, List<String> allowedMimeTypes) {
	}

	public record FinalizedUpload(UUID storedObjectId, String status, String detectedMimeType, long sizeBytes,
			Integer width, Integer height, String publicUrl) {

		static FinalizedUpload of(StoredObject object, String publicUrl) {
			return new FinalizedUpload(object.getId(), object.getStatus().name(), object.getDetectedMimeType(),
					object.getSizeBytes(), object.getWidth(), object.getHeight(), publicUrl);
		}

	}

}
