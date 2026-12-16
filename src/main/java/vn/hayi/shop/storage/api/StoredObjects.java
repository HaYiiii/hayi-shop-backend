package vn.hayi.shop.storage.api;

import java.net.URI;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * How business contexts use stored files they link (Storage §18.1, §18.3, Decision AF3): look one up before linking
 * it, archive it when the link goes. Implemented by the Storage module.
 */
public interface StoredObjects {

	Optional<StoredObjectInfo> find(UUID storedObjectId);

	/**
	 * As {@link #find}, under a shared row lock held until the caller's transaction ends: call it in the transaction
	 * that links the object, so the cleanup cannot remove it in between (BE #182). Needs a transaction.
	 */
	Optional<StoredObjectInfo> findForUse(UUID storedObjectId);

	/** The known ones among {@code storedObjectIds}, by id, for a page of images. */
	Map<UUID, StoredObjectInfo> findAll(Collection<UUID> storedObjectIds);

	/**
	 * {@code ACTIVE → ARCHIVED} once no business link uses it (Decision W7); the job that deletes the bytes comes in
	 * S7. Archiving an archived object again is a no-op.
	 * @throws IllegalStateException when the object is unknown or neither {@code ACTIVE} nor {@code ARCHIVED}
	 */
	void archive(UUID storedObjectId);

	/**
	 * A short-lived signed {@code GET} of an {@code ACTIVE} object (API 06 §2: at most 5 minutes). The caller has
	 * already decided the user may see it; Storage does not authorize.
	 * @return empty when the object is unknown or not {@code ACTIVE}
	 */
	Optional<DownloadLink> downloadLink(UUID storedObjectId);

	/** API 06 §2: {@code { url, expiresAt }}. */
	record DownloadLink(URI url, Instant expiresAt) {
	}

}
