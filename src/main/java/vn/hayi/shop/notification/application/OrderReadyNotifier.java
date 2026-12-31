package vn.hayi.shop.notification.application;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import vn.hayi.shop.branch.api.BranchDirectory;
import vn.hayi.shop.customer.api.CustomerProfiles;
import vn.hayi.shop.notification.application.NotificationWriter.NewNotification;
import vn.hayi.shop.order.api.OrderStatuses;
import vn.hayi.shop.platform.outbox.OutboxHandler;
import vn.hayi.shop.platform.outbox.OutboxMessage;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;
import vn.hayi.shop.shared.actor.Persona;

/**
 * The S10 tracer (BE #226): an Order that becomes {@code READY} tells its Customer, once. Reads Order's
 * {@code OrderStatusChanged} from the outbox; any other status is not a meaningful notification (§14.3). The key
 * {@code ORDER_READY|ORDER|<orderId>|<userId>} makes a redelivered event create nothing. An Order no longer
 * {@code READY} when the event is handled (completed, cancelled …) gets nothing: a stale notification is suppressed
 * (§14.9).
 */
@Component
class OrderReadyNotifier implements OutboxHandler {

	/** The event type Order writes (Order's {@code OrderCommandService.ORDER_STATUS_CHANGED}). */
	static final String ORDER_STATUS_CHANGED = "OrderStatusChanged";

	static final String TYPE = "ORDER_READY";

	private final NotificationWriter writer;

	private final CustomerProfiles customers;

	private final BranchDirectory branches;

	private final OrderStatuses orders;

	private final JsonMapper mapper;

	OrderReadyNotifier(NotificationWriter writer, CustomerProfiles customers, BranchDirectory branches,
			OrderStatuses orders, JsonMapper mapper) {
		this.writer = writer;
		this.customers = customers;
		this.branches = branches;
		this.orders = orders;
		this.mapper = mapper;
	}

	@Override
	public String name() {
		return "notification.OrderReady";
	}

	@Override
	public boolean handles(String eventType) {
		return ORDER_STATUS_CHANGED.equals(eventType);
	}

	@Override
	public void handle(OutboxMessage message) {
		JsonNode payload = this.mapper.readTree(message.payload());
		if (!"READY".equals(payload.path("toStatus").asString())) {
			return;
		}
		UUID orderId = UUID.fromString(payload.path("orderId").asString());
		if (!this.orders.statusOf(orderId).map("READY"::equals).orElse(false)) {
			return; // stale: the Order has moved on since (§14.9)
		}
		UUID customerId = UUID.fromString(payload.path("customerId").asString());
		UUID branchId = UUID.fromString(payload.path("branchId").asString());
		UUID userId = this.customers.userIdOf(customerId).orElse(null);
		if (userId == null) {
			return; // no Customer to tell
		}
		String branchName = this.branches.labels(List.of(branchId))
			.values()
			.stream()
			.findFirst()
			.map(BranchDirectory.BranchLabel::name)
			.orElse("");
		this.writer.notify(new NewNotification(TYPE, "ACTIVE_ORDER_CRITICAL", userId, Persona.CUSTOMER,
				Channel.customer(customerId), branchId, "ORDER", orderId,
				TYPE + "|ORDER|" + orderId + "|" + userId,
				Map.of("orderCode", payload.path("orderCode").asString(), "branchName", branchName),
				"/orders/" + orderId));
	}

}
