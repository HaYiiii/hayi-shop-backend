package vn.hayi.shop.order.domain;

import vn.hayi.shop.shared.error.ErrorCode;
import vn.hayi.shop.shared.error.ErrorKind;

/** Error codes of Create Order (API 03 §3, API 04 §4). */
public enum OrderErrorCode implements ErrorCode {

	/** No such Order, or not the caller's (API README §3.2): both answer the same. */
	ORDER_NOT_FOUND(ErrorKind.NOT_FOUND),

	/** A {@code BLOCKING} checkout issue; the Problem carries {@code issues[]}. */
	CHECKOUT_BLOCKED(ErrorKind.BUSINESS_RULE),
	/** A price increase not acknowledged with the current fingerprint; the Problem carries the new {@code pricing}. */
	PRICING_ACK_REQUIRED(ErrorKind.BUSINESS_RULE),
	/** A price or slot could not be determined: no Order is created (Canonical §1.8). */
	PRICING_UNAVAILABLE(ErrorKind.SERVICE_UNAVAILABLE);

	private final ErrorKind kind;

	OrderErrorCode(ErrorKind kind) {
		this.kind = kind;
	}

	@Override
	public ErrorKind kind() {
		return this.kind;
	}

}
