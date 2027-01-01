package vn.hayi.shop.promotion.infrastructure;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.promotion.domain.PromotionUsages;

/** Reads {@code prm_promotion_usage} in one query per page of Promotions. */
@Repository
class JdbcPromotionUsages implements PromotionUsages {

	private final JdbcClient jdbc;

	JdbcPromotionUsages(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public Map<UUID, Summary> summaries(Collection<UUID> promotionIds) {
		Map<UUID, Summary> summaries = new HashMap<>();
		promotionIds.forEach(id -> summaries.put(id, Summary.NONE));
		if (promotionIds.isEmpty()) {
			return summaries;
		}
		List<byte[]> ids = promotionIds.stream().map(UuidBinary::toBytes).toList();
		this.jdbc.sql("""
				SELECT promotion_id,
				       SUM(usage_action = 'CONSUME') AS consumed,
				       SUM(usage_action = 'RESTORE') AS restored
				FROM prm_promotion_usage
				WHERE promotion_id IN (:ids)
				GROUP BY promotion_id
				""")
			.param("ids", ids)
			.query((rs, n) -> {
				long consumed = rs.getLong("consumed");
				return Map.entry(UuidBinary.fromBytes(rs.getBytes("promotion_id")),
						new Summary(consumed - rs.getLong("restored"), consumed > 0));
			})
			.list()
			.forEach(entry -> summaries.put(entry.getKey(), entry.getValue()));
		return summaries;
	}

	@Override
	public Counts counts(UUID promotionId, UUID customerId, UUID branchId, Instant dayStart, Instant dayEnd) {
		return this.jdbc.sql("""
				SELECT COALESCE(SUM(CASE usage_action WHEN 'CONSUME' THEN 1 ELSE -1 END), 0) AS total,
				       COALESCE(SUM(CASE WHEN customer_id = :customer
				                         THEN CASE usage_action WHEN 'CONSUME' THEN 1 ELSE -1 END END), 0) AS by_customer,
				       COALESCE(SUM(CASE WHEN branch_id = :branch
				                         THEN CASE usage_action WHEN 'CONSUME' THEN 1 ELSE -1 END END), 0) AS at_branch,
				       COALESCE(SUM(CASE WHEN occurred_at >= :dayStart AND occurred_at < :dayEnd
				                         THEN CASE usage_action WHEN 'CONSUME' THEN 1 ELSE -1 END END), 0) AS on_day
				FROM prm_promotion_usage
				WHERE promotion_id = :promotion
				""")
			.param("promotion", UuidBinary.toBytes(promotionId))
			.param("customer", (customerId != null) ? UuidBinary.toBytes(customerId) : null)
			.param("branch", UuidBinary.toBytes(branchId))
			.param("dayStart", Timestamp.from(dayStart))
			.param("dayEnd", Timestamp.from(dayEnd))
			.query((rs, n) -> new Counts(rs.getLong("total"), rs.getLong("by_customer"), rs.getLong("at_branch"),
					rs.getLong("on_day")))
			.single();
	}

}
