package vn.hayi.shop.notification.application;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;

import vn.hayi.shop.notification.domain.NotificationCategory;
import vn.hayi.shop.platform.realtime.RealtimeHub;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;
import vn.hayi.shop.shared.actor.Persona;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * Creates one in-app notification for one recipient (Notification §14.3, §14.7–14.9): {@link NotificationStore} renders
 * and stores it in its own transaction; once that has committed, the recipient's stream gets
 * {@code notification.created} {@code {notificationId, type}} (API 15 §4): a Customer's stream, or every Branch stream
 * the Staff user has open. The {@code dedupKey} makes it happen once: a replayed event creates and signals nothing.
 */
@Service
public class NotificationWriter {

	/**
	 * @param recipientUserId the user it is for
	 * @param signal the stream to signal: {@link Channel#customer} for a Customer, {@link Channel#staffUser} for Staff
	 * @param dedupKey type + source + recipient (+ state): the same key never creates a second notification
	 * @param values the template's placeholders
	 */
	public record NewNotification(String type, String priorityClass, UUID recipientUserId, Persona persona,
			Channel signal, UUID branchId, String sourceType, UUID sourceId, String dedupKey, Map<String, String> values,
			String deepLink) {
	}

	private final NotificationStore store;

	private final NotificationSettings settings;

	private final RealtimeHub hub;

	private final Clock clock;

	NotificationWriter(NotificationStore store, NotificationSettings settings, RealtimeHub hub, Clock clock) {
		this.store = store;
		this.settings = settings;
		this.hub = hub;
		this.clock = clock;
	}

	/**
	 * The recipient's settings apply unless the priority class is mandatory (§14.5, §14.6): a category they turned
	 * off creates nothing, and inside their quiet hours the notification waits until the end of them, when
	 * {@link QuietHoursRelease} signals it.
	 * @return the new notification's id; empty when one with the same {@code dedupKey} exists or the recipient turned
	 * its category off
	 * @throws IllegalStateException when the type has no ACTIVE template (the relay retries)
	 */
	public Optional<UUID> notify(NewNotification notification) {
		Instant scheduledFor = null;
		if (!NotificationCategory.isMandatory(notification.priorityClass())) {
			UUID user = notification.recipientUserId();
			Optional<NotificationCategory> category = NotificationCategory.of(notification.type());
			if (category.isPresent() && !this.settings.wants(user, category.get())) {
				return Optional.empty();
			}
			scheduledFor = this.settings.quietHours(user)
				.flatMap(quiet -> quiet.releaseAt(Instant.now(this.clock), BranchTime.DEFAULT_ZONE))
				.orElse(null);
		}
		Optional<UUID> created = this.store.create(notification, scheduledFor);
		if (scheduledFor == null) {
			created.ifPresent(id -> signal(this.hub, notification.signal(), id, notification.type()));
		}
		return created;
	}

	/** {@code notification.created} {@code {notificationId, type}} on the recipient's stream (API 15 §4). */
	static void signal(RealtimeHub hub, Channel channel, UUID id, String type) {
		hub.publish(channel, new RealtimeHub.Event(id.toString(), "notification.created",
				Map.of("notificationId", id, "type", type)));
	}

}
