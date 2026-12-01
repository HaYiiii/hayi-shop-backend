package vn.hayi.shop.platform.idempotency;

import java.util.Objects;
import java.util.UUID;

/**
 * One command sent with an {@code Idempotency-Key} (API README §7, Decision AY3).
 * @param scope the endpoint, e.g. {@code BRANCH_CLOSE}; at most 64 characters
 * @param actor the caller's user id
 * @param key the client's key
 * @param fingerprint SHA-256 hex of method, path and canonical body ({@link RequestFingerprint})
 */
public record IdempotentRequest(String scope, UUID actor, UUID key, String fingerprint) {

	public IdempotentRequest {
		Objects.requireNonNull(scope, "scope");
		Objects.requireNonNull(actor, "actor");
		Objects.requireNonNull(key, "key");
		Objects.requireNonNull(fingerprint, "fingerprint");
	}

}
