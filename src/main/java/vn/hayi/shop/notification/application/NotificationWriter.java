package vn.hayi.shop.notification.application;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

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

	/** A stored notification: its id, and whether it is shown now (else quiet hours hold it). */
	private record Created(UUID id, boolean showNow) {
	}

	private final NotificationStore store;

	private final NotificationSettings settings;

	private final RealtimeHub hub;

	private final Clock clock;

	private final TransactionTemplate transactions;

	NotificationWriter(NotificationStore store, NotificationSettings settings, RealtimeHub hub, Clock clock,
			PlatformTransactionManager transactionManager) {
		this.store = store;
		this.settings = settings;
		this.hub = hub;
		this.clock = clock;
		this.transactions = new TransactionTemplate(transactionManager);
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
		Optional<Created> created = create(notification);
		created.filter(Created::showNow).ifPresent(c -> signal(this.hub, notification.signal(), c.id(), notification.type()));
		return created.map(Created::id);
	}

	/**
	 * {@link #notify} for several recipients of one source, all or none: they are stored in one transaction and
	 * signalled once it has committed, so a run that stops half-way leaves no recipient behind for the next one.
	 * @return how many were created
	 */
	public int notifyAll(List<NewNotification> notifications) {
		List<Runnable> signals = new ArrayList<>();
		int[] count = { 0 };
		this.transactions.executeWithoutResult(status -> {
			for (NewNotification notification : notifications) {
				create(notification).ifPresent(created -> {
					count[0]++;
					if (created.showNow()) {
						signals.add(() -> signal(this.hub, notification.signal(), created.id(), notification.type()));
					}
				});
			}
		});
		signals.forEach(Runnable::run);
		return count[0];
	}

	private Optional<Created> create(NewNotification notification) {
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
		boolean showNow = scheduledFor == null;
		return this.store.create(notification, scheduledFor).map(id -> new Created(id, showNow));
	}

	/** {@code notification.created} {@code {notificationId, type}} on the recipient's stream (API 15 §4). */
	static void signal(RealtimeHub hub, Channel channel, UUID id, String type) {
		hub.publish(channel, new RealtimeHub.Event(id.toString(), "notification.created",
				Map.of("notificationId", id, "type", type)));
	}

}
