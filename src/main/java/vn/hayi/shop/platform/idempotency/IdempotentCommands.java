package vn.hayi.shop.platform.idempotency;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;

import tools.jackson.databind.json.JsonMapper;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.web.InvalidFieldsException;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;

/**
 * What a controller calls to make a command idempotent with the request's {@code Idempotency-Key} (API README §7):
 * the actor is the signed-in user, the fingerprint covers the method, the path and the parsed body (Decision AY3) —
 * not {@code If-Match} or other headers.
 */
@Component
public class IdempotentCommands {

	public static final String HEADER = "Idempotency-Key";

	private static final Pattern UUID_TEXT = Pattern
		.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

	private final Idempotency idempotency;

	private final HttpServletRequest request;

	private final JsonMapper mapper;

	IdempotentCommands(Idempotency idempotency, HttpServletRequest request, JsonMapper mapper) {
		this.idempotency = idempotency;
		this.request = request;
		this.mapper = mapper;
	}

	/** {@code Idempotency-Key} optional: without one, {@code command} simply runs. */
	public <T> ResponseEntity<T> optional(String scope, String key, Object body, Class<T> bodyType,
			Supplier<ResponseEntity<T>> command) {
		return optional(scope, key, body, bodyType, UnaryOperator.identity(), command);
	}

	/** As {@link #optional(String, String, Object, Class, Supplier)}, keeping only {@code snapshotBody} of a body. */
	public <T> ResponseEntity<T> optional(String scope, String key, Object body, Class<T> bodyType,
			UnaryOperator<T> snapshotBody, Supplier<ResponseEntity<T>> command) {
		UUID parsed = parse(key);
		if (parsed == null) {
			return command.get();
		}
		return this.idempotency.execute(request(scope, parsed, body), bodyType, snapshotBody, command);
	}

	/**
	 * As {@link #optional(String, String, Object, Class, Supplier)}; with a key the command runs in a transaction
	 * with {@code isolation}, without one it runs as is (its own transaction decides).
	 */
	public <T> ResponseEntity<T> optional(String scope, String key, Object body, Class<T> bodyType,
			Isolation isolation, Supplier<ResponseEntity<T>> command) {
		UUID parsed = parse(key);
		if (parsed == null) {
			return command.get();
		}
		return this.idempotency.execute(request(scope, parsed, body), isolation, bodyType, UnaryOperator.identity(),
				command);
	}

	/**
	 * As {@link #optional(String, String, Object, Class, Supplier)} for a command that opens its own transactions, for
	 * example to retry after a deadlock: nothing is held around it ({@link Idempotency#executeOutsideTransaction}).
	 */
	public <T> ResponseEntity<T> optionalOutsideTransaction(String scope, String key, Object body, Class<T> bodyType,
			Supplier<ResponseEntity<T>> command) {
		UUID parsed = parse(key);
		if (parsed == null) {
			return command.get();
		}
		return this.idempotency.executeOutsideTransaction(request(scope, parsed, body), bodyType, command);
	}

	/** @throws DomainException {@code 428 IDEMPOTENCY_KEY_REQUIRED} without a key */
	public <T> ResponseEntity<T> required(String scope, String key, Object body, Class<T> bodyType,
			Supplier<ResponseEntity<T>> command) {
		return required(scope, key, body, bodyType, Isolation.DEFAULT, command);
	}

	/**
	 * As {@link #required(String, String, Object, Class, Supplier)}, the command running in a transaction with
	 * {@code isolation} (see {@link Idempotency#execute(IdempotentRequest, Isolation, Class, UnaryOperator, Supplier)}).
	 */
	public <T> ResponseEntity<T> required(String scope, String key, Object body, Class<T> bodyType,
			Isolation isolation, Supplier<ResponseEntity<T>> command) {
		UUID parsed = parse(key);
		if (parsed == null) {
			throw new DomainException(CommonErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Idempotency-Key missing in " + scope);
		}
		return this.idempotency.execute(request(scope, parsed, body), isolation, bodyType, UnaryOperator.identity(),
				command);
	}

	/**
	 * As {@link #required(String, String, Object, Class, Supplier)} for a command that opens its own transactions
	 * (bulk commands): nothing is held around it ({@link Idempotency#executeOutsideTransaction}).
	 */
	public <T> ResponseEntity<T> requiredOutsideTransaction(String scope, String key, Object body, Class<T> bodyType,
			Supplier<ResponseEntity<T>> command) {
		UUID parsed = parse(key);
		if (parsed == null) {
			throw new DomainException(CommonErrorCode.IDEMPOTENCY_KEY_REQUIRED, "Idempotency-Key missing in " + scope);
		}
		return this.idempotency.executeOutsideTransaction(request(scope, parsed, body), bodyType, command);
	}

	private IdempotentRequest request(String scope, UUID key, Object body) {
		String fingerprint = RequestFingerprint.of(this.request.getMethod().toUpperCase(Locale.ROOT),
				this.request.getRequestURI(), body, this.mapper);
		return new IdempotentRequest(scope, AuthenticatedSession.require().userId(), key, fingerprint);
	}

	/** {@code null} when absent; a key that is not a UUID → {@code 400 VALIDATION_FAILED} (Decision AY3). */
	private static UUID parse(String key) {
		if (key == null || key.isBlank()) {
			return null;
		}
		String text = key.strip();
		if (!UUID_TEXT.matcher(text).matches()) {
			throw new InvalidFieldsException(List.of(new InvalidFieldsException.Violation(HEADER, "NOT_A_UUID")));
		}
		return UUID.fromString(text.toLowerCase(Locale.ROOT));
	}

}
