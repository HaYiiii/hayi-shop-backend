package vn.hayi.shop.platform.outbox;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import vn.hayi.shop.platform.persistence.UuidBinary;

/**
 * Delivers committed outbox events to their handlers (Outbox & Jobs §20, Decision E, G9; S6 decision: a single-instance
 * poller, ShedLock in S7). One {@code evt_outbox_delivery} row per (event, handler) carries its own retries: a failure
 * waits {@code 2^attempt} seconds (at most 5 minutes) and after {@value #MAX_ATTEMPTS} attempts goes to
 * {@code DEAD_LETTER}. An event is {@code DISPATCHED} once every handler processed it. At least once: a handler may see
 * an event again after a crash, and deduplicates by the event id.
 */
@Component
public class OutboxRelay {

	static final int MAX_ATTEMPTS = 10;

	private static final int BATCH = 100;

	private static final Duration LEASE = Duration.ofSeconds(60);

	private static final Duration MAX_BACKOFF = Duration.ofMinutes(5);

	private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

	private final JdbcClient jdbc;

	private final List<OutboxHandler> handlers;

	private final Clock clock;

	private final String instance = "relay-" + UUID.randomUUID();

	public OutboxRelay(JdbcClient jdbc, List<OutboxHandler> handlers, Clock clock) {
		this.jdbc = jdbc;
		this.handlers = List.copyOf(handlers);
		this.clock = clock;
	}

	/**
	 * One pass: plans deliveries for new events, runs every due delivery, then settles the events.
	 * @return how many deliveries were attempted
	 */
	public int drain() {
		plan();
		return run(dueDeliveries());
	}

	/**
	 * Plans and runs the due deliveries of one event now, whatever else is waiting: for tests, and later for an
	 * operator's replay (S13).
	 * @return how many deliveries were attempted
	 */
	public int deliver(UUID eventId) {
		byte[] id = UuidBinary.toBytes(eventId);
		this.jdbc.sql("SELECT id, event_type FROM evt_outbox_event WHERE id = ? AND status = 'PENDING'")
			.param(id)
			.query()
			.listOfRows()
			.forEach(event -> planOne(id, (String) event.get("event_type")));
		LocalDateTime now = utc(this.clock.instant());
		return run(this.jdbc.sql("""
				SELECT event_id, handler_name, attempt_count FROM evt_outbox_delivery
				WHERE event_id = ? AND ((status IN ('PENDING', 'FAILED') AND next_attempt_at <= ?)
				   OR (status = 'PROCESSING' AND claimed_until < ?))
				""").params(id, now, now).query().listOfRows());
	}

	private int run(List<Map<String, Object>> deliveries) {
		Set<byte[]> touched = new LinkedHashSet<>();
		int attempted = 0;
		for (Map<String, Object> delivery : deliveries) {
			byte[] eventId = (byte[]) delivery.get("event_id");
			String handlerName = (String) delivery.get("handler_name");
			int attempts = ((Number) delivery.get("attempt_count")).intValue();
			if (!claim(eventId, handlerName)) {
				continue;
			}
			attempted++;
			touched.add(eventId);
			Optional<OutboxHandler> handler = this.handlers.stream()
				.filter(candidate -> candidate.name().equals(handlerName))
				.findFirst();
			try {
				handler.orElseThrow(() -> new IllegalStateException("No handler " + handlerName))
					.handle(message(eventId));
				processed(eventId, handlerName);
			}
			catch (RuntimeException ex) {
				failed(eventId, handlerName, attempts + 1, ex);
			}
		}
		touched.forEach(this::settle);
		return attempted;
	}

	/** New events get one delivery per matching handler; an event no handler wants is dispatched at once. */
	private void plan() {
		List<Map<String, Object>> events = this.jdbc.sql("""
				SELECT e.id, e.event_type FROM evt_outbox_event e
				WHERE e.status = 'PENDING'
				  AND NOT EXISTS (SELECT 1 FROM evt_outbox_delivery d WHERE d.event_id = e.id)
				ORDER BY e.occurred_at, e.id
				LIMIT ?
				""").param(BATCH).query().listOfRows();
		for (Map<String, Object> event : events) {
			planOne((byte[]) event.get("id"), (String) event.get("event_type"));
		}
	}

	private void planOne(byte[] id, String type) {
		LocalDateTime now = utc(this.clock.instant());
		List<OutboxHandler> wanted = this.handlers.stream().filter(handler -> handler.handles(type)).toList();
		if (wanted.isEmpty()) {
			this.jdbc.sql("UPDATE evt_outbox_event SET status = 'DISPATCHED', dispatched_at = ? WHERE id = ?")
				.params(now, id)
				.update();
			return;
		}
		for (OutboxHandler handler : wanted) {
			this.jdbc.sql("""
					INSERT IGNORE INTO evt_outbox_delivery (event_id, handler_name, status, attempt_count,
					  next_attempt_at, updated_at)
					VALUES (?, ?, 'PENDING', 0, ?, ?)
					""").params(id, handler.name(), now, now).update();
		}
	}

