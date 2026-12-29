package vn.hayi.shop.catalog.domain;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

import vn.hayi.shop.shared.error.DomainException;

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
	 * After {@code action}: the new state and hold (AD5), the end time ({@code until} for {@code SOLD_OUT_UNTIL} /
	 * {@code EXTEND}, none otherwise) and reason ({@code EXTEND} without one keeps it); the stock-shortage signal is
	 * Inventory's and stays. Returns {@code this} when nothing would change, so callers write nothing.
	 * @throws DomainException {@code SOLD_OUT_UNTIL_IN_PAST} when {@code until} is not after {@code now};
	 * {@code SOLD_OUT_TARGET_INVALID} for {@code EXTEND} of a target not sold out until a time
	 */
	SoldOutState after(SoldOutAction action, String reason, Instant until, UUID actorUserId, Instant now) {
		if (action.timed() && !until.isAfter(now)) {
			throw new DomainException(CatalogErrorCode.SOLD_OUT_UNTIL_IN_PAST, "Until " + until + " is not after " + now);
		}
		if (action == SoldOutAction.EXTEND && !soldOutUntilATime()) {
			throw new DomainException(CatalogErrorCode.SOLD_OUT_TARGET_INVALID,
					"EXTEND needs a target sold out until a time, not " + this.state + " / " + this.heldState);
		}
		ListingAvailability next = new ListingAvailability(this.state, this.heldState).mark(action.state());
		String why = (action == SoldOutAction.EXTEND && action.reasonFor(reason) == null) ? this.reason
				: action.reasonFor(reason);
		Instant end = action.timed() ? until : null;
		if (next.state() == this.state && next.held() == this.heldState && Objects.equals(end, this.soldOutUntil)
				&& Objects.equals(why, this.reason)) {
			return this;
		}
		return new SoldOutState(next.state(), next.held(), end, why, this.stockShortageSince, now, actorUserId);
	}

	/**
	 * When a timed stop has ended by {@code now}: on sale again, or, off sale, no longer held (AD5), without reason or
	 * end time; changed by the job (no user). Otherwise {@code this}.
	 */
	public SoldOutState expired(Instant now) {
		if (this.soldOutUntil == null || this.soldOutUntil.isAfter(now)) {
			return this;
		}
		boolean offSale = this.state == AvailabilityState.NOT_AVAILABLE;
		return new SoldOutState(offSale ? AvailabilityState.NOT_AVAILABLE : AvailabilityState.AVAILABLE, null, null,
				null, this.stockShortageSince, now, null);
	}

	/** Sold out (or holding sold out while off sale) with an end time. */
	private boolean soldOutUntilATime() {
		return this.soldOutUntil != null
				&& (this.state == AvailabilityState.SOLD_OUT || this.heldState == AvailabilityState.SOLD_OUT);
	}

}
