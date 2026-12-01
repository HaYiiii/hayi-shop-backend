package vn.hayi.shop.payment.domain;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.repository.Repository;

public interface PaymentRepository extends Repository<Payment, UUID> {

	Payment save(Payment payment);

	Optional<Payment> findByOrderId(UUID orderId);

}
