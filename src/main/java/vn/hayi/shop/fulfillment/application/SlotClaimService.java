package vn.hayi.shop.fulfillment.application;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.fulfillment.api.OrderType;
import vn.hayi.shop.fulfillment.api.PickupSlot;
import vn.hayi.shop.fulfillment.api.SlotClaims;
import vn.hayi.shop.fulfillment.api.SlotQuery;
import vn.hayi.shop.fulfillment.api.SlotStatus;
import vn.hayi.shop.fulfillment.domain.BranchFulfillmentConfig;
import vn.hayi.shop.fulfillment.domain.FulfillmentErrorCode;
import vn.hayi.shop.fulfillment.domain.FulfillmentType;
import vn.hayi.shop.fulfillment.domain.SlotUsage;
import vn.hayi.shop.fulfillment.domain.TimeWindow;
import vn.hayi.shop.shared.error.DomainException;

/**
 * Claims a PICKUP slot for a new Order (Fulfillment §8.5, T1). The slot and its max come from the resolver, so a
 * claim follows exactly the slots customers are shown; the counter itself is changed by one conditional update.
 */
@Service
class SlotClaimService implements SlotClaims {

	private static final Set<SlotStatus> BOOKABLE = EnumSet.of(SlotStatus.AVAILABLE, SlotStatus.NEARLY_FULL);

	private final SlotResolver resolver;

	private final FulfillmentConfigStore configs;

	private final SlotUsage usage;

	private final Clock clock;

	SlotClaimService(SlotResolver resolver, FulfillmentConfigStore configs, SlotUsage usage, Clock clock) {
		this.resolver = resolver;
		this.configs = configs;
		this.usage = usage;
		this.clock = clock;
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public SlotClaim claim(UUID branchId, LocalDate date, LocalTime slotStart, int items, UUID orderId) {
		PickupSlot slot = this.resolver.resolve(new SlotQuery(branchId, date, 1, OrderType.INDIVIDUAL, items))
			.days()
			.getFirst()
			.slots()
			.stream()
			.filter(candidate -> candidate.start().equals(slotStart))
			.findFirst()
			.filter(candidate -> BOOKABLE.contains(candidate.status()))
			.orElseThrow(() -> full(branchId, date, slotStart));
		UUID claimId = this.usage
			.claim(branchId, FulfillmentType.PICKUP, date, new TimeWindow(slot.start(), slot.end()), items,
					slot.maxOrders(), slot.maxItems(), orderId, this.clock.instant())
			.orElseThrow(() -> full(branchId, date, slotStart));
		Integer cutoff = this.configs.find(branchId, FulfillmentType.PICKUP)
			.map(BranchFulfillmentConfig::settings)
			.map(settings -> settings.customerCancelCutoffMinutes())
			.orElse(null);
		return new SlotClaim(claimId, slot.end(), cutoff);
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean releaseForCancellation(UUID claimId, UUID orderId) {
		return this.usage.release(claimId, orderId, "CANCELLED", this.clock.instant());
	}

	private static DomainException full(UUID branchId, LocalDate date, LocalTime slotStart) {
		return new DomainException(FulfillmentErrorCode.SLOT_FULL,
				"Slot " + date + " " + slotStart + " at " + branchId + " cannot be claimed");
	}

}
