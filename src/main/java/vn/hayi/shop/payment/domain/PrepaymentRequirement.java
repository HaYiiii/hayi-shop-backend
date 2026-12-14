package vn.hayi.shop.payment.domain;

/** How much of an Order must be paid before it is confirmed or prepared (Payment §9.6). */
public enum PrepaymentRequirement {

	NOT_REQUIRED, FULL_PREPAYMENT_REQUIRED, PARTIAL_PREPAYMENT_REQUIRED

}
