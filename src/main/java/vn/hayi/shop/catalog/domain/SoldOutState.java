package vn.hayi.shop.catalog.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The sold-out side of a Product, Variant or option at a Branch (Decision F, AD5, ERD 05): its state, the state it
 * holds while off sale, when a timed stop ends, why, the Inventory stock-shortage signal and who changed it last.
 */
public record SoldOutState(AvailabilityState state, AvailabilityState heldState, Instant soldOutUntil, String reason,
		Instant stockShortageSince, Instant changedAt, UUID changedByUserId) {

	/** No row at the Branch yet: on sale, as inherited. */
	public static final SoldOutState INHERITED = new SoldOutState(AvailabilityState.AVAILABLE, null, null, null, null, null,
			null);

	/**
	 * After {@code action}: the new state and hold (AD5), no end time, the action's reason; the stock-shortage signal
	 * is Inventory's and stays. Returns {@code this} when nothing would change, so callers write nothing.
	 */
	SoldOutState after(SoldOutAction action, String reason, UUID actorUserId, Instant now) {
		ListingAvailability next = new ListingAvailability(this.state, this.heldState).mark(action.state());
		String why = action.reasonFor(reason);
		if (next.state() == this.state && next.held() == this.heldState && this.soldOutUntil == null
				&& Objects.equals(why, this.reason)) {
			return this;
		}
		return new SoldOutState(next.state(), next.held(), null, why, this.stockShortageSince, now, actorUserId);
	}

}
