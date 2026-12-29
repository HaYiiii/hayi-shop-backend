package vn.hayi.shop.notification.application;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;

import vn.hayi.shop.platform.realtime.RealtimeHub;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;
import vn.hayi.shop.shared.actor.Persona;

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

	private final RealtimeHub hub;

	NotificationWriter(NotificationStore store, RealtimeHub hub) {
		this.store = store;
		this.hub = hub;
	}

	/**
	 * @return the new notification's id; empty when one with the same {@code dedupKey} exists
	 * @throws IllegalStateException when the type has no ACTIVE template (the relay retries)
	 */
	public Optional<UUID> notify(NewNotification notification) {
		Optional<UUID> created = this.store.create(notification);
		created.ifPresent(id -> this.hub.publish(notification.signal(), new RealtimeHub.Event(id.toString(),
				"notification.created", Map.of("notificationId", id, "type", notification.type()))));
		return created;
	}

}
