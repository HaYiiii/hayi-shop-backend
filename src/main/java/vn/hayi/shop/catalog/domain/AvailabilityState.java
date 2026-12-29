package vn.hayi.shop.catalog.domain;

import java.time.Instant;

/** Whether something is sold at a Branch (Catalog §5.6, Decision F); there is no generic "available". */
public enum AvailabilityState {

	NOT_AVAILABLE, AVAILABLE, SOLD_OUT, PAUSED,

	/** Derived only, never stored: outside the Product's selling hours at the time asked (Decision AK). */
	OUTSIDE_SELLING_HOURS;

	/** The states only the Sold-out workspace sets (Decision W2). */
	public boolean isManualStop() {
		return this == SOLD_OUT || this == PAUSED;
	}

	/**
	 * This stored state as it holds for a pickup at {@code pickupAt} (Decision BN1): a {@code SOLD_OUT} with an end
	 * time blocks only pickups before {@code soldOutUntil}; from then on it is {@code AVAILABLE}. A {@code SOLD_OUT}
	 * without end time and {@code PAUSED} block every pickup. {@code pickupAt} {@code null} keeps the stored state
	 * (Staff views of "now").
	 */
	public AvailabilityState forPickupAt(Instant soldOutUntil, Instant pickupAt) {
		return (this == SOLD_OUT && soldOutUntil != null && pickupAt != null && !pickupAt.isBefore(soldOutUntil))
				? AVAILABLE : this;
	}

}
