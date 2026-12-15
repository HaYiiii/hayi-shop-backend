package vn.hayi.shop.payment.domain;

/** Lifecycle of a PaymentTransaction (Payment §9.4). */
public enum TransactionStatus {

	CREATED, PENDING, CUSTOMER_REPORTED, PROCESSING, SUCCEEDED, FAILED, EXPIRED, CANCELLED, REVERSED

}