	private List<Map<String, Object>> dueDeliveries() {
		LocalDateTime now = utc(this.clock.instant());
		return this.jdbc.sql("""
				SELECT event_id, handler_name, attempt_count FROM evt_outbox_delivery
				WHERE (status IN ('PENDING', 'FAILED') AND next_attempt_at <= ?)
				   OR (status = 'PROCESSING' AND claimed_until < ?)
				ORDER BY next_attempt_at, event_id
				LIMIT ?
				""").params(now, now, BATCH).query().listOfRows();
	}

	/** A conditional update: only one relay works on a delivery at a time; a lease that ran out can be taken over. */
	private boolean claim(byte[] eventId, String handlerName) {
		Instant now = this.clock.instant();
		return this.jdbc.sql("""
				UPDATE evt_outbox_delivery
				SET status = 'PROCESSING', claimed_by = ?, claimed_until = ?, updated_at = ?
				WHERE event_id = ? AND handler_name = ?
				  AND (status IN ('PENDING', 'FAILED') OR (status = 'PROCESSING' AND claimed_until < ?))
				""")
			.params(this.instance, utc(now.plus(LEASE)), utc(now), eventId, handlerName, utc(now))
			.update() == 1;
	}

	private OutboxMessage message(byte[] eventId) {
		Map<String, Object> row = this.jdbc.sql("""
				SELECT event_type, source_module, aggregate_id, CAST(payload AS CHAR) AS payload, occurred_at
				FROM evt_outbox_event WHERE id = ?
				""").param(eventId).query().singleRow();
		byte[] aggregate = (byte[]) row.get("aggregate_id");
		return new OutboxMessage(UuidBinary.fromBytes(eventId), (String) row.get("event_type"),
				(String) row.get("source_module"), (aggregate != null) ? UuidBinary.fromBytes(aggregate) : null,
				(String) row.get("payload"), ((LocalDateTime) row.get("occurred_at")).toInstant(ZoneOffset.UTC));
	}

	private void processed(byte[] eventId, String handlerName) {
		LocalDateTime now = utc(this.clock.instant());
		this.jdbc.sql("""
				UPDATE evt_outbox_delivery
				SET status = 'PROCESSED', processed_at = ?, claimed_by = NULL, claimed_until = NULL, last_error = NULL,
				    updated_at = ?
				WHERE event_id = ? AND handler_name = ?
				""").params(now, now, eventId, handlerName).update();
	}

	private void failed(byte[] eventId, String handlerName, int attempts, RuntimeException ex) {
		Instant now = this.clock.instant();
		boolean dead = attempts >= MAX_ATTEMPTS;
		Duration wait = Duration.ofSeconds(1L << Math.min(attempts, 20));
		if (wait.compareTo(MAX_BACKOFF) > 0) {
			wait = MAX_BACKOFF;
		}
		String error = String.valueOf(ex.getMessage());
		log.warn("Outbox delivery {} of {} failed (attempt {}): {}", handlerName, UuidBinary.fromBytes(eventId),
				attempts, error);
		this.jdbc.sql("""
				UPDATE evt_outbox_delivery
				SET status = ?, attempt_count = ?, next_attempt_at = ?, last_error = ?, claimed_by = NULL,
				    claimed_until = NULL, updated_at = ?
				WHERE event_id = ? AND handler_name = ?
				""")
			.params(dead ? "DEAD_LETTER" : "FAILED", attempts, utc(now.plus(wait)),
					(error.length() > 1000) ? error.substring(0, 1000) : error, utc(now), eventId, handlerName)
			.update();
	}

	/** The event follows its deliveries: all processed → DISPATCHED; none left to try but one dead → DEAD_LETTER. */
	private void settle(byte[] eventId) {
		Map<String, Object> counts = this.jdbc.sql("""
				SELECT SUM(status = 'PROCESSED') AS processed, SUM(status = 'DEAD_LETTER') AS dead, COUNT(*) AS total
				FROM evt_outbox_delivery WHERE event_id = ?
				""").param(eventId).query().singleRow();
		long total = ((Number) counts.get("total")).longValue();
		long processed = ((Number) counts.get("processed")).longValue();
		long dead = ((Number) counts.get("dead")).longValue();
		LocalDateTime now = utc(this.clock.instant());
		if (processed == total) {
			this.jdbc.sql("UPDATE evt_outbox_event SET status = 'DISPATCHED', dispatched_at = ? WHERE id = ?")
				.params(now, eventId)
				.update();
		}
		else if (processed + dead == total) {
			this.jdbc.sql("UPDATE evt_outbox_event SET status = 'DEAD_LETTER' WHERE id = ?").param(eventId).update();
		}
	}

	private static LocalDateTime utc(Instant instant) {
		return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

}
