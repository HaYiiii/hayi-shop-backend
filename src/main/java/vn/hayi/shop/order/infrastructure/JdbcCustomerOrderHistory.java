package vn.hayi.shop.order.infrastructure;

import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.promotion.api.CustomerOrderHistory;

/** {@link CustomerOrderHistory} from {@code ord_order}: pending, in progress and finished Orders all count (BU7). */
@Component
class JdbcCustomerOrderHistory implements CustomerOrderHistory {

	private final JdbcClient jdbc;

	JdbcCustomerOrderHistory(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public boolean hasOrdered(UUID customerId) {
		return this.jdbc
			.sql("SELECT EXISTS (SELECT 1 FROM ord_order WHERE customer_id = ? AND status <> 'CANCELLED')")
			.param(UuidBinary.toBytes(customerId))
			.query(Boolean.class)
			.single();
	}

}
