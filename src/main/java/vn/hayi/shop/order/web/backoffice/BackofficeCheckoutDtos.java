package vn.hayi.shop.order.web.backoffice;

import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import vn.hayi.shop.cart.api.CheckoutForOrders.LineInput;
import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.identity.api.CustomerContacts;
import vn.hayi.shop.order.application.CreateOrderService;
import vn.hayi.shop.payment.api.PaymentObligations.PaymentSummary;
import vn.hayi.shop.platform.web.InvalidFieldsException;
import vn.hayi.shop.platform.web.spec.backoffice.model.CheckoutPricingResultDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CheckoutPricingResultFulfillmentDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CheckoutPricingResultLinesInnerDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CheckoutPricingResultLinesInnerIssuesInnerDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CheckoutPricingResultPaymentDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CheckoutPricingResultRecipientDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CheckoutPricingResultTotalsDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderOnBehalfLineDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderOnBehalfPreviewRequestFulfillmentDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderOnBehalfPreviewRequestRecipientDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderPlacedDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.OrderPlacedPaymentDto;

/**
 * The Backoffice contract's shapes of an order on behalf (API 04 §3.5): the checked input, and the Customer checkout
 * shapes (API 03) as this surface's generated classes. Kept in step with {@code order.web.customer.CheckoutDtos}.
 */
final class BackofficeCheckoutDtos {

	private BackofficeCheckoutDtos() {
	}

	/** The typed lines, in order. */
	static List<LineInput> lines(List<OrderOnBehalfLineDto> lines) {
		return lines.stream()
			.map(line -> new LineInput(line.getProductId(), line.getVariantId(),
					(line.getOptionItemIds() != null) ? line.getOptionItemIds() : List.<UUID>of(), line.getQuantity(),
					(line.getNote() != null && !line.getNote().isBlank()) ? line.getNote().strip() : null))
			.toList();
	}

	/**
	 * The checkout input of an order on behalf, checked: no coupon yet (S11), a non-blank recipient name and a
	 * Vietnamese phone (API 04 §3.5 (c)).
	 * @throws InvalidFieldsException {@code 400} with one entry per wrong field
	 */
	static CheckoutPreview.Request request(OrderOnBehalfPreviewRequestFulfillmentDto fulfillment,
			OrderOnBehalfPreviewRequestRecipientDto recipientBody, String couponCode, String paymentMethod,
			CustomerContacts contacts) {
		List<InvalidFieldsException.Violation> violations = new ArrayList<>();
		if (couponCode != null) {
			violations.add(new InvalidFieldsException.Violation("couponCode", "NOT_SUPPORTED"));
		}
		String name = recipientBody.getName().strip();
		if (name.isEmpty()) {
			violations.add(new InvalidFieldsException.Violation("recipient.name", "NOT_BLANK"));
		}
		String phone = contacts.normalizePhone(recipientBody.getPhone()).orElse(null);
		if (phone == null) {
			violations.add(new InvalidFieldsException.Violation("recipient.phone", "PHONE_INVALID"));
		}
		if (!violations.isEmpty()) {
			throw new InvalidFieldsException(violations);
		}
		return new CheckoutPreview.Request(true, fulfillment.getRequestedDate(),
				LocalTime.parse(fulfillment.getSlotStart()), new CheckoutPreview.Recipient(name, phone), paymentMethod);
	}

	static CheckoutPricingResultDto toDto(CheckoutPreview preview) {
		CheckoutPreview.Totals totals = preview.totals();
		CheckoutPreview.Fulfillment fulfillment = preview.fulfillment();
		return new CheckoutPricingResultDto(
				CheckoutPricingResultDto.PricingResultEnum.fromValue(preview.pricingResult().name()),
				preview.fingerprint(), preview.cartVersion(),
				preview.lines().stream().map(BackofficeCheckoutDtos::toDto).toList(), List.of(), null,
				new CheckoutPricingResultTotalsDto(totals.grossProductSubtotal(), totals.productDiscountTotal(),
						totals.orderDiscountTotal(), totals.deliveryFee(), totals.deliveryDiscountTotal(),
						totals.grandTotal()),
				new CheckoutPricingResultFulfillmentDto(
						fulfillment.ok() ? CheckoutPricingResultFulfillmentDto.StatusEnum.OK
								: CheckoutPricingResultFulfillmentDto.StatusEnum.BLOCKED,
						fulfillment.requestedDate(), time(fulfillment.slotStart()), time(fulfillment.slotEnd())),
				new CheckoutPricingResultRecipientDto(preview.recipient().name(), preview.recipient().phone()),
				toDto(preview.payment()),
				preview.availablePaymentMethods().stream().map(BackofficeCheckoutDtos::toDto).toList(),
				preview.issues().stream().map(BackofficeCheckoutDtos::toDto).toList());
	}

	static OrderPlacedDto toDto(CreateOrderService.Placed placed) {
		PaymentSummary payment = placed.payment();
		return new OrderPlacedDto(placed.orderId(), placed.orderCode(),
				OrderPlacedDto.StatusEnum.fromValue(placed.status()), placed.grandTotal(),
				new OrderPlacedPaymentDto(payment.paymentId(),
						OrderPlacedPaymentDto.MethodEnum.fromValue(payment.method()),
						OrderPlacedPaymentDto.SettlementStatusEnum.fromValue(payment.settlementStatus()),
						payment.requiredPrepaymentAmount(),
						(payment.paymentDueAt() != null) ? payment.paymentDueAt().atOffset(ZoneOffset.UTC) : null,
						(payment.nextAction() != null)
								? OrderPlacedPaymentDto.NextActionEnum.fromValue(payment.nextAction()) : null));
	}

	private static CheckoutPricingResultLinesInnerIssuesInnerDto toDto(CheckoutPreview.Issue issue) {
		return new CheckoutPricingResultLinesInnerIssuesInnerDto(
				CheckoutPricingResultLinesInnerIssuesInnerDto.CodeEnum.fromValue(issue.code()),
				CheckoutPricingResultLinesInnerIssuesInnerDto.SeverityEnum.fromValue(issue.severity().name()))
			.cartItemId(issue.cartItemId());
	}

	private static CheckoutPricingResultLinesInnerDto toDto(CheckoutPreview.Line line) {
		return new CheckoutPricingResultLinesInnerDto(line.cartItemId(), line.quantity(), line.unitPrice(),
				line.previousUnitPrice(),
				CheckoutPricingResultLinesInnerDto.PriceChangeEnum.fromValue(line.priceChange().name()),
				line.grossLineTotal(), line.productDiscountAmount(), line.orderDiscountAllocated(), line.netLineTotal(),
				line.issues().stream().map(BackofficeCheckoutDtos::toDto).toList());
	}

	private static CheckoutPricingResultPaymentDto toDto(CheckoutPreview.PaymentOption option) {
		return new CheckoutPricingResultPaymentDto(CheckoutPricingResultPaymentDto.MethodEnum.fromValue(option.method()),
				CheckoutPricingResultPaymentDto.PrepaymentRequirementEnum.fromValue(option.prepaymentRequirement()),
				option.requiredPrepaymentAmount())
			.paymentDueInMinutes(option.paymentDueInMinutes());
	}

	private static String time(LocalTime time) {
		return (time != null) ? time.toString() : null;
	}

}
