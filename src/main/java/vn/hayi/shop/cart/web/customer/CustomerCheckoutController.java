package vn.hayi.shop.cart.web.customer;

import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.cart.application.CheckoutPreviewService;
import vn.hayi.shop.identity.api.CustomerContacts;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.web.spec.customer.api.CheckoutApi;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutPreviewRequestDto;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutPreviewRequestFulfillmentDto;
import vn.hayi.shop.platform.web.spec.customer.model.CheckoutPricingResultDto;

/**
 * Checkout preview of the signed-in Customer's Cart (API 03 §2, Decision AZ). Whose Cart it is comes from the session
 * alone (API 03 §4).
 */
@RestController
class CustomerCheckoutController implements CheckoutApi {

	private final CheckoutPreviewService checkout;

	private final CustomerContacts contacts;

	CustomerCheckoutController(CheckoutPreviewService checkout, CustomerContacts contacts) {
		this.checkout = checkout;
		this.contacts = contacts;
	}

	@Override
	public ResponseEntity<CheckoutPricingResultDto> previewCheckout(UUID branchId, CheckoutPreviewRequestDto body,
			String xCsrfToken) {
		CheckoutPreviewRequestFulfillmentDto fulfillment = body.getFulfillment();
		CheckoutPreview.Request request = CheckoutDtos.request(
				fulfillment.getTiming() == CheckoutPreviewRequestFulfillmentDto.TimingEnum.SCHEDULED,
				fulfillment.getRequestedDate(), fulfillment.getSlotStart(), body.getRecipient(), body.getCouponCode(),
				Boolean.TRUE.equals(body.getCouponAppliedBefore()), (body.getPaymentMethod() != null) ? body.getPaymentMethod().getValue() : null, this.contacts);
		CheckoutPreview preview = this.checkout.preview(AuthenticatedSession.require().userId(), branchId, request);
		return ResponseEntity.ok(CheckoutDtos.toDto(preview));
	}

}
