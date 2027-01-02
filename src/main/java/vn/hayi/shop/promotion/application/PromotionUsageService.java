package vn.hayi.shop.promotion.application;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.promotion.api.PromotionPricing;
import vn.hayi.shop.promotion.api.PromotionUsage;
import vn.hayi.shop.promotion.domain.Promotion;
import vn.hayi.shop.promotion.domain.PromotionConfig;
import vn.hayi.shop.promotion.domain.PromotionErrorCode;
import vn.hayi.shop.promotion.domain.PromotionRepository;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * {@link PromotionUsage} (Promotion §10.9, ERD 10): each limit is a row of {@code prm_usage_counter} moved by a
 * conditional {@code UPDATE}, which takes the row lock, so two Orders racing for the last use cannot both get it; the
 * coupon's redemptions the same way on {@code prm_coupon_code}. Then one {@code CONSUME} row per Promotion in
 * {@code prm_promotion_usage}, which the preview's counts read (BT4).
 */
@Service
class PromotionUsageService implements PromotionUsage {

	private final JdbcClient jdbc;

	private final PromotionRepository promotions;

	PromotionUsageService(JdbcClient jdbc, PromotionRepository promotions) {
		this.jdbc = jdbc;
		this.promotions = promotions;
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public void consume(UUID orderId, UUID customerId, UUID branchId, Instant orderedAt,
			List<PromotionPricing.Applied> applied) {
		String day = LocalDate.ofInstant(orderedAt, BranchTime.DEFAULT_ZONE).toString();
		// Sorted by Promotion id as MySQL orders BINARY(16) (unsigned bytes), the order a cancel's restore locks them
		// in too, so no two transactions lock the same Promotions in opposite orders.
		List<PromotionPricing.Applied> sorted = applied.stream()
			.sorted(Comparator.comparing(one -> UuidBinary.toBytes(one.promotionId()), Arrays::compareUnsigned))
			.toList();
		for (PromotionPricing.Applied one : sorted) {
			// The Promotion's row lock serializes its usage: without it two Orders inserting the same new counter row
			// (every day's first DAILY row, say) deadlock on INSERT IGNORE (as in BE #269).
			lock(one.promotionId());
			Promotion promotion = this.promotions.findById(one.promotionId())
				.orElseThrow(() -> exhausted(one.promotionId()));
			PromotionConfig.Limits limits = promotion.config().usageLimits();
			List<Counter> counters = new ArrayList<>();
			counters.add(new Counter("TOTAL", "*", limits.total()));
			counters.add(new Counter("DAILY", day, limits.daily()));
			counters.add(new Counter("BRANCH", hex(branchId), limits.perBranch()));
			counters.add(new Counter("CUSTOMER", hex(customerId), limits.perCustomer()));
			for (Counter counter : counters) {
				if (counter.limit() != null && !take(one.promotionId(), counter, orderedAt)) {
					throw exhausted(one.promotionId());
				}
			}
			if (one.couponCodeId() != null && !redeem(one.couponCodeId(), orderedAt)) {
				throw exhausted(one.promotionId());
			}
			this.jdbc.sql("""
					INSERT INTO prm_promotion_usage (id, promotion_id, coupon_code_id, order_id, customer_id, branch_id,
					  usage_action, discount_amount, occurred_at)
					VALUES (:id, :promotion, :code, :order, :customer, :branch, 'CONSUME', :amount, :at)""")
				.param("id", UuidBinary.toBytes(UuidV7.generate()))
				.param("promotion", UuidBinary.toBytes(one.promotionId()))
				.param("code", (one.couponCodeId() != null) ? UuidBinary.toBytes(one.couponCodeId()) : null)
				.param("order", UuidBinary.toBytes(orderId))
				.param("customer", UuidBinary.toBytes(customerId))
				.param("branch", UuidBinary.toBytes(branchId))
				.param("amount", one.amount())
				.param("at", orderedAt)
				.update();
		}
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public void restoreForCancellation(UUID orderId, Instant now) {
		for (Consumed consumed : consumedBy(orderId, null)) {
			lock(consumed.promotionId());
			Promotion promotion = this.promotions.findById(consumed.promotionId()).orElseThrow();
			if (promotion.config().cancellationUsagePolicy() == PromotionConfig.CancellationUsagePolicy.RESTORE_USAGE) {
				restore(consumed, now, null, null);
			}
		}
	}

	/**
	 * What an Order consumed: one row per Promotion ({@code promotionId} {@code null} = every one), sorted by Promotion
	 * id like {@link #consume}'s locks.
	 */
	List<Consumed> consumedBy(UUID orderId, UUID promotionId) {
		return this.jdbc.sql("""
				SELECT promotion_id, coupon_code_id, order_id, customer_id, branch_id, discount_amount, occurred_at
				FROM prm_promotion_usage
				WHERE order_id = :order AND usage_action = 'CONSUME' AND (:promotion IS NULL OR promotion_id = :promotion)
				ORDER BY promotion_id""")
			.param("order", UuidBinary.toBytes(orderId))
			.param("promotion", (promotionId != null) ? UuidBinary.toBytes(promotionId) : null)
			.query((rs, n) -> new Consumed(UuidBinary.fromBytes(rs.getBytes("promotion_id")),
					(rs.getBytes("coupon_code_id") != null) ? UuidBinary.fromBytes(rs.getBytes("coupon_code_id")) : null,
					UuidBinary.fromBytes(rs.getBytes("order_id")), UuidBinary.fromBytes(rs.getBytes("customer_id")),
					UuidBinary.fromBytes(rs.getBytes("branch_id")), rs.getLong("discount_amount"),
					rs.getTimestamp("occurred_at").toInstant()))
			.list();
	}

	/** One use an Order consumed. */
	record Consumed(UUID promotionId, UUID couponCodeId, UUID orderId, UUID customerId, UUID branchId,
			long discountAmount, Instant consumedAt) {
	}

	/**
	 * Gives {@code consumed} back, the Promotion's row already locked: a {@code RESTORE} row (unique per Promotion and
	 * Order, so a second restore inserts nothing and changes nothing), then each counter it moved and its coupon.
	 * @param restoredBy the Staff restoring it by hand, with their {@code reason}; both {@code null} for a cancel
	 * @return {@code false} when it was already restored
	 */
	boolean restore(Consumed consumed, Instant now, UUID restoredBy, String reason) {
		int inserted = this.jdbc.sql("""
				INSERT IGNORE INTO prm_promotion_usage (id, promotion_id, coupon_code_id, order_id, customer_id,
				  branch_id, usage_action, discount_amount, occurred_at, restored_by_user_id, restore_reason)
				VALUES (:id, :promotion, :code, :order, :customer, :branch, 'RESTORE', :amount, :at, :by, :reason)""")
			.param("id", UuidBinary.toBytes(UuidV7.generate()))
			.param("promotion", UuidBinary.toBytes(consumed.promotionId()))
			.param("code", (consumed.couponCodeId() != null) ? UuidBinary.toBytes(consumed.couponCodeId()) : null)
			.param("order", UuidBinary.toBytes(consumed.orderId()))
			.param("customer", UuidBinary.toBytes(consumed.customerId()))
			.param("branch", UuidBinary.toBytes(consumed.branchId()))
			.param("amount", consumed.discountAmount())
			.param("at", now)
			.param("by", (restoredBy != null) ? UuidBinary.toBytes(restoredBy) : null)
			.param("reason", reason)
			.update();
		if (inserted == 0) {
			return false;
		}
		// The counters consume moved: a limit's row exists only when it had the limit, and limits are locked once a
		// Promotion has usage, so each existing row is one the Order moved. The daily one goes back on its own day.
		String day = LocalDate.ofInstant(consumed.consumedAt(), BranchTime.DEFAULT_ZONE).toString();
		List<Counter> counters = List.of(new Counter("TOTAL", "*", null), new Counter("DAILY", day, null),
				new Counter("BRANCH", hex(consumed.branchId()), null),
				new Counter("CUSTOMER", hex(consumed.customerId()), null));
		for (Counter counter : counters) {
			this.jdbc.sql("""
					UPDATE prm_usage_counter SET used_count = used_count - 1, updated_at = :now, version = version + 1
					WHERE promotion_id = :promotion AND counter_scope = :scope AND scope_key = :key AND used_count > 0""")
				.param("now", now)
				.param("promotion", UuidBinary.toBytes(consumed.promotionId()))
				.param("scope", counter.scope())
				.param("key", counter.key())
				.update();
		}
		if (consumed.couponCodeId() != null) {
			this.jdbc.sql("""
					UPDATE prm_coupon_code
					-- Left to right again: the status reads the count before it moves; DISABLED stays DISABLED.
					SET status = CASE WHEN status = 'EXHAUSTED'
					                       AND (max_redemptions IS NULL OR redeemed_count - 1 < max_redemptions)
					                  THEN 'ACTIVE' ELSE status END,
					    redeemed_count = redeemed_count - 1, updated_at = :now, version = version + 1
					WHERE id = :id AND redeemed_count > 0""")
				.param("now", now)
				.param("id", UuidBinary.toBytes(consumed.couponCodeId()))
				.update();
		}
		return true;
	}

	/** The Promotion's row lock that serializes its usage; unknown → {@code PROMOTION_USAGE_EXHAUSTED}. */
	void lock(UUID promotionId) {
		boolean found = this.jdbc.sql("SELECT id FROM prm_promotion WHERE id = ? FOR UPDATE")
			.param(UuidBinary.toBytes(promotionId))
			.query(byte[].class)
			.optional()
			.isPresent();
		if (!found) {
			throw exhausted(promotionId);
		}
	}

	private record Counter(String scope, String key, Integer limit) {
	}

	/** One more use under {@code counter}'s limit, or {@code false} when it is reached. */
	private boolean take(UUID promotionId, Counter counter, Instant now) {
		byte[] promotion = UuidBinary.toBytes(promotionId);
		this.jdbc.sql("""
				INSERT IGNORE INTO prm_usage_counter (id, promotion_id, counter_scope, scope_key, used_count, updated_at)
				VALUES (:id, :promotion, :scope, :key, 0, :now)""")
			.param("id", UuidBinary.toBytes(UuidV7.generate()))
			.param("promotion", promotion)
			.param("scope", counter.scope())
			.param("key", counter.key())
			.param("now", now)
			.update();
		return this.jdbc.sql("""
				UPDATE prm_usage_counter SET used_count = used_count + 1, updated_at = :now, version = version + 1
				WHERE promotion_id = :promotion AND counter_scope = :scope AND scope_key = :key AND used_count < :limit""")
			.param("now", now)
			.param("promotion", promotion)
			.param("scope", counter.scope())
			.param("key", counter.key())
			.param("limit", counter.limit())
			.update() == 1;
	}

	/** One more redemption of an {@code ACTIVE} code; the last one it allows marks it {@code EXHAUSTED}. */
	private boolean redeem(UUID codeId, Instant now) {
		return this.jdbc.sql("""
				UPDATE prm_coupon_code
				-- MySQL assigns left to right: the status reads the count before it moves.
				SET status = CASE WHEN max_redemptions IS NOT NULL AND redeemed_count + 1 >= max_redemptions
				                  THEN 'EXHAUSTED' ELSE status END,
				    redeemed_count = redeemed_count + 1, updated_at = :now, version = version + 1
				WHERE id = :id AND status = 'ACTIVE'
				  AND (max_redemptions IS NULL OR redeemed_count < max_redemptions)""")
			.param("now", now)
			.param("id", UuidBinary.toBytes(codeId))
			.update() == 1;
	}

	private static String hex(UUID id) {
		return id.toString().replace("-", "");
	}

	private static DomainException exhausted(UUID promotionId) {
		return new DomainException(PromotionErrorCode.PROMOTION_USAGE_EXHAUSTED,
				"Promotion " + promotionId + " has no use left");
	}

}
