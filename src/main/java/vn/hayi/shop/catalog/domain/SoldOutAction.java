package vn.hayi.shop.catalog.domain;

/**
 * What Staff do in the Sold-out workspace (API 08 §3, Staff Ops §16.7, Decision F): the state each action puts its
 * target in. {@code SOLD_OUT_UNTIL} and {@code EXTEND} come with BE #217.
 */
public enum SoldOutAction {

	SOLD_OUT_NOW(AvailabilityState.SOLD_OUT), PAUSE(AvailabilityState.PAUSED), REOPEN_NOW(AvailabilityState.AVAILABLE);

	private final AvailabilityState state;

	SoldOutAction(AvailabilityState state) {
		this.state = state;
	}

	public AvailabilityState state() {
		return this.state;
	}

	/** A stop keeps its reason; reopening clears it. */
	String reasonFor(String reason) {
		return (this == REOPEN_NOW || reason == null || reason.isBlank()) ? null : reason.strip();
	}

}
