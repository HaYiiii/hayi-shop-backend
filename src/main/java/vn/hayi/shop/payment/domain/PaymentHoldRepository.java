package vn.hayi.shop.payment.domain;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.repository.Repository;

/** Holds are always reached through their Payment. */
public interface PaymentHoldRepository extends Repository<PaymentHold, UUID> {

	PaymentHold save(PaymentHold hold);

	Optional<PaymentHold> findByIdAndPaymentId(UUID id, UUID paymentId);

	/** The active holds (Decision BJ4), oldest first. */
	List<PaymentHold> findByPaymentIdAndReleasedAtIsNullAndHeldUntilAfterOrderByCreatedAtAscIdAsc(UUID paymentId,
			Instant now);

}
