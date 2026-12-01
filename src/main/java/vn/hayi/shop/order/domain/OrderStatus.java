package vn.hayi.shop.order.domain;

/** Order §7.4: the Order lifecycle; payment state lives in Payment, never here (§7.5). */
public enum OrderStatus {

	PENDING, CONFIRMED, PREPARING, READY, DELIVERING, COMPLETED, CANCELLED

}
