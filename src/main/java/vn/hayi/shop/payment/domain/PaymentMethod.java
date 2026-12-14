package vn.hayi.shop.payment.domain;

/** Payment §9.5; a Branch configures {@code PAY_AT_STORE} and {@code MANUAL_QR_TRANSFER} (API 05 §3.5). */
public enum PaymentMethod {

	PAY_AT_STORE, COD, MANUAL_QR_TRANSFER

}
