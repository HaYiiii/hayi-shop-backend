package vn.hayi.shop.order.web.backoffice;

import java.util.List;
import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import vn.hayi.shop.platform.realtime.RealtimeHub;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.platform.security.RequiresPermission;

/**
 * The Backoffice stream of one Branch (API 15 §4, {@code backoffice-v1.yaml} {@code getBranchEvents}):
 * {@code order.changed} and {@code checklist.changed} of that Branch only. Written by hand because the generated
 * interface cannot return an {@link SseEmitter}; the contract still lives in the spec. Permission and scope are checked
 * when the stream opens.
 */
@RestController
class BackofficeOrderEventsController {

	private final RealtimeHub hub;

	BackofficeOrderEventsController(RealtimeHub hub) {
		this.hub = hub;
	}

	@GetMapping(path = "/api/backoffice/v1/branches/{branchId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	@RequiresPermission(Permission.ORDER_VIEW)
	public ResponseEntity<SseEmitter> getBranchEvents(@PathVariable UUID branchId,
			@RequestHeader(name = "Last-Event-ID", required = false) String lastEventId) {
		// The Branch's events and the signed-in user's own signals (notification.created, API 15 §4, BE #226)
		UUID userId = AuthenticatedSession.require().userId();
		return RealtimeHub.streaming(
				this.hub.subscribe(List.of(Channel.branch(branchId), Channel.staffUser(userId)), lastEventId));
	}

}
