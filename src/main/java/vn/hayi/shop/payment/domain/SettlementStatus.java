package vn.hayi.shop.payment.domain;

/** Payment §9.7, ERD 09 {@code settlement_status}. */
public enum SettlementStatus {

	UNPAID, PARTIALLY_PAID, PAID, PARTIALLY_REFUNDED, REFUNDED, CANCELLED

}
