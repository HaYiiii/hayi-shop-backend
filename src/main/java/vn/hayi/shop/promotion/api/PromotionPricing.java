package vn.hayi.shop.promotion.api;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * What Promotions take off a checkout (Promotion §10.5–10.8, API 03 §2, Decisions BT and BU). Reads only: nothing
 * is consumed (BT4); the Order consumes usage when it is placed (BE #262).
 */
public interface PromotionPricing {

	/**
	 * Running {@code AUTOMATIC} Promotions, plus the Promotion of {@code couponCode} when there is one, applied to
	 * {@code basket}.
	 */
	Result price(Basket basket);

	/**
	 * @param orderedAt when the order is placed (now, for a preview)
	 * @param slotAt when it is picked up (the slot start)
	 * @param fulfillmentType {@code PICKUP} or {@code DELIVERY}
	 * @param orderType {@code INDIVIDUAL} or {@code GROUP}
	 * @param couponCode as typed, {@code null} for none
	 */
	record Basket(UUID branchId, UUID customerId, Instant orderedAt, Instant slotAt, String fulfillmentType,
			String orderType, List<Line> lines, String couponCode) {

		public Basket {
			lines = List.copyOf(lines);
		}

	}

	/**
	 * An item with a known price; items without one are left out.
	 * @param unitPrice the price of one, options included
	 */
	record Line(UUID ref, UUID productId, int quantity, long unitPrice, long grossLineTotal) {
	}

	/**
	 * @param applied product discounts first, then order discounts, in the order they applied
	 * @param productDiscountByRef each line's product discounts; every line of the basket is there
	 * @param orderDiscountByRef each line's share of the order discounts; every line of the basket is there
	 * @param coupon {@code null} when the basket has no coupon
	 */
	record Result(List<Applied> applied, Map<UUID, Long> productDiscountByRef, Map<UUID, Long> orderDiscountByRef,
			Coupon coupon) {

		public Result {
			applied = List.copyOf(applied);
			productDiscountByRef = Map.copyOf(productDiscountByRef);
			orderDiscountByRef = Map.copyOf(orderDiscountByRef);
		}

		public long productDiscountTotal() {
			return this.productDiscountByRef.values().stream().mapToLong(Long::longValue).sum();
		}

		public long orderDiscountTotal() {
			return this.orderDiscountByRef.values().stream().mapToLong(Long::longValue).sum();
		}

	}

	/**
	 * @param scope {@code ORDER}, {@code PRODUCT} or {@code CATEGORY}
	 * @param benefitType {@code PERCENTAGE} or {@code FIXED_AMOUNT}
	 * @param couponCodeId the code that activated it, {@code null} for an automatic one
	 * @param byRef what it takes off each line it touches
	 * @param snapshot the rule as it was applied, JSON, for the Order (ERD 07 {@code promotion_snapshot})
	 */
	record Applied(UUID promotionId, String name, String scope, long amount, boolean viaCoupon, String benefitType,
			UUID couponCodeId, Map<UUID, Long> byRef, String snapshot) {

		public Applied {
			byRef = Map.copyOf(byRef);
		}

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
