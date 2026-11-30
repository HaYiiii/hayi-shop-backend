package vn.hayi.shop.fulfillment.application;

import java.time.Instant;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.branch.api.BranchFulfillmentSummary;
import vn.hayi.shop.fulfillment.api.PickupSlots;
import vn.hayi.shop.fulfillment.api.SlotCalendar;
import vn.hayi.shop.fulfillment.api.SlotQuery;
import vn.hayi.shop.fulfillment.api.SlotStatus;
import vn.hayi.shop.fulfillment.domain.BranchFulfillmentConfig;
import vn.hayi.shop.fulfillment.domain.FulfillmentType;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * Answers Branch's {@link BranchFulfillmentSummary} port from the configs and the slot resolver (Decision N5, U4):
 * the earliest slot is the first {@code AVAILABLE}/{@code NEARLY_FULL} one with the resolver's default horizon.
 */
@Service
class FulfillmentSummaryForBranches implements BranchFulfillmentSummary {

	private static final Set<SlotStatus> BOOKABLE = EnumSet.of(SlotStatus.AVAILABLE, SlotStatus.NEARLY_FULL);

	private final FulfillmentConfigStore configs;

	private final PickupSlots slots;

	private final SlotResolver resolver;

	FulfillmentSummaryForBranches(FulfillmentConfigStore configs, PickupSlots slots, SlotResolver resolver) {
		this.configs = configs;
		this.slots = slots;
		this.resolver = resolver;
	}

	@Override
	@Transactional(readOnly = true)
	public List<String> fulfillmentTypes(UUID branchId) {
		return types(this.configs.find(branchId, FulfillmentType.PICKUP).orElse(null));
	}

	@Override
	@Transactional(readOnly = true)
	public Optional<Instant> earliestPickupAt(UUID branchId) {
		return earliest(this.slots.resolve(new SlotQuery(branchId, null, null, null, null)));
	}

	@Override
	@Transactional(readOnly = true)
	public Map<UUID, OrderingFacts> orderingFacts(Collection<UUID> branchIds) {
		Map<UUID, BranchFulfillmentConfig> configs = this.configs.findAll(branchIds, FulfillmentType.PICKUP);
		Map<UUID, SlotCalendar> calendars = this.resolver.defaultCalendars(branchIds, configs);
		Map<UUID, OrderingFacts> facts = new HashMap<>();
		for (UUID branchId : branchIds) {
			facts.put(branchId, new OrderingFacts(types(configs.get(branchId)),
					earliest(calendars.get(branchId)).orElse(null)));
		}
		return facts;
	}

	private static List<String> types(BranchFulfillmentConfig pickup) {
		return (pickup != null && pickup.settings().enabled()) ? List.of(FulfillmentType.PICKUP.name()) : List.of();
	}

	private static Optional<Instant> earliest(SlotCalendar calendar) {
		return calendar.days().stream()
			.flatMap(day -> day.slots().stream()
				.filter(slot -> BOOKABLE.contains(slot.status()))
				.map(slot -> BranchTime.toInstant(day.date(), slot.start(), BranchTime.DEFAULT_ZONE)))
			.findFirst();
	}

}
