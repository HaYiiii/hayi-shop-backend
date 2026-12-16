package vn.hayi.shop.storage.domain;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface StoredObjectRepository extends Repository<StoredObject, UUID> {

	StoredObject saveAndFlush(StoredObject object);

	Optional<StoredObject> findById(UUID id);

	List<StoredObject> findByIdIn(Collection<UUID> ids);

	/** {@code FOR SHARE}: a business context links the object while the cleanup cannot mark it (BE #182). */
	@Lock(LockModeType.PESSIMISTIC_READ)
	@Query("select o from StoredObject o where o.id = :id")
	Optional<StoredObject> lockForShareById(UUID id);

}
