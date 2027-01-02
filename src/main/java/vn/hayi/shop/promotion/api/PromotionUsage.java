package vn.hayi.shop.promotion.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Consumes Promotion usage when an Order is created (Promotion §10.9, ERD 10): in the caller's transaction, so a
 * failed Order consumes nothing. The hard limits are conditional counter updates, so concurrent creates never go
 * over a limit.
 */
public interface PromotionUsage {

	/**
	 * @param orderedAt the instant the Order was priced at; the daily limit counts its day in
	 * {@code Asia/Ho_Chi_Minh} (Decision BU1)
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PROMOTION_USAGE_EXHAUSTED} when a limit or the
	 * coupon's redemptions are used up
	 */
	void consume(UUID orderId, UUID customerId, UUID branchId, Instant orderedAt, List<PromotionPricing.Applied> applied);

}
