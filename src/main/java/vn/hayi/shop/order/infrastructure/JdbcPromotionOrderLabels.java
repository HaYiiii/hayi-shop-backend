package vn.hayi.shop.order.infrastructure;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.promotion.api.PromotionOrderLabels;

/** {@link PromotionOrderLabels} from {@code ord_order}: code and recipient as placed, in one query. */
@Component
class JdbcPromotionOrderLabels implements PromotionOrderLabels {

	private final JdbcClient jdbc;

	JdbcPromotionOrderLabels(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public Map<UUID, OrderLabel> labels(Collection<UUID> orderIds) {
		Map<UUID, OrderLabel> labels = new HashMap<>();
		if (orderIds.isEmpty()) {
			return labels;
		}
		List<byte[]> ids = orderIds.stream().distinct().map(UuidBinary::toBytes).toList();
		this.jdbc.sql("SELECT id, order_code, recipient_name, recipient_phone FROM ord_order WHERE id IN (:ids)")
			.param("ids", ids)
			.query((rs, n) -> Map.entry(UuidBinary.fromBytes(rs.getBytes("id")), new OrderLabel(
					rs.getString("order_code"), rs.getString("recipient_name"), rs.getString("recipient_phone"))))
			.list()
			.forEach(entry -> labels.put(entry.getKey(), entry.getValue()));
		return labels;
	}

}
