package vn.hayi.shop.platform.idempotency;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.ThrottledException;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Runs a command at most once per {@code (scope, actor, key)} (API README §7, ERD 00-platform, Decision AY).
 * <ol>
 * <li>The key is claimed ({@code IN_PROGRESS}) in its own short transaction, so a concurrent request with the same key
 * sees it at once.</li>
 * <li>The command runs in a new transaction; when it answers {@code 2xx}, the record becomes {@code COMPLETED} with
 * the response in the <b>same</b> transaction (AY1).</li>
 * <li>An exception or a non-{@code 2xx} answer releases the claim: the same key runs again as new (AY1).</li>
 * </ol>
 * A completed record replays its status, {@code Location}/{@code ETag} and body with {@code Idempotent-Replayed: true}
 * for 24 h; a claim older than 5 minutes was left by a dead request and can be taken over (AY3).
 */
@Component
public class Idempotency {

	public static final String REPLAYED_HEADER = "Idempotent-Replayed";

	static final Duration TTL = Duration.ofHours(24);

	static final Duration STALE_CLAIM = Duration.ofMinutes(5);

	private static final List<String> KEPT_HEADERS = List.of(HttpHeaders.LOCATION, HttpHeaders.ETAG);

	private final JdbcClient jdbc;

	private final JsonMapper mapper;

	private final Clock clock;

	private final TransactionTemplate own;

	Idempotency(JdbcClient jdbc, JsonMapper mapper, Clock clock, PlatformTransactionManager transactions) {
		this.jdbc = jdbc;
		this.mapper = mapper;
		this.clock = clock;
		this.own = new TransactionTemplate(transactions);
		this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
	}

	/**
	 * Runs {@code command} once for {@code request}, or replays its first {@code 2xx} answer.
	 * @param bodyType the body type, to read a replayed body back
	 * @param snapshotBody what to keep of the body: a secret shown once is set to {@code null} here (AY2)
	 * @throws DomainException {@code IDEMPOTENCY_KEY_REUSED} for another request with this key;
	 * {@code IDEMPOTENCY_IN_PROGRESS} ({@link ThrottledException}, 1 s) while the first one runs
	 */
	public <T> ResponseEntity<T> execute(IdempotentRequest request, Class<T> bodyType, UnaryOperator<T> snapshotBody,
			Supplier<ResponseEntity<T>> command) {
		Claim claim = this.own.execute(status -> claim(request));
		if (claim.snapshot() != null) {
			return replay(claim.snapshot(), bodyType);
		}
		ResponseEntity<T> response;
		try {
			response = this.own.execute(status -> {
				ResponseEntity<T> answer = command.get();
				if (answer.getStatusCode().is2xxSuccessful()) {
					complete(claim.id(), answer, snapshotBody);
				}
				return answer;
			});
		}
		catch (RuntimeException | Error ex) {
			release(claim.id());
			throw ex;
		}
		if (!response.getStatusCode().is2xxSuccessful()) {
			release(claim.id());
		}
		return response;
	}

	/** Either a new claim ({@code id}) or the response to replay ({@code snapshot}). */
	private record Claim(UUID id, String snapshot) {
	}

	private record Row(UUID id, String fingerprint, String status, String snapshot, Instant createdAt,
			Instant expiresAt) {
	}

	private record Snapshot(int status, Map<String, String> headers, JsonNode body) {
	}

	private Claim claim(IdempotentRequest request) {
		Instant now = this.clock.instant();
		UUID id = UuidV7.generate();
		if (insert(id, request, now)) {
			return new Claim(id, null);
		}
		Row row = find(request).orElse(null);
		if (row == null) {
			// Released between our insert and our read: claim it now.
			return insert(id, request, now) ? new Claim(id, null) : inProgress();
		}
		if (!row.expiresAt().isAfter(now)) {
			return takeOver(row, id, request, now);
		}
		if (!row.fingerprint().equals(request.fingerprint())) {
			throw new DomainException(CommonErrorCode.IDEMPOTENCY_KEY_REUSED,
					"Key " + request.key() + " was used for another request in " + request.scope());
		}
		if ("COMPLETED".equals(row.status())) {
			return new Claim(null, row.snapshot());
		}
		if (row.createdAt().isAfter(now.minus(STALE_CLAIM))) {
			return inProgress();
		}
		return takeOver(row, id, request, now);
	}

