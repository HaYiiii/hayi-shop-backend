package vn.hayi.shop.platform.outbox;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;
import vn.hayi.shop.platform.observability.TraceIds;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Appends an event to the project outbox ({@code evt_outbox_event}, ERD 16-foundation) in the caller's transaction,
 * so the event exists exactly when the business change commits (Decision E). Reliable side effects go through here,
 * never through Modulith's publication registry. S5 only writes; the relay comes in S6.
 */
@Component
public class OutboxWriter {

	private final JdbcClient jdbc;

	private final JsonMapper mapper;

	private final Clock clock;

	OutboxWriter(JdbcClient jdbc, JsonMapper mapper, Clock clock) {
		this.jdbc = jdbc;
		this.mapper = mapper;
		this.clock = clock;
	}

	/**
	 * @param payload an explicit event record, never an entity graph; serialized as JSON
	 * @return the event id, which consumers use to deduplicate
	 */
	@Transactional(propagation = Propagation.MANDATORY)
	public UUID append(String eventType, String sourceModule, String aggregateType, UUID aggregateId, Object payload) {
		UUID id = UuidV7.generate();
		this.jdbc.sql("""
				INSERT INTO evt_outbox_event (id, event_type, source_module, aggregate_type, aggregate_id, payload, status,
				  occurred_at, trace_id)
				VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?, ?)
				""")
			.params(UuidBinary.toBytes(id), eventType, sourceModule, aggregateType,
					(aggregateId != null) ? UuidBinary.toBytes(aggregateId) : null,
					this.mapper.writeValueAsString(payload),
					LocalDateTime.ofInstant(this.clock.instant(), ZoneOffset.UTC), TraceIds.current())
			.update();
		return id;
	}

}
