package vn.hayi.shop.payment.domain;

import vn.hayi.shop.shared.error.ErrorCode;
import vn.hayi.shop.shared.error.ErrorKind;

/** Error codes of Payment (API 05 §5). */
public enum PaymentErrorCode implements ErrorCode {

	/** A payment method config breaks a value rule of API 05 §3.5; sent with {@code errors[]}. */
	PAYMENT_CONFIG_INVALID(ErrorKind.BUSINESS_RULE),
	/** The Branch does not offer the chosen method (API 05 §5, Decision BC10). */
	PAYMENT_METHOD_NOT_AVAILABLE(ErrorKind.BUSINESS_RULE),
	/** The Payment's state does not allow the transaction command (cancelled, in review: Decision BD2). */
	PAYMENT_TRANSACTION_INVALID_STATE(ErrorKind.CONFLICT),
	/** Nothing is left to pay. */
	PAYMENT_ALREADY_SETTLED(ErrorKind.CONFLICT),
	PAYMENT_TRANSACTION_NOT_FOUND(ErrorKind.NOT_FOUND),
	/** The bank reference was already used for this method (Payment §9.7 dedup, Decision BD1). */
	PAYMENT_REFERENCE_DUPLICATE(ErrorKind.CONFLICT),
	/** No Payment with that id at the Branch (another Branch's is unknown too). */
	PAYMENT_NOT_FOUND(ErrorKind.NOT_FOUND),
	/** The transaction has no evidence, or it is no longer usable (BE #161). */
	PAYMENT_EVIDENCE_NOT_FOUND(ErrorKind.NOT_FOUND),
	/** No such hold on that Payment (Decision BJ6). */
	PAYMENT_HOLD_NOT_FOUND(ErrorKind.NOT_FOUND),
	/** A Refund asks more than the verified net paid less the open Refunds (API 05 §3.4). */
	REFUND_AMOUNT_EXCEEDS_REFUNDABLE(ErrorKind.BUSINESS_RULE),
	/** No such Refund on that Payment (API 05 §5). */
	REFUND_NOT_FOUND(ErrorKind.NOT_FOUND),
	/** The Refund's status does not allow the command (Payment §9.9). */
	REFUND_INVALID_TRANSITION(ErrorKind.CONFLICT);

	private final ErrorKind kind;

	PaymentErrorCode(ErrorKind kind) {
		this.kind = kind;
	}

	@Override
	public ErrorKind kind() {
		return this.kind;
	}

}
