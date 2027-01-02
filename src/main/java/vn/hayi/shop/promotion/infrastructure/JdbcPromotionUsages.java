package vn.hayi.shop.promotion.infrastructure;

import java.time.LocalDate;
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
	public Counts counts(UUID promotionId, UUID customerId, UUID branchId, LocalDate day) {
		// The rows PromotionUsage moves; a missing row is 0 uses.
		return this.jdbc.sql("""
				SELECT COALESCE(SUM(CASE WHEN counter_scope = 'TOTAL' THEN used_count END), 0) AS total,
				       COALESCE(SUM(CASE WHEN counter_scope = 'CUSTOMER' AND scope_key = :customer
				                         THEN used_count END), 0) AS by_customer,
				       COALESCE(SUM(CASE WHEN counter_scope = 'BRANCH' AND scope_key = :branch THEN used_count END), 0)
				         AS at_branch,
				       COALESCE(SUM(CASE WHEN counter_scope = 'DAILY' AND scope_key = :day THEN used_count END), 0)
				         AS on_day
				FROM prm_usage_counter
				WHERE promotion_id = :promotion
				""")
			.param("promotion", UuidBinary.toBytes(promotionId))
			.param("customer", (customerId != null) ? hex(customerId) : "")
			.param("branch", hex(branchId))
			.param("day", day.toString())
			.query((rs, n) -> new Counts(rs.getLong("total"), rs.getLong("by_customer"), rs.getLong("at_branch"),
					rs.getLong("on_day")))
			.single();
	}

	private static String hex(UUID id) {
		return id.toString().replace("-", "");
	}

}
