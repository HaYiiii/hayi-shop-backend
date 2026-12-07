package vn.hayi.shop.order.web.customer;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import vn.hayi.shop.customer.api.CustomerErrorCode;
import vn.hayi.shop.customer.api.CustomerProfiles;
import vn.hayi.shop.platform.realtime.RealtimeHub;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.shared.error.DomainException;

/**
 * The signed-in Customer's stream (API 15 §4, {@code customer-v1.yaml} {@code getMyEvents}): {@code order.changed} of
 * their own Orders only; whose they are comes from the session. Written by hand because the generated interface cannot
 * return an {@link SseEmitter}.
 */
@RestController
class CustomerOrderEventsController {

	private final RealtimeHub hub;

	private final CustomerProfiles customers;

	CustomerOrderEventsController(RealtimeHub hub, CustomerProfiles customers) {
		this.hub = hub;
		this.customers = customers;
	}

	@GetMapping(path = "/api/customer/v1/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
	public ResponseEntity<SseEmitter> getMyEvents(
			@RequestHeader(name = "Last-Event-ID", required = false) String lastEventId) {
		CustomerProfiles.Summary customer = this.customers.findByUser(AuthenticatedSession.require().userId())
			.orElseThrow(() -> new DomainException(CustomerErrorCode.CUSTOMER_PROFILE_NOT_FOUND, "No Customer profile"));
		return RealtimeHub.streaming(this.hub.subscribe(Channel.customer(customer.customerId()), lastEventId));
	}

}
