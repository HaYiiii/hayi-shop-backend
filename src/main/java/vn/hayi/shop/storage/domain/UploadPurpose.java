package vn.hayi.shop.storage.domain;

import java.util.List;

/**
 * What a file is for, with its upload policy (API 06 §1): visibility, size limit, accepted types and the key prefix.
 * The image purposes came with S2 (Decision AF1); payment evidence with S7 (BE #160).
 */
public enum UploadPurpose {

	PRODUCT_IMAGE("product", Visibility.PUBLIC, FileType.IMAGES),
	CATEGORY_IMAGE("category", Visibility.PUBLIC, FileType.IMAGES),
	/** A Customer's transfer screenshot or receipt: never public (Storage §18.7). */
	PAYMENT_EVIDENCE("payment-evidence", Visibility.PRIVATE, List.of(FileType.values())),
	/** Staff proof that a Refund was paid back (Decision BK7, BE #186): never public either. */
	REFUND_EVIDENCE("refund-evidence", Visibility.PRIVATE, List.of(FileType.values())),
	/** The photo of a bill in the expense ledger (Decision BO, BE #242): never public. */
	EXPENSE_RECEIPT("expense-receipt", Visibility.PRIVATE, List.of(FileType.values()));

	/** 5 MB (API 06 §1), for every purpose taken by upload. */
	public static final long MAX_UPLOAD_BYTES = 5L * 1024 * 1024;

	private final String keyPrefix;

	private final Visibility visibility;

	private final List<FileType> allowedTypes;

	UploadPurpose(String keyPrefix, Visibility visibility, List<FileType> allowedTypes) {
		this.keyPrefix = keyPrefix;
		this.visibility = visibility;
		this.allowedTypes = allowedTypes;
	}

	public Visibility visibility() {
		return this.visibility;
	}

	public long maxSizeBytes() {
		return MAX_UPLOAD_BYTES;
	}

	public List<FileType> allowedTypes() {
		return this.allowedTypes;
	}

	String keyPrefix() {
		return this.keyPrefix;
	}

}
