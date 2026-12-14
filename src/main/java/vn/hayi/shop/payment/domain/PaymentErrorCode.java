package vn.hayi.shop.payment.domain;

import vn.hayi.shop.shared.error.ErrorCode;
import vn.hayi.shop.shared.error.ErrorKind;

/** Error codes of Payment (API 05 §5). */
public enum PaymentErrorCode implements ErrorCode {

	/** A payment method config breaks a value rule of API 05 §3.5; sent with {@code errors[]}. */
	PAYMENT_CONFIG_INVALID(ErrorKind.BUSINESS_RULE),
	/** The Branch does not offer the chosen method (API 05 §5, Decision BC10). */
	PAYMENT_METHOD_NOT_AVAILABLE(ErrorKind.BUSINESS_RULE);

	private final ErrorKind kind;

	PaymentErrorCode(ErrorKind kind) {
		this.kind = kind;
	}

	@Override
	public ErrorKind kind() {
		return this.kind;
	}

}
