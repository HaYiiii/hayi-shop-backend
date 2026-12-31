package vn.hayi.shop.notification.application;

import java.sql.Time;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalTime;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.notification.api.NotificationErrorCode;
import vn.hayi.shop.notification.domain.NotificationCategory;
import vn.hayi.shop.notification.domain.QuietHours;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.error.RuleViolationsException.Violation;

/**
 * A user's notification settings (API 15 §2, ERD 14): locale, quiet hours and one preference per category × channel.
 * They belong to the user, so both surfaces show the same ones. Without a saved row a user has the defaults (every
 * category on, no quiet hours) at version 0; each save adds one. A mandatory category (§14.5) cannot be turned off.
 */
@Service
public class NotificationSettings {

	public static final String CHANNEL_IN_APP = NotificationStore.CHANNEL_IN_APP;

	public static final String DEFAULT_LOCALE = NotificationStore.DEFAULT_LOCALE;

	/** @param category a {@link NotificationCategory} name */
	public record Preference(String category, String channel, boolean enabled, boolean mandatory) {
	}

	/** @param quietStart {@code null} with {@code quietEnd} = no quiet hours (local time, §14.6) */
	public record Settings(String locale, LocalTime quietStart, LocalTime quietEnd, List<Preference> preferences,
			long version) {
	}

	/** @param category a {@link NotificationCategory} name */
	public record PreferenceChange(String category, String channel, boolean enabled) {
	}

	private record Row(String locale, QuietHours quietHours, long version) {
	}

	private final JdbcClient jdbc;

	private final Clock clock;

	NotificationSettings(JdbcClient jdbc, Clock clock) {
		this.jdbc = jdbc;
		this.clock = clock;
	}

	@Transactional(readOnly = true)
	public Settings get(UUID userId) {
		Row row = row(userId, false).orElse(new Row(DEFAULT_LOCALE, null, 0));
		QuietHours quiet = row.quietHours();
		return new Settings(row.locale(), (quiet != null) ? quiet.start() : null, (quiet != null) ? quiet.end() : null,
				preferences(userId), row.version());
	}

