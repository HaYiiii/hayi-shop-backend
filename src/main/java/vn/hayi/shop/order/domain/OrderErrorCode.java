package vn.hayi.shop.order.domain;

import vn.hayi.shop.shared.error.ErrorCode;
import vn.hayi.shop.shared.error.ErrorKind;

/** Error codes of Create Order (API 03 §3, API 04 §4). */
public enum OrderErrorCode implements ErrorCode {

	/** No such Order, or not the caller's (API README §3.2): both answer the same. */
	ORDER_NOT_FOUND(ErrorKind.NOT_FOUND),
	/** Order §7.6: too late, or not in a state the Customer may cancel (API 04 §2). */
	ORDER_SELF_CANCEL_NOT_ALLOWED(ErrorKind.CONFLICT),
	/** The Order's Payment holds verified money: no cancel until S8 Refunds (Decision BI13, G6). */
	ORDER_CANCEL_REFUND_REQUIRED(ErrorKind.CONFLICT),
	/** A Staff command not allowed from the current status; the Problem carries {@code currentStatus} (API 04 §3.2). */
	ORDER_INVALID_TRANSITION(ErrorKind.CONFLICT),
	/** {@code mark-ready} while the checklist is not done and no override (Staff Ops §16.5). */
	CHECKLIST_INCOMPLETE(ErrorKind.BUSINESS_RULE),
	/** A Staff cancel without {@code reasonCode}, or a privileged one without its text (API 04 §3.2). */
	CANCEL_REASON_REQUIRED(ErrorKind.BUSINESS_RULE),
	/** Confirming or preparing before the required prepayment (Order §7.11–§7.12). */
	PREPAYMENT_NOT_SATISFIED(ErrorKind.BUSINESS_RULE),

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
