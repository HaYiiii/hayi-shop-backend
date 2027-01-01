package vn.hayi.shop.promotion.domain;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.random.RandomGenerator;

/**
 * Random coupon codes: {@code prefix} + {@code length} characters from an alphabet without look-alikes (no
 * {@code 0 O 1 I L}), so a code read aloud or from a print is typed right.
 */
public final class CouponCodeGenerator {

	public static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";

	/** Rounds of redrawing codes already taken; with at least 6 random characters one round is almost always enough. */
	private static final int MAX_ROUNDS = 20;

	private final RandomGenerator random;

	public CouponCodeGenerator(RandomGenerator random) {
		this.random = random;
	}

	/**
	 * Exactly {@code count} distinct codes, none of which {@code taken} reports. {@code taken} gets one batch at a
	 * time and returns the codes of it that already exist, so the caller can check a batch in one query.
	 */
	public Set<String> generate(int count, String prefix, int length, UnaryOperator<Set<String>> taken) {
		String start = CouponCode.normalize(prefix);
		Set<String> codes = new LinkedHashSet<>();
		for (int round = 0; round < MAX_ROUNDS && codes.size() < count; round++) {
			Set<String> batch = new LinkedHashSet<>();
			while (codes.size() + batch.size() < count) {
				String code = start + randomPart(length);
				if (!codes.contains(code)) {
					batch.add(code);
				}
			}
			batch.removeAll(taken.apply(batch));
			codes.addAll(batch);
		}
		if (codes.size() < count) {
			throw new IllegalStateException("Could not draw " + count + " free codes with prefix " + start);
		}
		return codes;
	}

	private String randomPart(int length) {
		StringBuilder part = new StringBuilder(length);
		for (int i = 0; i < length; i++) {
			part.append(ALPHABET.charAt(this.random.nextInt(ALPHABET.length())));
		}
		return part.toString();
	}

}
