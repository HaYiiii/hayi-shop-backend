package vn.hayi.shop.fulfillment.api;

import java.util.List;
import java.util.UUID;

/**
 * The PICKUP slots of one Branch over consecutive dates.
 * @param pickupEnabled {@code false} when the Branch has no PICKUP config or has it turned off: every day is then
 * closed, and checkout reports {@code FULFILLMENT_TYPE_NOT_AVAILABLE} rather than a closed date
 */
public record SlotCalendar(UUID branchId, List<SlotDay> days, boolean pickupEnabled) {

	public SlotCalendar {
		days = List.copyOf(days);
	}

	/** A calendar of a Branch with PICKUP turned on. */
	public SlotCalendar(UUID branchId, List<SlotDay> days) {
		this(branchId, days, true);
	}

}
