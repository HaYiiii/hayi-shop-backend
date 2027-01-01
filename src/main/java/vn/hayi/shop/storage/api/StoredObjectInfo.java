package vn.hayi.shop.storage.api;

import java.util.UUID;

/**
 * What a business context needs to know about a stored file (Decision AF3). Only an {@code ACTIVE} object may be
 * linked; {@code publicUrl} is set only for an {@code ACTIVE} {@code PUBLIC} one.
 * @param uploadedByUserId who asked for the upload: a context linking a Customer's file checks it is the caller's
 */
public record StoredObjectInfo(UUID storedObjectId, Status status, Visibility visibility, Purpose purpose,
		String publicUrl, UUID uploadedByUserId) {

	public boolean isActive() {
		return this.status == Status.ACTIVE;
	}

	/** Storage §18.4. */
	public enum Status {

		PENDING_UPLOAD, UPLOADED, ACTIVE, QUARANTINED, ARCHIVED, DELETION_PENDING, DELETED, FAILED

	}

	/** Storage §18.7. */
	public enum Visibility {

		PUBLIC, PRIVATE, RESTRICTED

	}

	/** API 06 §1: the image purposes (S2), payment (S7) and refund evidence (S8), expense receipts (S20). */
	public enum Purpose {

		PRODUCT_IMAGE, CATEGORY_IMAGE, PAYMENT_EVIDENCE, REFUND_EVIDENCE, EXPENSE_RECEIPT

	}

}
