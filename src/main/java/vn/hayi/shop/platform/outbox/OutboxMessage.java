package vn.hayi.shop.platform.outbox;

import java.time.Instant;
import java.util.UUID;

/**
 * One committed outbox event as a handler sees it.
 * @param eventId the outbox id (UUIDv7): unique and time-ordered, for deduplication and SSE ids
 * @param payload the event's JSON, as written by {@link OutboxWriter}
 */
public record OutboxMessage(UUID eventId, String eventType, String sourceModule, UUID aggregateId, String payload,
		Instant occurredAt) {
}
