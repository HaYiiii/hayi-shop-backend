package vn.hayi.shop.notification.application;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.notification.application.NotificationWriter.NewNotification;
import vn.hayi.shop.notification.domain.Template;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Stores a notification (ERD 14): renders the ACTIVE template of its type for {@code IN_APP} and the locale (Decision
 * BM1: seeded, version 1), keeps the rendered title and body with the template id (§14.8), and one {@code IN_APP}
 * delivery {@code DELIVERED}, since the center itself is the channel. {@code uk_ntf_notification__dedup_key} makes a
 * second one with the same key a no-op.
 */
@Component
class NotificationStore {

	static final String CHANNEL_IN_APP = "IN_APP";

	static final String DEFAULT_LOCALE = "vi-VN";

	private final JdbcClient jdbc;

	private final Clock clock;

	NotificationStore(JdbcClient jdbc, Clock clock) {
		this.jdbc = jdbc;
		this.clock = clock;
	}

	/**
	 * @param scheduledFor when it may be shown and signalled (quiet hours, §14.6); {@code null} = now. Until then the
	 * {@code IN_APP} delivery is {@code PENDING} at that time and the stream to signal is kept in {@code payload}
	 * @return the new id; empty when the {@code dedupKey} exists
	 */
	@Transactional
	public Optional<UUID> create(NewNotification notification, Instant scheduledFor) {
		Template template = activeTemplate(notification.type(), DEFAULT_LOCALE);
		UUID id = UuidV7.generate();
		Timestamp now = Timestamp.from(Instant.now(this.clock));
		Timestamp scheduled = (scheduledFor != null) ? Timestamp.from(scheduledFor) : null;
		String payload = (scheduledFor != null) ? "{\"signal\":{\"kind\":\"" + notification.signal().kind()
				+ "\",\"id\":\"" + notification.signal().id() + "\"}}" : null;
		try {
			this.jdbc.sql("""
					INSERT INTO ntf_notification (id, notification_type, priority_class, recipient_user_id,
					  recipient_persona, branch_id, source_type, source_id, dedup_key, template_id, locale, title_rendered,
					  body_rendered, deep_link, payload, user_state, scheduled_for, created_at, updated_at)
					VALUES (:id, :type, :priority, :recipient, :persona, :branch, :sourceType, :sourceId, :dedup,
					  :template, :locale, :title, :body, :deepLink, :payload, 'UNREAD', :scheduled, :now, :now)""")
				.param("id", UuidBinary.toBytes(id))
				.param("type", notification.type())
				.param("priority", notification.priorityClass())
				.param("recipient", UuidBinary.toBytes(notification.recipientUserId()))
				.param("persona", notification.persona().name())
				.param("branch", bytesOrNull(notification.branchId()))
				.param("sourceType", notification.sourceType())
				.param("sourceId", bytesOrNull(notification.sourceId()))
				.param("dedup", notification.dedupKey())
				.param("template", UuidBinary.toBytes(template.id()))
				.param("locale", DEFAULT_LOCALE)
				.param("title", truncate(template.renderSubject(notification.values()), 255))
				.param("body", truncate(template.renderBody(notification.values()), 2000))
				.param("deepLink", notification.deepLink())
				.param("payload", payload)
				.param("scheduled", scheduled)
				.param("now", now)
				.update();
		}
		catch (DuplicateKeyException ex) {
			// already notified (§14.3, §14.9): a replay changes nothing; MySQL rolls back only that statement
			return Optional.empty();
		}
		if (scheduled == null) {
			this.jdbc.sql("""
					INSERT INTO ntf_notification_delivery (id, notification_id, channel, status, attempt_count, sent_at,
					  delivered_at, created_at, updated_at)
					VALUES (:id, :notification, :channel, 'DELIVERED', 1, :now, :now, :now, :now)""")
				.param("id", UuidBinary.toBytes(UuidV7.generate()))
				.param("notification", UuidBinary.toBytes(id))
				.param("channel", CHANNEL_IN_APP)
				.param("now", now)
				.update();
		}
		else {
			this.jdbc.sql("""
					INSERT INTO ntf_notification_delivery (id, notification_id, channel, status, attempt_count,
					  next_attempt_at, created_at, updated_at)
					VALUES (:id, :notification, :channel, 'PENDING', 0, :scheduled, :now, :now)""")
				.param("id", UuidBinary.toBytes(UuidV7.generate()))
				.param("notification", UuidBinary.toBytes(id))
				.param("channel", CHANNEL_IN_APP)
				.param("scheduled", scheduled)
				.param("now", now)
				.update();
		}
		return Optional.of(id);
	}

	/** Whether a notification of {@code type} about that source exists, for any recipient. */
	boolean exists(String type, String sourceType, UUID sourceId) {
		return this.jdbc.sql("""
				SELECT COUNT(*) FROM ntf_notification
				WHERE source_type = :sourceType AND source_id = :sourceId AND notification_type = :type""")
			.param("sourceType", sourceType)
			.param("sourceId", UuidBinary.toBytes(sourceId))
			.param("type", type)
			.query(Long.class)
			.single() > 0;
	}

	private Template activeTemplate(String type, String locale) {
		return this.jdbc.sql("""
				SELECT id, subject_template, body_template FROM ntf_notification_template
				WHERE notification_type = :type AND channel = :channel AND locale = :locale AND status = 'ACTIVE'
				ORDER BY version_no DESC LIMIT 1""")
			.param("type", type)
			.param("channel", CHANNEL_IN_APP)
			.param("locale", locale)
			.query((rs, row) -> new Template(UuidBinary.fromBytes(rs.getBytes("id")), rs.getString("subject_template"),
					rs.getString("body_template")))
			.optional()
			.orElseThrow(() -> new IllegalStateException("No ACTIVE " + CHANNEL_IN_APP + " template for " + type));
	}

	private static byte[] bytesOrNull(UUID id) {
		return (id != null) ? UuidBinary.toBytes(id) : null;
	}

	private static String truncate(String text, int max) {
		return (text.length() <= max) ? text : text.substring(0, max);
	}

}
