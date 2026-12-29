package vn.hayi.shop.catalog.application;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import vn.hayi.shop.catalog.domain.BranchListingRepository;
import vn.hayi.shop.catalog.domain.BranchOptionItemListing;
import vn.hayi.shop.catalog.domain.BranchOptionItemListingRepository;
import vn.hayi.shop.catalog.domain.BranchProductListing;
import vn.hayi.shop.catalog.domain.BranchVariantListing;
import vn.hayi.shop.catalog.domain.SoldOutState;
import vn.hayi.shop.platform.outbox.OutboxHandler;
import vn.hayi.shop.platform.outbox.OutboxMessage;
import vn.hayi.shop.platform.realtime.RealtimeHub;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;

/**
 * Turns {@code SoldOutChanged} into the SSE signal {@code soldout.changed} on the Branch's Backoffice stream (API 15
 * §4, API 08 §3). The signal carries the target's state and version as they are now, read at relay time, so a late or
 * repeated delivery never shows an older state; clients reload the workspace over REST.
 */
@Component
class SoldOutRealtime implements OutboxHandler {

	private final BranchListingRepository listings;

	private final BranchOptionItemListingRepository optionListings;

	private final RealtimeHub hub;

	private final JsonMapper mapper;

	SoldOutRealtime(BranchListingRepository listings, BranchOptionItemListingRepository optionListings,
			RealtimeHub hub, JsonMapper mapper) {
		this.listings = listings;
		this.optionListings = optionListings;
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
	@Transactional(readOnly = true)
	public void handle(OutboxMessage message) {
		JsonNode payload = this.mapper.readTree(message.payload());
		UUID branchId = UUID.fromString(payload.path("branchId").asString());
		String targetType = payload.path("targetType").asString();
		UUID targetId = UUID.fromString(payload.path("targetId").asString());
		UUID productId = uuid(payload, "productId");
		SoldOutState state;
		long version;
		if ("OPTION_ITEM".equals(targetType)) {
			Optional<BranchOptionItemListing> listing = this.optionListings
				.findById(new BranchOptionItemListing.Key(branchId, targetId));
			state = listing.map(BranchOptionItemListing::soldOutState).orElse(SoldOutState.INHERITED);
			version = listing.map(BranchOptionItemListing::getVersion).orElse(0L);
		}
		else {
			UUID listed = "VARIANT".equals(targetType) ? productId : targetId;
			Optional<BranchProductListing> listing = this.listings.findByBranchIdAndProductId(branchId, listed);
			state = listing.map(l -> "VARIANT".equals(targetType)
					? l.variant(targetId).map(BranchVariantListing::soldOutState).orElse(SoldOutState.INHERITED)
					: l.soldOutState())
				.orElse(SoldOutState.INHERITED);
			version = listing.map(BranchProductListing::getVersion).orElse(0L);
		}
		Map<String, Object> data = new LinkedHashMap<>();
		data.put("targetType", targetType);
		data.put("targetId", targetId);
		data.put("productId", productId);
		data.put("state", state.state().name());
		data.put("heldState", (state.heldState() != null) ? state.heldState().name() : null);
		data.put("version", version);
		this.hub.publish(Channel.branch(branchId),
				new RealtimeHub.Event(message.eventId().toString(), "soldout.changed", data));
	}

	private static UUID uuid(JsonNode payload, String field) {
		JsonNode value = payload.path(field);
		return (value.isMissingNode() || value.isNull()) ? null : UUID.fromString(value.asString());
	}

}
