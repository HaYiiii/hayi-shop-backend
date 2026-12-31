package vn.hayi.shop.notification.application;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.platform.realtime.RealtimeHub;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;

/**
 * Lets out the notifications that waited for the end of their recipient's quiet hours (§14.6): each due
 * {@code PENDING} in-app delivery becomes {@code DELIVERED}, and once that has committed the recipient's stream gets
 * {@code notification.created}, as at creation. The conditional update makes it once even when two runs overlap.
 */
@Service
public class QuietHoursRelease {

	/** At most this many per run; the next run takes the rest. */
	static final int BATCH = 500;

	private record Due(UUID deliveryId, UUID notificationId, String type, String payload) {
	}

	private final JdbcClient jdbc;

	private final TransactionTemplate transactions;

	private final RealtimeHub hub;

	private final JsonMapper mapper;

	private final Clock clock;

	QuietHoursRelease(JdbcClient jdbc, TransactionTemplate transactions, RealtimeHub hub, JsonMapper mapper,
			Clock clock) {
		this.jdbc = jdbc;
		this.transactions = transactions;
		this.hub = hub;
		this.mapper = mapper;
		this.clock = clock;
	}

	/** @return how many were let out */
	public int run() {
		Timestamp now = Timestamp.from(Instant.now(this.clock));
		List<Due> due = this.jdbc.sql("""
				SELECT d.id, n.id AS notification_id, n.notification_type, n.payload
				FROM ntf_notification_delivery d JOIN ntf_notification n ON n.id = d.notification_id
				WHERE d.status = 'PENDING' AND d.channel = :channel AND d.next_attempt_at <= :now
				ORDER BY d.next_attempt_at LIMIT :limit""")
			.param("channel", NotificationStore.CHANNEL_IN_APP)
			.param("now", now)
			.param("limit", BATCH)
			.query((rs, n) -> new Due(UuidBinary.fromBytes(rs.getBytes("id")),
					UuidBinary.fromBytes(rs.getBytes("notification_id")), rs.getString("notification_type"),
					rs.getString("payload")))
			.list();
		int released = 0;
		for (Due item : due) {
			Integer updated = this.transactions.execute(status -> this.jdbc.sql("""
					UPDATE ntf_notification_delivery
					SET status = 'DELIVERED', attempt_count = attempt_count + 1, sent_at = :now, delivered_at = :now,
					  updated_at = :now, version = version + 1
					WHERE id = :id AND status = 'PENDING'""")
				.param("now", now)
				.param("id", UuidBinary.toBytes(item.deliveryId()))
				.update());
			if (updated != null && updated == 1) {
				released++;
				signal(item);
			}
		}
		return released;
	}

	private void signal(Due item) {
		if (item.payload() == null) {
			return;
		}
		JsonNode signal = this.mapper.readTree(item.payload()).path("signal");
		if (signal.isMissingNode()) {
			return;
		}
		Channel channel = new Channel(signal.path("kind").asString(), UUID.fromString(signal.path("id").asString()));
		NotificationWriter.signal(this.hub, channel, item.notificationId(), item.type());
	}

}
