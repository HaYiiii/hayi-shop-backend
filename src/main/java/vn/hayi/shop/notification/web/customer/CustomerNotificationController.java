package vn.hayi.shop.notification.web.customer;

import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.notification.application.NotificationCenter;
import vn.hayi.shop.notification.application.NotificationCenter.Item;
import vn.hayi.shop.notification.web.NotificationCursor;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.web.spec.customer.api.NotificationsApi;
import vn.hayi.shop.platform.web.spec.customer.model.NotificationDto;
import vn.hayi.shop.platform.web.spec.customer.model.NotificationPageDto;
import vn.hayi.shop.platform.web.spec.customer.model.OrderSummaryPagePageDto;
import vn.hayi.shop.platform.web.spec.customer.model.NotificationStateDto;
import vn.hayi.shop.platform.web.spec.customer.model.UnreadCountDto;
import vn.hayi.shop.shared.actor.Persona;

/**
 * The signed-in Customer's Notification Center (API 15 §1): whose notifications they are comes from the session only;
 * their Staff notifications, if they also work here, are not shown.
 */
@RestController
class CustomerNotificationController implements NotificationsApi {

	private static final List<String> DEFAULT_STATES = List.of("UNREAD", "READ");

	private final NotificationCenter center;

	CustomerNotificationController(NotificationCenter center) {
		this.center = center;
	}

	@Override
	public ResponseEntity<NotificationPageDto> listMyNotifications(List<NotificationStateDto> state, String cursor,
			Integer limit) {
		List<String> states = (state == null || state.isEmpty()) ? DEFAULT_STATES
				: state.stream().map(NotificationStateDto::getValue).distinct().toList();
		NotificationCenter.Page page = this.center.list(userId(), Persona.CUSTOMER, states,
				NotificationCursor.decode(cursor), limit);
		return ResponseEntity.ok(new NotificationPageDto(page.items().stream().map(this::dto).toList(),
				new OrderSummaryPagePageDto(limit).nextCursor(NotificationCursor.encode(page.next()))));
	}

	@Override
	public ResponseEntity<UnreadCountDto> getMyUnreadNotificationCount() {
		return ResponseEntity.ok(new UnreadCountDto(this.center.unreadCount(userId(), Persona.CUSTOMER)));
	}

	@Override
	public ResponseEntity<NotificationDto> readMyNotification(UUID notificationId, String xCSRFToken) {
		return ResponseEntity.ok(dto(this.center.read(userId(), Persona.CUSTOMER, notificationId)));
	}

	@Override
	public ResponseEntity<Void> readAllMyNotifications(String xCSRFToken) {
		this.center.readAll(userId(), Persona.CUSTOMER);
		return ResponseEntity.noContent().build();
	}

	@Override
	public ResponseEntity<NotificationDto> archiveMyNotification(UUID notificationId, String xCSRFToken) {
		return ResponseEntity.ok(dto(this.center.archive(userId(), Persona.CUSTOMER, notificationId)));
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
