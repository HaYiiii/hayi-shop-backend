package vn.hayi.shop.cart.domain;

import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface CartRepository extends Repository<Cart, UUID> {

	@Query("select c from Cart c where c.customerId = :customerId and c.branchId = :branchId and c.status = vn.hayi.shop.cart.domain.CartStatus.ACTIVE")
	Optional<Cart> findActive(UUID customerId, UUID branchId);

	/**
	 * Locks the Cart row, so concurrent changes to one Cart run one after the other, and moves its version once (its
	 * items and {@code updatedAt} are excluded from optimistic locking).
	 * <p>
	 * Call it in a {@code READ_COMMITTED} transaction: the items are loaded afterwards by a plain read, which under
	 * REPEATABLE READ would see the snapshot taken before the lock and miss what a concurrent change just committed.
	 * (A {@code join fetch} does not help: Hibernate reads the join first and locks the Cart row in a follow-on
	 * query.)
	 */
	@Lock(LockModeType.PESSIMISTIC_FORCE_INCREMENT)
	@Query("select c from Cart c where c.customerId = :customerId and c.branchId = :branchId and c.status = vn.hayi.shop.cart.domain.CartStatus.ACTIVE")
	Optional<Cart> findActiveForUpdate(UUID customerId, UUID branchId);

	/**
	 * Locks the Cart row like {@link #findActiveForUpdate} but leaves the version alone, for a change that may turn
	 * out to change nothing (a guest Cart merge sent again, Decision AX3). Same {@code READ_COMMITTED} rule.
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select c from Cart c where c.customerId = :customerId and c.branchId = :branchId and c.status = vn.hayi.shop.cart.domain.CartStatus.ACTIVE")
	Optional<Cart> findActiveLocked(UUID customerId, UUID branchId);

	/**
	 * Moves the version of a Cart that Create Order is placing, inside the Order's transaction (review of PR #131): a
	 * second create of the same Cart, waiting on the lock, then sees another version and answers {@code CART_CHANGED};
	 * a rolled-back Order leaves the version as it was.
	 * @return 1, or 0 when the Cart is no longer at {@code version}
	 */
	@Modifying(flushAutomatically = true)
	@Query("update Cart c set c.version = c.version + 1 where c.id = :id and c.version = :version")
	int reserve(UUID id, long version);

	/** Locks one Cart by id whatever its status, for turning it {@code CONVERTED} (Decision BA4). */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select c from Cart c where c.id = :id")
	Optional<Cart> findByIdLocked(UUID id);

}
