package vn.hayi.shop.payment.domain;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import jakarta.persistence.LockModeType;

import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

public interface PaymentRepository extends Repository<Payment, UUID> {

	Payment save(Payment payment);

	Payment saveAndFlush(Payment payment);

	Optional<Payment> findByOrderId(UUID orderId);

	Optional<Payment> findByIdAndBranchId(UUID id, UUID branchId);

	/** The Payment, write-locked until the transaction ends: commands on its transactions run one at a time. */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select p from Payment p where p.orderId = :orderId")
	Optional<Payment> lockByOrderId(UUID orderId);

	/** As {@link #lockByOrderId}, for Staff commands addressed by Payment and Branch. */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select p from Payment p where p.id = :id and p.branchId = :branchId")
	Optional<Payment> lockByIdAndBranchId(UUID id, UUID branchId);

	List<Payment> findByOrderIdIn(Collection<UUID> orderIds);

	@Query("select p.orderId from Payment p where p.branchId = :branchId and p.settlementStatus in :statuses")
	List<UUID> orderIdsAt(UUID branchId, Collection<SettlementStatus> statuses);

}
