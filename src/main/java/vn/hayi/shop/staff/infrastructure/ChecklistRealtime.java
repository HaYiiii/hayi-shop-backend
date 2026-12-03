package vn.hayi.shop.staff.infrastructure;

import static vn.hayi.shop.platform.persistence.UuidBinary.fromBytes;
import static vn.hayi.shop.platform.persistence.UuidBinary.toBytes;

import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import vn.hayi.shop.platform.outbox.OutboxHandler;
import vn.hayi.shop.platform.outbox.OutboxMessage;
import vn.hayi.shop.platform.realtime.RealtimeHub;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;

/**
 * Turns committed {@code ChecklistChanged} events into the SSE signal {@code checklist.changed} on the Branch stream
 * (API 15 §4) with the checklist as it is now; the Barista Screen reloads its queue over REST.
 */
@Component
class ChecklistRealtime implements OutboxHandler {

	private final JdbcClient jdbc;

	private final RealtimeHub hub;

	ChecklistRealtime(JdbcClient jdbc, RealtimeHub hub) {
		this.jdbc = jdbc;
		this.hub = hub;
	}

	@Override
	public String name() {
		return "staff.ChecklistRealtime";
	}

	@Override
	public boolean handles(String eventType) {
		return JdbcPreparationChecklists.CHECKLIST_CHANGED.equals(eventType);
	}

	@Override
	public void handle(OutboxMessage message) {
		UUID orderId = message.aggregateId();
		this.jdbc.sql("SELECT branch_id, status, version FROM stf_preparation_checklist WHERE order_id = ?")
			.param(toBytes(orderId))
			.query()
			.listOfRows()
			.forEach(row -> this.hub.publish(Channel.branch(fromBytes((byte[]) row.get("branch_id"))),
					new RealtimeHub.Event(message.eventId().toString(), "checklist.changed",
							Map.of("orderId", orderId, "status", row.get("status"), "version",
									((Number) row.get("version")).longValue()))));
	}

}
