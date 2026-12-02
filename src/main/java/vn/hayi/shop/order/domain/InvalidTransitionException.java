package vn.hayi.shop.order.domain;

import java.util.Map;

import vn.hayi.shop.shared.error.DomainException;

/** {@code 409 ORDER_INVALID_TRANSITION} with the Order's {@code currentStatus} (API 04 §3.2). */
public class InvalidTransitionException extends DomainException {

	private final OrderStatus current;

	InvalidTransitionException(String command, OrderStatus current) {
		super(OrderErrorCode.ORDER_INVALID_TRANSITION, command + " is not allowed from " + current);
		this.current = current;
	}

	@Override
	public Map<String, Object> problemProperties() {
		return Map.of("currentStatus", this.current.name());
	}

}
