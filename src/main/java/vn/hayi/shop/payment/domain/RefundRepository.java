package vn.hayi.shop.payment.domain;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface RefundRepository extends JpaRepository<Refund, UUID> {

	List<Refund> findByPaymentIdOrderByCreatedAtAscIdAsc(UUID paymentId);

	java.util.Optional<Refund> findByIdAndPaymentId(UUID id, UUID paymentId);

	/** Whether a Refund already holds this evidence (Decision BK7: one proof, one Refund). */
	boolean existsByEvidenceObjectId(UUID evidenceObjectId);

	/** The sum of the Payment's Refunds in {@code statuses}; read under the Payment lock to be exact. */
	@Query("SELECT COALESCE(SUM(r.amount), 0) FROM Refund r WHERE r.paymentId = :paymentId AND r.status IN :statuses")
	long sumAmount(@Param("paymentId") UUID paymentId, @Param("statuses") Collection<RefundStatus> statuses);

}
