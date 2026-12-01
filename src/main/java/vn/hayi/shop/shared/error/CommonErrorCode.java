package vn.hayi.shop.shared.error;

/**
 * Error codes shared by every surface (API README §6).
 */
public enum CommonErrorCode implements ErrorCode {

	VALIDATION_FAILED(ErrorKind.VALIDATION),
	AUTH_REQUIRED(ErrorKind.UNAUTHENTICATED),
	AUTH_TOKEN_EXPIRED(ErrorKind.UNAUTHENTICATED),
	AUTH_SESSION_REVOKED(ErrorKind.UNAUTHENTICATED),
	PERMISSION_DENIED(ErrorKind.FORBIDDEN),
	BRANCH_SCOPE_DENIED(ErrorKind.FORBIDDEN),
	CSRF_INVALID(ErrorKind.FORBIDDEN),
	STEP_UP_REQUIRED(ErrorKind.FORBIDDEN),
	VERSION_CONFLICT(ErrorKind.PRECONDITION_FAILED),
	CONCURRENT_MODIFICATION(ErrorKind.CONFLICT),
	PRECONDITION_REQUIRED(ErrorKind.PRECONDITION_REQUIRED),
	/** API README §7: a command that needs {@code Idempotency-Key} was sent without one. */
	IDEMPOTENCY_KEY_REQUIRED(ErrorKind.PRECONDITION_REQUIRED),
	/** API README §7: the key was used before for a different request. */
	IDEMPOTENCY_KEY_REUSED(ErrorKind.CONFLICT),
	/** API README §7: the first request with this key is still running; sent with {@code Retry-After}. */
	IDEMPOTENCY_IN_PROGRESS(ErrorKind.CONFLICT),
	RATE_LIMITED(ErrorKind.TOO_MANY_REQUESTS),
	INTERNAL_ERROR(ErrorKind.INTERNAL);

	private final ErrorKind kind;

	CommonErrorCode(ErrorKind kind) {
		this.kind = kind;
	}

	@Override
	public ErrorKind kind() {
		return this.kind;
	}

}
