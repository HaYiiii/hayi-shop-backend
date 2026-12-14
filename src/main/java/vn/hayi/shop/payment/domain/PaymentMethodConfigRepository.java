package vn.hayi.shop.payment.domain;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.repository.Repository;

/** The configs for every order type ({@code order_type IS NULL}), the only ones in the MVP. */
public interface PaymentMethodConfigRepository extends Repository<PaymentMethodConfig, UUID> {

	/** Writes now, so a concurrent first save fails here on {@code uk_pay_payment_method_config__branch_method_type}. */
	PaymentMethodConfig saveAndFlush(PaymentMethodConfig config);

	Optional<PaymentMethodConfig> findByBranchIdAndMethodAndOrderTypeIsNull(UUID branchId, PaymentMethod method);

	List<PaymentMethodConfig> findByBranchIdAndOrderTypeIsNull(UUID branchId);

}
