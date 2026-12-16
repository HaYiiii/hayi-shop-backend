package vn.hayi.shop.payment.domain;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.repository.Repository;

/** Transactions are always reached through their Payment. */
public interface PaymentTransactionRepository extends Repository<PaymentTransaction, UUID> {

	PaymentTransaction save(PaymentTransaction transaction);

	/** Oldest first; UUIDv7 ids keep the order of transactions created in the same instant. */
	List<PaymentTransaction> findByPaymentIdOrderByCreatedAtAscIdAsc(UUID paymentId);

	Optional<PaymentTransaction> findByIdAndPaymentId(UUID id, UUID paymentId);

	/** Payment §9.7 dedup: a bank reference counts once per method, across verify and collect. */
	boolean existsByMethodAndProviderReference(PaymentMethod method, String providerReference);

	PaymentTransaction saveAndFlush(PaymentTransaction transaction);

}
