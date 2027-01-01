package vn.hayi.shop.notification.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.notification.api.NotificationErrorCode;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.actor.Persona;
import vn.hayi.shop.shared.error.DomainException;

/**
 * The Notification Center of one signed-in user (API 15 §1, Notification §14.7): always scoped to the session's user
 * <em>and</em> persona, so a Staff user never sees their Customer notifications and the reverse. Another user's id
 * answers like an unknown one ({@code NOTIFICATION_NOT_FOUND}). User state ({@code UNREAD → READ}, any →
 * {@code ARCHIVED}) is separate from delivery; repeating an action is safe.
 */
@Service
public class NotificationCenter {

	public record Item(UUID notificationId, String type, String priorityClass, String title, String body,
			String deepLink, String state, Instant createdAt) {
	}

	/** Keyset position of a page's last item, newest first. */
	public record Position(Instant createdAt, UUID notificationId) {
	}

	/** @param next where the next page starts; {@code null} when there is none */
	public record Page(List<Item> items, Position next) {
	}

	private static final String COLUMNS = "id, notification_type, priority_class, title_rendered, body_rendered,"
			+ " deep_link, user_state, created_at";

	/** A notification waiting out quiet hours (§14.6) is not there yet, for any action. */
	private static final String VISIBLE = " AND (scheduled_for IS NULL OR scheduled_for <= :visibleAt)";

	private final JdbcClient jdbc;

	private final Clock clock;

	NotificationCenter(JdbcClient jdbc, Clock clock) {
		this.jdbc = jdbc;
		this.clock = clock;
	}

	/** @param states non-empty */
	@Transactional(readOnly = true)
	public Page list(UUID userId, Persona persona, Collection<String> states, Position after, int limit) {
		String keyset = (after != null)
				? " AND (created_at < :at OR (created_at = :at AND id < :afterId))" : "";
		var query = this.jdbc.sql("SELECT " + COLUMNS + " FROM ntf_notification"
				+ " WHERE recipient_user_id = :user AND recipient_persona = :persona AND user_state IN (:states)"
				+ VISIBLE + keyset + " ORDER BY created_at DESC, id DESC LIMIT :limit")
			.param("visibleAt", Timestamp.from(Instant.now(this.clock)))
			.param("user", UuidBinary.toBytes(userId))
			.param("persona", persona.name())
			.param("states", List.copyOf(states))
			.param("limit", limit + 1);
		if (after != null) {
			query = query.param("at", Timestamp.from(after.createdAt()))
				.param("afterId", UuidBinary.toBytes(after.notificationId()));
		}
		List<Item> rows = query.query(NotificationCenter::item).list();
		if (rows.size() <= limit) {
			return new Page(rows, null);
		}
		List<Item> page = rows.subList(0, limit);
		Item last = page.getLast();
		return new Page(List.copyOf(page), new Position(last.createdAt(), last.notificationId()));
	}

	@Transactional(readOnly = true)
	public long unreadCount(UUID userId, Persona persona) {
		return this.jdbc.sql("SELECT COUNT(*) FROM ntf_notification"
				+ " WHERE recipient_user_id = :user AND recipient_persona = :persona AND user_state = 'UNREAD'" + VISIBLE)
			.param("visibleAt", Timestamp.from(Instant.now(this.clock)))
			.param("user", UuidBinary.toBytes(userId))
			.param("persona", persona.name())
			.query(Long.class)
			.single();
	}

	/**
	 * {@code UNREAD → READ}; {@code READ} and {@code ARCHIVED} stay.
	 * @throws DomainException {@code NOTIFICATION_NOT_FOUND}
	 */
	@Transactional
	public Item read(UUID userId, Persona persona, UUID notificationId) {
		require(userId, persona, notificationId);
		Timestamp now = Timestamp.from(Instant.now(this.clock));
		this.jdbc.sql("UPDATE ntf_notification SET user_state = 'READ', read_at = :now, updated_at = :now"
				+ " WHERE id = :id AND user_state = 'UNREAD'")
			.param("now", now)
			.param("id", UuidBinary.toBytes(notificationId))
			.update();
		return require(userId, persona, notificationId);
	}

	/** Every {@code UNREAD} of the user becomes {@code READ}. */
	@Transactional
	public void readAll(UUID userId, Persona persona) {
		Timestamp now = Timestamp.from(Instant.now(this.clock));
		this.jdbc.sql("UPDATE ntf_notification SET user_state = 'READ', read_at = :now, updated_at = :now"
				+ " WHERE recipient_user_id = :user AND recipient_persona = :persona AND user_state = 'UNREAD'" + VISIBLE)
			.param("visibleAt", Timestamp.from(Instant.now(this.clock)))
			.param("now", now)
			.param("user", UuidBinary.toBytes(userId))
			.param("persona", persona.name())
			.update();
	}

	/**
	 * Any state → {@code ARCHIVED}.
	 * @throws DomainException {@code NOTIFICATION_NOT_FOUND}
	 */
	@Transactional
	public Item archive(UUID userId, Persona persona, UUID notificationId) {
		require(userId, persona, notificationId);
		this.jdbc.sql("UPDATE ntf_notification SET user_state = 'ARCHIVED', updated_at = :now"
				+ " WHERE id = :id AND user_state <> 'ARCHIVED'")
			.param("now", Timestamp.from(Instant.now(this.clock)))
			.param("id", UuidBinary.toBytes(notificationId))
			.update();
		return require(userId, persona, notificationId);
	}

	private Item require(UUID userId, Persona persona, UUID notificationId) {
		return this.jdbc.sql("SELECT " + COLUMNS + " FROM ntf_notification"
				+ " WHERE id = :id AND recipient_user_id = :user AND recipient_persona = :persona" + VISIBLE)
			.param("visibleAt", Timestamp.from(Instant.now(this.clock)))
			.param("id", UuidBinary.toBytes(notificationId))
			.param("user", UuidBinary.toBytes(userId))
			.param("persona", persona.name())
			.query(NotificationCenter::item)
			.optional()
			.orElseThrow(() -> new DomainException(NotificationErrorCode.NOTIFICATION_NOT_FOUND,
					"No notification " + notificationId + " for this user"));
	}

	private static Item item(ResultSet rs, int row) throws SQLException {
		return new Item(UuidBinary.fromBytes(rs.getBytes("id")), rs.getString("notification_type"),
				rs.getString("priority_class"), rs.getString("title_rendered"), rs.getString("body_rendered"),
				rs.getString("deep_link"), rs.getString("user_state"), rs.getTimestamp("created_at").toInstant());
	}

}
