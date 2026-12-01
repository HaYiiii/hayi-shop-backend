package vn.hayi.shop.order.web.customer;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.identity.api.CustomerContacts;
import vn.hayi.shop.platform.web.InvalidFieldsException;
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
 * The customer contract's checkout shapes for Create Order (API 03 §3): the order input, checked like the preview's,
 * and the new {@code CheckoutPricingResult} of {@code PRICING_ACK_REQUIRED}. Kept in step with
 * {@code cart.web.customer.CheckoutDtos}, which renders the preview: web mapping stays out of {@code cart.api}.
 */
final class CheckoutDtos {

	private CheckoutDtos() {
	}

	/**
	 * The checkout input of a request body, checked: no coupon yet (S11, Decision AZ1/BA5), a slot for
	 * {@code SCHEDULED}, a non-blank recipient name and a Vietnamese phone.
	 * @throws InvalidFieldsException {@code 400} with one entry per wrong field
	 */
	public static CheckoutPreview.Request request(boolean scheduled, LocalDate requestedDate, String slotStart,
			CheckoutPreviewRequestRecipientDto recipientBody, String couponCode, String paymentMethod,
			CustomerContacts contacts) {
		List<InvalidFieldsException.Violation> violations = new ArrayList<>();
		if (couponCode != null) {
			// Promotions come in S11: refused rather than ignored.
			violations.add(new InvalidFieldsException.Violation("couponCode", "NOT_SUPPORTED"));
		}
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
		return new CheckoutPreview.Request(scheduled, requestedDate, start, recipient, paymentMethod);
	}

	public static CheckoutPricingResultDto toDto(CheckoutPreview preview) {
		CheckoutPreview.Totals totals = preview.totals();
		CheckoutPreview.Fulfillment fulfillment = preview.fulfillment();
		return new CheckoutPricingResultDto(
				CheckoutPricingResultDto.PricingResultEnum.fromValue(preview.pricingResult().name()),
				preview.fingerprint(), preview.cartVersion(),
				preview.lines().stream().map(CheckoutDtos::toDto).toList(), List.of(), null,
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
