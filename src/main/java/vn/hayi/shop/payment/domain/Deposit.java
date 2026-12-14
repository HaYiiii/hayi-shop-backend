package vn.hayi.shop.payment.domain;

/**
 * The part to prepay with {@code PARTIAL_PREPAYMENT_REQUIRED} (Payment §9.6, ERD 09 {@code deposit_type/value}).
 * @param value {@code FIXED}: VND; {@code PERCENTAGE}: basis points, {@code 10000} = 100%
 */
public record Deposit(DepositType type, long value) {

	/** Highest {@code PERCENTAGE} value: the whole payable amount. */
	public static final long FULL_BASIS_POINTS = 10_000;

}
