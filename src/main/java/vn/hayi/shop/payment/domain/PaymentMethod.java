package vn.hayi.shop.payment.domain;

/** Payment §9.2; S5 only opens {@code PAY_AT_STORE}. */
public enum PaymentMethod {

	PAY_AT_STORE, COD, MANUAL_QR_TRANSFER

}
