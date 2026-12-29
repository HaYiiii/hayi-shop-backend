package vn.hayi.shop.notification.api;

import vn.hayi.shop.shared.error.ErrorCode;
import vn.hayi.shop.shared.error.ErrorKind;

/** Error codes of the Notification context (API 15 §5). */
public enum NotificationErrorCode implements ErrorCode {

	/** Unknown, or another user's: both answer the same (§14.7). */
	NOTIFICATION_NOT_FOUND(ErrorKind.NOT_FOUND);

	private final ErrorKind kind;

	NotificationErrorCode(ErrorKind kind) {
		this.kind = kind;
	}

	@Override
	public ErrorKind kind() {
		return this.kind;
	}

}
