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

	/** As {@link #lockByOrderId}, for the Payment jobs (BE #164). */
	@Lock(LockModeType.PESSIMISTIC_WRITE)
	@Query("select p from Payment p where p.id = :id")
	Optional<Payment> lockById(UUID id);

	List<Payment> findByOrderIdIn(Collection<UUID> orderIds);

}
