package vn.hayi.shop.catalog.application;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import vn.hayi.shop.platform.outbox.OutboxHandler;
import vn.hayi.shop.platform.outbox.OutboxMessage;
import vn.hayi.shop.platform.realtime.RealtimeHub;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;

/**
 * Turns {@code SoldOutChanged} into the SSE signal {@code soldout.changed} on the Branch's Backoffice stream (API 15
 * §4, API 08 §3): the target and its state as the action wrote it. Clients reload the workspace over REST.
 */
@Component
class SoldOutRealtime implements OutboxHandler {

	private final RealtimeHub hub;

	private final JsonMapper mapper;

	SoldOutRealtime(RealtimeHub hub, JsonMapper mapper) {
		this.hub = hub;
		this.mapper = mapper;
	}

	@Override
	public String name() {
		return "catalog.SoldOutRealtime";
	}

	@Override
	public boolean handles(String eventType) {
		return SoldOutService.SOLD_OUT_CHANGED.equals(eventType);
	}

	@Override
	public void handle(OutboxMessage message) {
		JsonNode payload = this.mapper.readTree(message.payload());
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("targetType", payload.path("targetType").asString());
		data.put("targetId", payload.path("targetId").asString());
		data.put("productId", text(payload, "productId"));
		data.put("state", payload.path("state").asString());
		data.put("heldState", text(payload, "heldState"));
		this.hub.publish(Channel.branch(UUID.fromString(payload.path("branchId").asString())),
				new RealtimeHub.Event(message.eventId().toString(), "soldout.changed", data));
	}

	private static String text(JsonNode payload, String field) {
		JsonNode value = payload.path(field);
		return (value.isMissingNode() || value.isNull()) ? null : value.asString();
	}

}
