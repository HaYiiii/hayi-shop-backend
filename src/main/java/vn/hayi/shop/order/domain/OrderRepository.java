package vn.hayi.shop.order.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.LockModeType;

import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface OrderRepository extends Repository<Order, UUID> {

	/** Inserts now, so a duplicate {@code orderCode} fails here on {@code uk_ord_order__order_code}. */
	Order saveAndFlush(Order order);

	Optional<Order> findById(UUID id);

	/** The Order only when it belongs to this Branch (API README §3.1). */
	Optional<Order> findByIdAndBranchId(UUID id, UUID branchId);

	/** Many Orders by id, in no particular order; their items come in batches ({@code @BatchSize}). */
	List<Order> findByIdIn(Collection<UUID> ids);

	/** The ids of a Branch's Orders for one requested day: what the Board's {@code paymentState} filter reads. */
	@Query("select o.id from SalesOrder o where o.branchId = :branchId and o.requestedDate = :requestedDate")
	List<UUID> idsAt(UUID branchId, LocalDate requestedDate);

	/** The Order only when it is this Customer's (API README §3.2). */
	Optional<Order> findByIdAndCustomerId(UUID id, UUID customerId);

	/**
	 * As {@link #findByIdAndCustomerId}, holding the row ({@code FOR UPDATE}) until the transaction ends, for a
	 * command: a second command waits, then sees the first one's result. Without it, two cancels both took a shared
	 * lock through the new timeline row's FK and then deadlocked on the Order update (PR #135).
	 */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select o from SalesOrder o where o.id = :id and o.customerId = :customerId")
	Optional<Order> lockByIdAndCustomerId(UUID id, UUID customerId);

	/** As {@link #lockByIdAndCustomerId}, for a Staff command at this Branch (API README §3.1). */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select o from SalesOrder o where o.id = :id and o.branchId = :branchId")
	Optional<Order> lockByIdAndBranchId(UUID id, UUID branchId);

	boolean existsByOrderCode(String orderCode);

	/**
	 * A Customer's Orders, newest {@code placedAt} first with the id breaking ties, strictly after the keyset position
	 * ({@code beforePlacedAt}, {@code beforeId}) when one is given (API README §5); uses
	 * {@code ix_ord_order__customer_placed}.
	 * @param branchId {@code null} = every Branch
	 */
	@Query("""
			select o from SalesOrder o
			where o.customerId = :customerId
			  and o.status in :statuses
			  and (:branchId is null or o.branchId = :branchId)
			  and (:beforePlacedAt is null or o.placedAt < :beforePlacedAt
			       or (o.placedAt = :beforePlacedAt and o.id < :beforeId))
			order by o.placedAt desc, o.id desc
			""")
	List<Order> history(UUID customerId, Collection<OrderStatus> statuses, UUID branchId, Instant beforePlacedAt,
			UUID beforeId, Limit limit);

}
