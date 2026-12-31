package vn.hayi.shop.notification.api;

import vn.hayi.shop.shared.error.ErrorCode;
import vn.hayi.shop.shared.error.ErrorKind;

/** Error codes of the Notification context (API 15 §5). */
public enum NotificationErrorCode implements ErrorCode {

	/** Unknown, or another user's: both answer the same (§14.7). */
	NOTIFICATION_NOT_FOUND(ErrorKind.NOT_FOUND),

	/** A mandatory category cannot be turned off (§14.5, API 15 §2). */
	NOTIFICATION_PREFERENCE_MANDATORY(ErrorKind.BUSINESS_RULE);

	private final ErrorKind kind;

	NotificationErrorCode(ErrorKind kind) {
		this.kind = kind;
	}

	@Override
	public ErrorKind kind() {
		return this.kind;
	}

}
