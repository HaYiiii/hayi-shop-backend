package vn.hayi.shop.promotion.domain;

import vn.hayi.shop.shared.error.ErrorCode;
import vn.hayi.shop.shared.error.ErrorKind;

/** Error codes of the Promotion context (API 11 §3). */
public enum PromotionErrorCode implements ErrorCode {

	PROMOTION_NOT_FOUND(ErrorKind.NOT_FOUND),
	PROMOTION_CODE_TAKEN(ErrorKind.CONFLICT),
	/** With {@code errors[]}: the coupon codes sent that another code already uses, case ignored. */
	COUPON_CODE_TAKEN(ErrorKind.CONFLICT),
	/** With {@code errors[]}: a config the engine cannot run, or not supported yet (API 11 §2). */
	PROMOTION_INVALID_CONFIG(ErrorKind.BUSINESS_RULE),
	/** The lifecycle does not allow the action, or an edit, in the current status (API 11 §1). */
	PROMOTION_INVALID_TRANSITION(ErrorKind.CONFLICT),
	/** Used already: only name, description and a later {@code endsAt} may change (API 11 §1). */
	PROMOTION_LOCKED_BY_USAGE(ErrorKind.CONFLICT),

	/** A limit or a coupon's redemptions ran out between the preview and the Order (API 03 §3). */
	PROMOTION_USAGE_EXHAUSTED(ErrorKind.BUSINESS_RULE),
	/** The Order did not use the Promotion: nothing to restore (API 11 §1.2). */
	PROMOTION_USAGE_NOT_FOUND(ErrorKind.NOT_FOUND),
	/** A manual restore without a reason (API 11 §1.2). */
	PROMOTION_REASON_REQUIRED(ErrorKind.BUSINESS_RULE);

	private final ErrorKind kind;

	PromotionErrorCode(ErrorKind kind) {
		this.kind = kind;
	}

	@Override
	public ErrorKind kind() {
		return this.kind;
	}

}
