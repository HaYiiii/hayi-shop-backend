package vn.hayi.shop.catalog.domain;

/**
 * What Staff do in the Sold-out workspace (API 08 §3, Staff Ops §16.7, Decision F): the state each action puts its
 * target in. {@code SOLD_OUT_UNTIL} stops until a time the reopen job ends it; {@code EXTEND} moves that time (BE #217).
 */
public enum SoldOutAction {

	SOLD_OUT_NOW(AvailabilityState.SOLD_OUT), SOLD_OUT_UNTIL(AvailabilityState.SOLD_OUT),
	EXTEND(AvailabilityState.SOLD_OUT), PAUSE(AvailabilityState.PAUSED), REOPEN_NOW(AvailabilityState.AVAILABLE);

	private final AvailabilityState state;

	SoldOutAction(AvailabilityState state) {
		this.state = state;
	}

	public AvailabilityState state() {
		return this.state;
	}

	/** Whether the action takes an end time. */
	public boolean timed() {
		return this == SOLD_OUT_UNTIL || this == EXTEND;
	}

	/** A stop keeps its reason; reopening clears it. */
	String reasonFor(String reason) {
		return (this == REOPEN_NOW || reason == null || reason.isBlank()) ? null : reason.strip();
	}

}
