package vn.hayi.shop.cart.api;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

/**
 * A priced PICKUP checkout of one Cart (API 03 §2, Decision AZ), the {@code CheckoutPricingResult}: the preview
 * answers it, and Create Order (S5) prices again the same way. The delivery fee is 0 (PICKUP only). Promotions apply
 * in the preview (S11, Decision BT); Create Order takes them when it consumes usage (BE #262).
 * @param coupon {@code null} without a coupon
 */
public record CheckoutPreview(PricingResult pricingResult, String fingerprint, long cartVersion, List<Line> lines,
		List<AppliedPromotion> appliedPromotions, Coupon coupon, Totals totals, Fulfillment fulfillment,
		Recipient recipient, PaymentOption payment, List<PaymentOption> availablePaymentMethods, List<Issue> issues) {

	public CheckoutPreview {
		lines = List.copyOf(lines);
		appliedPromotions = List.copyOf(appliedPromotions);
		availablePaymentMethods = List.copyOf(availablePaymentMethods);
		issues = List.copyOf(issues);
	}

	public enum PricingResult {

		VALID, REQUIRES_ACKNOWLEDGMENT, BLOCKED

	}

	public enum Severity {

		BLOCKING, ACK_REQUIRED, INFO

	}

	public enum PriceChange {

		UNCHANGED, INCREASED, DECREASED

	}

	/** @param cartItemId the item it is about, or {@code null} for the whole checkout */
	public record Issue(String code, Severity severity, UUID cartItemId) {
	}

	/** {@code unitPrice} and the totals are {@code null} when the Product or size is unknown. */
	public record Line(UUID cartItemId, int quantity, Long unitPrice, Long previousUnitPrice, PriceChange priceChange,
			Long grossLineTotal, long productDiscountAmount, long orderDiscountAllocated, Long netLineTotal,
			List<Issue> issues) {

		public Line {
			issues = List.copyOf(issues);
		}

	}

	public record Totals(long grossProductSubtotal, long productDiscountTotal, long orderDiscountTotal,
			long deliveryFee, long deliveryDiscountTotal, long grandTotal) {
	}

	/** {@code ok} is {@code false} when a Fulfillment issue blocks the order. */
	public record Fulfillment(boolean ok, LocalDate requestedDate, LocalTime slotStart, LocalTime slotEnd) {
	}

	public record Recipient(String name, String phone) {
	}

	/**
	 * The checkout input, already checked by the web layer.
	 * @param scheduled {@code SCHEDULED} timing, with {@code requestedDate} and {@code slotStart}; {@code false} for
	 * {@code ASAP}, which is not offered yet
	 * @param recipient the phone in E.164; {@code null} for the profile's
	 * @param paymentMethod {@code null} for {@code PAY_AT_STORE}
	 * @param couponCode the coupon to try; {@code null} for the Cart's (Decision BT1)
	 * @param couponAppliedBefore the previous preview applied the coupon: losing it is {@code ACK_REQUIRED} (BT2)
	 */
	public record Request(boolean scheduled, LocalDate requestedDate, LocalTime slotStart, Recipient recipient,
			String paymentMethod, String couponCode, boolean couponAppliedBefore) {

		/** Without a coupon of its own: the Cart's applies. */
		public Request(boolean scheduled, LocalDate requestedDate, LocalTime slotStart, Recipient recipient,
				String paymentMethod) {
			this(scheduled, requestedDate, slotStart, recipient, paymentMethod, null, false);
		}

	}

	/** @param scope {@code ORDER} for now */
	public record AppliedPromotion(UUID promotionId, String name, String scope, long amount, boolean viaCoupon) {
	}

	/**
	 * @param code upper case
	 * @param status {@code APPLIED} or {@code NOT_APPLIED}
	 * @param reason the issue code when not applied
	 */
	public record Coupon(String code, String status, String reason) {
	}

	public record PaymentOption(String method, String prepaymentRequirement, long requiredPrepaymentAmount,
			Integer paymentDueInMinutes) {
	}

}
