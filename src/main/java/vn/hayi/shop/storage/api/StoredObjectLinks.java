package vn.hayi.shop.storage.api;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

/**
 * Implemented by the business context that links the stored objects of one purpose, so the Orphan File Cleanup can
 * tell an {@code ACTIVE} object nobody linked from one in use (Storage §18.3, §18.8, BE #182) without Storage
 * depending on that context. Only purposes with an implementation are ever checked; the others are never touched
 * while {@code ACTIVE}.
 */
public interface StoredObjectLinks {

	StoredObjectInfo.Purpose purpose();

	/**
	 * The ones among {@code storedObjectIds} that are linked now. Storage calls it in its own transaction while it
	 * holds those objects' row locks, so a link written under {@link StoredObjects#findForUse} is always seen.
	 */
	Set<UUID> linked(Collection<UUID> storedObjectIds);

}
