package vn.hayi.shop.payment.domain;

/** The lifecycle of a Refund (Payment §9.9). Only {@code COMPLETED} adds to the Payment's refunded amount. */
public enum RefundStatus {

	REQUESTED, APPROVED, PROCESSING, COMPLETED, FAILED, CANCELLED;

	/** Still on its way: its amount is promised and not refundable again (API 05 §3.4). */
	public boolean isOpen() {
		return this == REQUESTED || this == APPROVED || this == PROCESSING;
	}

}