	private Claim takeOver(Row row, UUID id, IdempotentRequest request, Instant now) {
		this.jdbc.sql("DELETE FROM plt_idempotency_record WHERE id = ?").param(UuidBinary.toBytes(row.id())).update();
		return insert(id, request, now) ? new Claim(id, null) : inProgress();
	}

	private static Claim inProgress() {
		throw new ThrottledException(CommonErrorCode.IDEMPOTENCY_IN_PROGRESS, "The first request is still running",
				Duration.ofSeconds(1));
	}

	/** {@code false} when the key is taken. */
	private boolean insert(UUID id, IdempotentRequest request, Instant now) {
		try {
			this.jdbc.sql("""
					INSERT INTO plt_idempotency_record (id, scope, actor_ref, idem_key, request_fingerprint, status,
					  created_at, expires_at)
					VALUES (?, ?, ?, ?, ?, 'IN_PROGRESS', ?, ?)
					""")
				.params(UuidBinary.toBytes(id), request.scope(), UuidBinary.toBytes(request.actor()),
						request.key().toString(), request.fingerprint(), utc(now), utc(now.plus(TTL)))
				.update();
			return true;
		}
		catch (DuplicateKeyException ex) {
			return false;
		}
	}

	private Optional<Row> find(IdempotentRequest request) {
		return this.jdbc.sql("""
				SELECT id, request_fingerprint, status, CAST(response_snapshot AS CHAR) AS snapshot, created_at,
				  expires_at
				FROM plt_idempotency_record
				WHERE scope = ? AND actor_ref = ? AND idem_key = ?
				FOR UPDATE
				""")
			.params(request.scope(), UuidBinary.toBytes(request.actor()), request.key().toString())
			.query((rs, rowNum) -> new Row(UuidBinary.fromBytes(rs.getBytes("id")), rs.getString("request_fingerprint"),
					rs.getString("status"), rs.getString("snapshot"),
					rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC),
					rs.getObject("expires_at", LocalDateTime.class).toInstant(ZoneOffset.UTC)))
			.optional();
	}

	private <T> void complete(UUID id, ResponseEntity<T> response, UnaryOperator<T> snapshotBody) {
		Map<String, String> headers = new LinkedHashMap<>();
		for (String name : KEPT_HEADERS) {
			String value = response.getHeaders().getFirst(name);
			if (value != null) {
				headers.put(name, value);
			}
		}
		T body = response.getBody();
		Snapshot snapshot = new Snapshot(response.getStatusCode().value(), headers,
				(body != null) ? this.mapper.valueToTree(snapshotBody.apply(body)) : null);
		int updated = this.jdbc.sql("""
				UPDATE plt_idempotency_record
				SET status = 'COMPLETED', response_snapshot = ?, completed_at = ?
				WHERE id = ? AND status = 'IN_PROGRESS'
				""")
			.params(this.mapper.writeValueAsString(snapshot), utc(this.clock.instant()), UuidBinary.toBytes(id))
			.update();
		if (updated != 1) {
			// Our claim was taken over as stale: let the other request own the key, undo ours.
			inProgress();
		}
	}

	private void release(UUID id) {
		this.own.executeWithoutResult(status -> this.jdbc
			.sql("DELETE FROM plt_idempotency_record WHERE id = ? AND status = 'IN_PROGRESS'")
			.param(UuidBinary.toBytes(id))
			.update());
	}

	private <T> ResponseEntity<T> replay(String json, Class<T> bodyType) {
		Snapshot snapshot = this.mapper.readValue(json, Snapshot.class);
		ResponseEntity.BodyBuilder builder = ResponseEntity.status(snapshot.status());
		snapshot.headers().forEach((name, value) -> builder.header(name, value));
		builder.header(REPLAYED_HEADER, "true");
		JsonNode body = snapshot.body();
		return builder.body((body == null || body.isNull()) ? null : this.mapper.treeToValue(body, bodyType));
	}

	private static LocalDateTime utc(Instant instant) {
		return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

}
