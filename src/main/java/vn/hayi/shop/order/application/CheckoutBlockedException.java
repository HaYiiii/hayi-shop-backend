package vn.hayi.shop.order.application;

import java.util.List;
import java.util.Map;

import vn.hayi.shop.cart.api.CheckoutPreview;
import vn.hayi.shop.order.domain.OrderErrorCode;
import vn.hayi.shop.shared.error.DomainException;

/** {@code 422 CHECKOUT_BLOCKED} with the checkout's {@code issues[]} (API 03 §3). */
public class CheckoutBlockedException extends DomainException {

	private final List<CheckoutPreview.Issue> issues;

	public CheckoutBlockedException(List<CheckoutPreview.Issue> issues) {
		super(OrderErrorCode.CHECKOUT_BLOCKED, "Checkout blocked: " + issues);
		this.issues = List.copyOf(issues);
	}

	public List<CheckoutPreview.Issue> issues() {
		return this.issues;
	}

	@Override
	public Map<String, Object> problemProperties() {
		return Map.of("issues", this.issues);
	}

}
