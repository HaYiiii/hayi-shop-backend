package vn.hayi.shop.platform.outbox;

/**
 * A consumer of outbox events (Outbox & Jobs, Decision E): the relay gives each matching event to each handler once
 * it is committed, at least once, with its event id for deduplication. A handler throws to be retried later; it must be
 * idempotent.
 */
public interface OutboxHandler {

	/** Stable name, stored in {@code evt_outbox_delivery.handler_name}, e.g. {@code order.Realtime}. */
	String name();

	boolean handles(String eventType);

	void handle(OutboxMessage message);

}
