package vn.hayi.shop.order.domain;

import java.util.Optional;
import java.util.UUID;

import org.springframework.data.repository.Repository;

public interface OrderRepository extends Repository<Order, UUID> {

	/** Inserts now, so a duplicate {@code orderCode} fails here on {@code uk_ord_order__order_code}. */
	Order saveAndFlush(Order order);

	Optional<Order> findById(UUID id);

	boolean existsByOrderCode(String orderCode);

}