	/**
	 * Replaces locale and quiet hours (both times or neither); each change sets its category × channel, the others
	 * keep their value.
	 * @throws RuleViolationsException {@code VALIDATION_FAILED} for one time without the other, or start = end
	 * @throws DomainException {@code VERSION_CONFLICT} when {@code expected} is not the current version;
	 * {@code NOTIFICATION_PREFERENCE_MANDATORY} when a change turns a mandatory category off
	 */
	@Transactional
	public Settings update(UUID userId, ExpectedVersion expected, String locale, LocalTime quietStart,
			LocalTime quietEnd, List<PreferenceChange> changes) {
		if ((quietStart == null) != (quietEnd == null) || (quietStart != null && quietStart.equals(quietEnd))) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new Violation("quietHours", "START_EQUALS_END_OR_MISSING")));
		}
		QuietHours quietHours = (quietStart != null) ? new QuietHours(quietStart, quietEnd) : null;
		for (PreferenceChange change : changes) {
			if (NotificationCategory.valueOf(change.category()).mandatory() && !change.enabled()) {
				throw new DomainException(NotificationErrorCode.NOTIFICATION_PREFERENCE_MANDATORY,
						change.category() + " cannot be turned off");
			}
		}
		Optional<Row> current = row(userId, true);
		expected.verify(current.map(Row::version).orElse(0L));
		Timestamp now = Timestamp.from(Instant.now(this.clock));
		Time start = (quietHours != null) ? Time.valueOf(quietHours.start()) : null;
		Time end = (quietHours != null) ? Time.valueOf(quietHours.end()) : null;
		if (current.isEmpty()) {
			try {
				this.jdbc.sql("""
						INSERT INTO ntf_user_notification_setting (user_id, locale, quiet_hours_start, quiet_hours_end,
						  updated_at, version)
						VALUES (:user, :locale, :start, :end, :now, 1)""")
					.param("user", UuidBinary.toBytes(userId))
					.param("locale", locale)
					.param("start", start)
					.param("end", end)
					.param("now", now)
					.update();
			}
			catch (DuplicateKeyException ex) {
				// a concurrent first save committed first: this one was based on version 0
				throw new DomainException(CommonErrorCode.VERSION_CONFLICT, "Settings were saved concurrently");
			}
		}
		else {
			this.jdbc.sql("""
					UPDATE ntf_user_notification_setting
					SET locale = :locale, quiet_hours_start = :start, quiet_hours_end = :end, updated_at = :now,
					  version = version + 1
					WHERE user_id = :user""")
				.param("user", UuidBinary.toBytes(userId))
				.param("locale", locale)
				.param("start", start)
				.param("end", end)
				.param("now", now)
				.update();
		}
		for (PreferenceChange change : changes) {
			this.jdbc.sql("""
					INSERT INTO ntf_notification_preference (user_id, category, channel, is_enabled, updated_at)
					VALUES (:user, :category, :channel, :enabled, :now)
					ON DUPLICATE KEY UPDATE is_enabled = VALUES(is_enabled), updated_at = VALUES(updated_at)""")
				.param("user", UuidBinary.toBytes(userId))
				.param("category", change.category())
				.param("channel", change.channel())
				.param("enabled", change.enabled())
				.param("now", now)
				.update();
		}
		return get(userId);
	}

	/** Whether the user wants notifications of {@code category} in the Notification Center; on unless turned off. */
	@Transactional(readOnly = true)
	public boolean wants(UUID userId, NotificationCategory category) {
		return this.jdbc.sql("""
				SELECT is_enabled FROM ntf_notification_preference
				WHERE user_id = :user AND category = :category AND channel = :channel""")
			.param("user", UuidBinary.toBytes(userId))
			.param("category", category.name())
			.param("channel", CHANNEL_IN_APP)
			.query(Boolean.class)
			.optional()
			.orElse(true);
	}

	/** The user's quiet hours; empty when none. */
	@Transactional(readOnly = true)
	public Optional<QuietHours> quietHours(UUID userId) {
		return row(userId, false).map(Row::quietHours);
	}

	private Optional<Row> row(UUID userId, boolean lock) {
		return this.jdbc.sql("SELECT locale, quiet_hours_start, quiet_hours_end, version"
				+ " FROM ntf_user_notification_setting WHERE user_id = :user" + (lock ? " FOR UPDATE" : ""))
			.param("user", UuidBinary.toBytes(userId))
			.query((rs, n) -> {
				Time start = rs.getTime("quiet_hours_start");
				Time end = rs.getTime("quiet_hours_end");
				QuietHours quiet = (start != null && end != null)
						? new QuietHours(start.toLocalTime(), end.toLocalTime()) : null;
				return new Row(rs.getString("locale"), quiet, rs.getLong("version"));
			})
			.optional();
	}

	private List<Preference> preferences(UUID userId) {
		Map<NotificationCategory, Boolean> saved = new EnumMap<>(NotificationCategory.class);
		this.jdbc.sql("""
				SELECT category, is_enabled FROM ntf_notification_preference
				WHERE user_id = :user AND channel = :channel""")
			.param("user", UuidBinary.toBytes(userId))
			.param("channel", CHANNEL_IN_APP)
			.query((rs, n) -> Map.entry(rs.getString("category"), rs.getBoolean("is_enabled")))
			.list()
			.forEach(entry -> {
				try {
					saved.put(NotificationCategory.valueOf(entry.getKey()), entry.getValue());
				}
				catch (IllegalArgumentException ex) {
					// a category this build no longer knows: not shown
				}
			});
		return List.of(NotificationCategory.values())
			.stream()
			.map(category -> new Preference(category.name(), CHANNEL_IN_APP,
					category.mandatory() || saved.getOrDefault(category, true), category.mandatory()))
			.toList();
	}

}
