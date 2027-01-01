package vn.hayi.shop.promotion.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What Promotions take off a checkout (Promotion §10.6–10.7, API 03 §2, Decision BT). Reads only: nothing is
 * consumed (BT4); the Order consumes usage when it is placed (BE #262).
 */
public interface PromotionPricing {

	/**
	 * Running {@code AUTOMATIC} Promotions of scope {@code ORDER}, plus the Promotion of {@code couponCode} when there
	 * is one, applied to {@code basket}.
	 */
	Result price(Basket basket);

	/**
	 * @param at when the order is for (the slot start)
	 * @param fulfillmentType {@code PICKUP} or {@code DELIVERY}
	 * @param orderType {@code INDIVIDUAL} or {@code GROUP}
	 * @param couponCode as typed, {@code null} for none
	 */
	record Basket(UUID branchId, UUID customerId, Instant at, String fulfillmentType, String orderType,
			List<Line> lines, String couponCode) {

		public Basket {
			lines = List.copyOf(lines);
		}

	}

	/** An item with a known price; items without one are left out. */
	record Line(UUID ref, long grossLineTotal) {
	}

	/**
	 * @param orderDiscountByRef each line's share of the order discounts; every line of the basket is there
	 * @param coupon {@code null} when the basket has no coupon
	 */
	record Result(List<Applied> applied, Map<UUID, Long> orderDiscountByRef, Coupon coupon) {

		public Result {
			applied = List.copyOf(applied);
			orderDiscountByRef = Map.copyOf(orderDiscountByRef);
		}

		public long orderDiscountTotal() {
			return this.applied.stream().mapToLong(Applied::amount).sum();
		}

	}

	/** @param scope {@code ORDER} for now */
	record Applied(UUID promotionId, String name, String scope, long amount, boolean viaCoupon) {
	}

	/**
	 * @param code stored form (upper case)
	 * @param reason {@code null} when applied; else {@code COUPON_INVALID}, {@code COUPON_NOT_ELIGIBLE} or
	 * {@code COUPON_USAGE_EXHAUSTED}
	 */
	record Coupon(String code, CouponStatus status, String reason) {
	}

	enum CouponStatus {

		APPLIED, NOT_APPLIED

	}

}
