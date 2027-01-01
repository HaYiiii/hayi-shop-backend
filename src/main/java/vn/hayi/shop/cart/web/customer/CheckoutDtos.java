package vn.hayi.shop.cart.web.customer;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.identity.api.CustomerContacts;
import vn.hayi.shop.platform.web.InvalidFieldsException;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutAppliedPromotionDto;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutCouponDto;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutIssueCodeDto;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutIssueDto;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutIssueSeverityDto;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutLineDto;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutPaymentOptionDto;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutPreviewRequestRecipientDto;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutPricingResultDto;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutPricingResultFulfillmentDto;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutPricingResultRecipientDto;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutTotalsDto;

/**
 * The customer contract's checkout shapes for the preview (API 03 §2). Create Order renders the same contract types in
 * its own web layer ({@code order.web.customer.CheckoutDtos}): web mapping stays out of {@code cart.api}.
 */
final class CheckoutDtos {

	private CheckoutDtos() {
	}

	/**
	 * The checkout input of a request body, checked: a slot for {@code SCHEDULED}, a non-blank recipient name and a
	 * Vietnamese phone. {@code couponCode} is checked for format by the schema; {@code null} = the Cart's (BT1).
	 * @throws InvalidFieldsException {@code 400} with one entry per wrong field
	 */
	public static CheckoutPreview.Request request(boolean scheduled, LocalDate requestedDate, String slotStart,
			CheckoutPreviewRequestRecipientDto recipientBody, String couponCode, boolean couponAppliedBefore,
			String paymentMethod, CustomerContacts contacts) {
		List<InvalidFieldsException.Violation> violations = new ArrayList<>();
		LocalTime start = null;
		if (scheduled) {
			if (requestedDate == null) {
				violations.add(new InvalidFieldsException.Violation("fulfillment.requestedDate", "REQUIRED"));
			}
			if (slotStart == null) {
				violations.add(new InvalidFieldsException.Violation("fulfillment.slotStart", "REQUIRED"));
			}
			else {
				start = LocalTime.parse(slotStart);
			}
		}
		CheckoutPreview.Recipient recipient = null;
		if (recipientBody != null) {
			String name = recipientBody.getName().strip();
			if (name.isEmpty()) {
				violations.add(new InvalidFieldsException.Violation("recipient.name", "NOT_BLANK"));
			}
			String phone = contacts.normalizePhone(recipientBody.getPhone()).orElse(null);
			if (phone == null) {
				violations.add(new InvalidFieldsException.Violation("recipient.phone", "PHONE_INVALID"));
			}
			recipient = new CheckoutPreview.Recipient(name, phone);
		}
		if (!violations.isEmpty()) {
			throw new InvalidFieldsException(violations);
		}
		return new CheckoutPreview.Request(scheduled, requestedDate, start, recipient, paymentMethod, couponCode,
				couponAppliedBefore);
	}

	public static CheckoutPricingResultDto toDto(CheckoutPreview preview) {
		CheckoutPreview.Totals totals = preview.totals();
		CheckoutPreview.Fulfillment fulfillment = preview.fulfillment();
		return new CheckoutPricingResultDto(
				CheckoutPricingResultDto.PricingResultEnum.fromValue(preview.pricingResult().name()),
				preview.fingerprint(), preview.cartVersion(),
				preview.lines().stream().map(CheckoutDtos::toDto).toList(),
				preview.appliedPromotions()
					.stream()
					.map(one -> new CheckoutAppliedPromotionDto(one.promotionId(), one.name(),
							CheckoutAppliedPromotionDto.ScopeEnum.fromValue(one.scope()), one.amount(), one.viaCoupon()))
					.toList(),
				(preview.coupon() != null) ? new CheckoutCouponDto(preview.coupon().code(),
						CheckoutCouponDto.StatusEnum.fromValue(preview.coupon().status()),
						(preview.coupon().reason() != null)
								? CheckoutCouponDto.ReasonEnum.fromValue(preview.coupon().reason()) : null)
						: null,
				new CheckoutTotalsDto(totals.grossProductSubtotal(), totals.productDiscountTotal(),
						totals.orderDiscountTotal(), totals.deliveryFee(), totals.deliveryDiscountTotal(),
						totals.grandTotal()),
				new CheckoutPricingResultFulfillmentDto(
						fulfillment.ok() ? CheckoutPricingResultFulfillmentDto.StatusEnum.OK
								: CheckoutPricingResultFulfillmentDto.StatusEnum.BLOCKED,
						fulfillment.requestedDate(), time(fulfillment.slotStart()), time(fulfillment.slotEnd())),
				new CheckoutPricingResultRecipientDto(preview.recipient().name(), preview.recipient().phone()),
				toDto(preview.payment()), preview.availablePaymentMethods().stream().map(CheckoutDtos::toDto).toList(),
				preview.issues().stream().map(CheckoutDtos::toDto).toList());
	}

	public static CheckoutIssueDto toDto(CheckoutPreview.Issue issue) {
		return new CheckoutIssueDto(CheckoutIssueCodeDto.fromValue(issue.code()),
				CheckoutIssueSeverityDto.fromValue(issue.severity().name()))
			.cartItemId(issue.cartItemId());
	}

	private static CheckoutLineDto toDto(CheckoutPreview.Line line) {
		return new CheckoutLineDto(line.cartItemId(), line.quantity(), line.unitPrice(), line.previousUnitPrice(),
				CheckoutLineDto.PriceChangeEnum.fromValue(line.priceChange().name()), line.grossLineTotal(),
				line.productDiscountAmount(), line.orderDiscountAllocated(), line.netLineTotal(),
				line.issues().stream().map(CheckoutDtos::toDto).toList());
	}

	private static CheckoutPaymentOptionDto toDto(CheckoutPreview.PaymentOption option) {
		return new CheckoutPaymentOptionDto(CheckoutPaymentOptionDto.MethodEnum.fromValue(option.method()),
				CheckoutPaymentOptionDto.PrepaymentRequirementEnum.fromValue(option.prepaymentRequirement()),
				option.requiredPrepaymentAmount())
			.paymentDueInMinutes(option.paymentDueInMinutes());
	}

	private static String time(LocalTime time) {
		return (time != null) ? time.toString() : null;
	}

}
