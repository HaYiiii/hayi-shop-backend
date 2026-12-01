package vn.hayi.shop.order.application;

import java.util.Map;

import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.order.domain.OrderErrorCode;
import vn.hayi.shop.shared.error.DomainException;

/**
 * {@code 422 PRICING_ACK_REQUIRED}: a price went up and the Customer has not agreed to this checkout's fingerprint
 * (API 03 §3). Carries the new pricing; the web layer renders it ({@link #renderedAs}) as the Problem's
 * {@code pricing}.
 */
public class PricingAckRequiredException extends DomainException {

	private final CheckoutPreview pricing;

	private Object rendered;

	public PricingAckRequiredException(CheckoutPreview pricing) {
		super(OrderErrorCode.PRICING_ACK_REQUIRED, "Fingerprint " + pricing.fingerprint() + " not acknowledged");
		this.pricing = pricing;
	}

	public CheckoutPreview pricing() {
		return this.pricing;
	}

	/** @param body the {@code CheckoutPricingResult} of the contract, sent as {@code pricing} */
	public PricingAckRequiredException renderedAs(Object body) {
		this.rendered = body;
		return this;
	}

	@Override
	public Map<String, Object> problemProperties() {
		return (this.rendered != null) ? Map.of("pricing", this.rendered) : Map.of();
	}

}
