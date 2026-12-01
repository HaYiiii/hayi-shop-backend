package vn.hayi.shop.order.domain;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.random.RandomGenerator;

/**
 * The public code of an Order (Order §7.1, ERD README O1): {@code HY} + {@code yyMMdd} + 5 random Crockford base32
 * characters. It shows no count of orders and no personal data; uniqueness is checked by the caller and enforced by
 * {@code uk_ord_order__order_code}.
 */
public final class OrderCode {

	/** Crockford base32: no I, L, O or U, so a code read aloud is not mistaken. */
	private static final char[] ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();

	private static final int RANDOM_LENGTH = 5;

	private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyMMdd");

	private OrderCode() {
	}

	/** @param placedOn the Branch-local date the Order is placed */
	public static String generate(LocalDate placedOn, RandomGenerator random) {
		StringBuilder code = new StringBuilder("HY").append(placedOn.format(DATE));
		for (int i = 0; i < RANDOM_LENGTH; i++) {
			code.append(ALPHABET[random.nextInt(ALPHABET.length)]);
		}
		return code.toString();
	}

}
