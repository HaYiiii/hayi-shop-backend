package vn.hayi.shop.notification.web.backoffice;

import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.notification.application.NotificationCenter;
import vn.hayi.shop.notification.application.NotificationCenter.Item;
import vn.hayi.shop.notification.web.NotificationCursor;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.web.spec.backoffice.api.NotificationsApi;
import vn.hayi.shop.platform.web.spec.backoffice.model.NotificationDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.NotificationPageDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.NotificationPagePageDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.NotificationStateDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.UnreadCountDto;
import vn.hayi.shop.shared.actor.Persona;

/**
 * The signed-in Staff user's Notification Center (API 15 §1): their own notifications as Staff, from the session; no
 * permission is needed to read one's own (an action a notification points to is checked where it is taken, §14.7).
 */
@RestController
class BackofficeNotificationController implements NotificationsApi {

	private static final List<String> DEFAULT_STATES = List.of("UNREAD", "READ");

	private final NotificationCenter center;

	BackofficeNotificationController(NotificationCenter center) {
		this.center = center;
	}

	@Override
	public ResponseEntity<NotificationPageDto> listMyStaffNotifications(List<NotificationStateDto> state,
			String cursor, Integer limit) {
		List<String> states = (state == null || state.isEmpty()) ? DEFAULT_STATES
				: state.stream().map(NotificationStateDto::getValue).distinct().toList();
		NotificationCenter.Page page = this.center.list(userId(), Persona.STAFF, states,
				NotificationCursor.decode(cursor), limit);
		return ResponseEntity.ok(new NotificationPageDto(page.items().stream().map(this::dto).toList(),
				new NotificationPagePageDto(limit).nextCursor(NotificationCursor.encode(page.next()))));
	}

	@Override
	public ResponseEntity<UnreadCountDto> getMyStaffUnreadNotificationCount() {
		return ResponseEntity.ok(new UnreadCountDto(this.center.unreadCount(userId(), Persona.STAFF)));
	}

	@Override
	public ResponseEntity<NotificationDto> readMyStaffNotification(UUID notificationId, String xCSRFToken) {
		return ResponseEntity.ok(dto(this.center.read(userId(), Persona.STAFF, notificationId)));
	}

	@Override
	public ResponseEntity<Void> readAllMyStaffNotifications(String xCSRFToken) {
		this.center.readAll(userId(), Persona.STAFF);
		return ResponseEntity.noContent().build();
	}

	@Override
	public ResponseEntity<NotificationDto> archiveMyStaffNotification(UUID notificationId, String xCSRFToken) {
		return ResponseEntity.ok(dto(this.center.archive(userId(), Persona.STAFF, notificationId)));
	}

	private static UUID userId() {
		return AuthenticatedSession.require().userId();
	}

	private NotificationDto dto(Item item) {
		return new NotificationDto(item.notificationId(), item.type(),
				NotificationDto.PriorityClassEnum.fromValue(item.priorityClass()), item.title(), item.body(),
				item.deepLink(), NotificationStateDto.fromValue(item.state()), item.createdAt().atOffset(ZoneOffset.UTC));
	}

}
