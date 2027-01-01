package vn.hayi.shop.promotion.domain;

import java.math.BigInteger;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import vn.hayi.shop.promotion.domain.PromotionConfig.BenefitType;
import vn.hayi.shop.promotion.domain.PromotionConfig.FulfillmentType;
import vn.hayi.shop.promotion.domain.PromotionConfig.OrderType;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingMode;
import vn.hayi.shop.promotion.domain.PromotionConfig.TimeWindow;

/**
 * Order-level discounts of a basket (Promotion §10.6–10.7, Cart & Pricing §6.6–6.7). Pure: the caller loads the
 * running Promotions and their usage.
 */
public final class PromotionCalculator {

	private PromotionCalculator() {
	}

	/** One item of the basket: its gross line total before any discount. */
	public record Line(UUID ref, long grossLineTotal) {
	}

	/** @param at when the order is for (the slot start), in the Branch's zone */
	public record Basket(UUID branchId, ZonedDateTime at, FulfillmentType fulfillmentType, OrderType orderType,
			List<Line> lines) {

		public Basket {
			lines = List.copyOf(lines);
		}

		public long grossSubtotal() {
			return this.lines.stream().mapToLong(Line::grossLineTotal).sum();
		}

	}

	/** A running ORDER Promotion that may apply; {@code viaCoupon} when the basket's coupon activates it. */
	public record Candidate(UUID promotionId, PromotionConfig config, boolean viaCoupon) {
	}

	public record Applied(Candidate candidate, long amount) {
	}

	/**
	 * @param skipped candidates that were eligible but could not combine with one applied before (stacking)
	 * @param allocation the order discount of each line, summing to the applied amounts
	 */
	public record Outcome(List<Applied> applied, List<Candidate> skipped, Map<UUID, Long> allocation) {

		public long total() {
			return this.applied.stream().mapToLong(Applied::amount).sum();
		}

	}

	/**
	 * Whether {@code config} lets {@code basket} have it: start and end, weekday and time window (the Branch's local
	 * time), Branch, fulfillment type, order type, and the minimum on the gross product subtotal before discounts.
	 * {@code firstOrderOnly} is the Order's to check when it consumes the usage (BE #262).
	 */
	public static boolean eligible(PromotionConfig config, Basket basket) {
		var at = basket.at().toInstant();
		if ((config.startsAt() != null && config.startsAt().isAfter(at))
				|| (config.endsAt() != null && !config.endsAt().isAfter(at))) {
			return false;
		}
		PromotionConfig.Eligibility rules = config.eligibility();
		if (!rules.weekdays().isEmpty() && !rules.weekdays().contains(basket.at().getDayOfWeek().getValue())) {
			return false;
		}
		LocalTime time = basket.at().toLocalTime();
		if (!rules.timeWindows().isEmpty() && rules.timeWindows().stream().noneMatch(window -> within(window, time))) {
			return false;
		}
		if (!rules.branchIds().isEmpty() && !rules.branchIds().contains(basket.branchId())) {
			return false;
		}
		if (!rules.fulfillmentTypes().isEmpty() && !rules.fulfillmentTypes().contains(basket.fulfillmentType())) {
			return false;
		}
		if (!rules.orderTypes().isEmpty() && !rules.orderTypes().contains(basket.orderType())) {
			return false;
		}
		return rules.minEligibleSubtotal() == null || basket.grossSubtotal() >= rules.minEligibleSubtotal();
	}

	private static boolean within(TimeWindow window, LocalTime time) {
		return !time.isBefore(window.start()) && time.isBefore(window.end());
	}

	/**
	 * Applies eligible candidates by priority (higher first, then id), each on what the ones before left, so the total
	 * never goes below 0. An {@code EXCLUSIVE} Promotion applies alone; a selective one only with the groups it names,
	 * both ways. A candidate whose discount would be 0 is not applied.
	 */
	public static Outcome apply(List<Candidate> candidates, Basket basket) {
		List<Candidate> ordered = new ArrayList<>(candidates);
		ordered.sort(Comparator.comparingInt((Candidate candidate) -> candidate.config().priority())
			.reversed()
			.thenComparing(Candidate::promotionId));
		long remaining = basket.grossSubtotal();
		List<Applied> applied = new ArrayList<>();
		List<Candidate> skipped = new ArrayList<>();
		for (Candidate candidate : ordered) {
			if (!applied.stream().allMatch(other -> combine(other.candidate().config(), candidate.config()))) {
				skipped.add(candidate);
				continue;
			}
			long amount = discount(candidate.config().benefit(), remaining);
			if (amount > 0) {
				applied.add(new Applied(candidate, amount));
				remaining -= amount;
			}
		}
		long total = applied.stream().mapToLong(Applied::amount).sum();
		return new Outcome(applied, skipped, allocate(total, basket.lines()));
	}

	private static boolean combine(PromotionConfig first, PromotionConfig second) {
		return accepts(first, second) && accepts(second, first);
	}

	private static boolean accepts(PromotionConfig own, PromotionConfig other) {
		return switch (own.stacking().mode()) {
			case EXCLUSIVE -> false;
			case STACKABLE -> other.stacking().mode() != StackingMode.EXCLUSIVE;
			case STACKABLE_WITH_SELECTED_GROUPS -> own.stacking().compatibleGroups().contains(other.stacking().group());
		};
	}

	/** Percent in basis points, floored to the đồng (Cart §6.7) and capped; never more than {@code base}. */
	static long discount(PromotionConfig.Benefit benefit, long base) {
		if (base <= 0) {
			return 0;
		}
		long amount = (benefit.type() == BenefitType.PERCENTAGE)
				? BigInteger.valueOf(base)
					.multiply(BigInteger.valueOf(benefit.value()))
					.divide(BigInteger.valueOf(PromotionConfig.MAX_PERCENTAGE))
					.longValueExact()
				: benefit.value();
		if (benefit.maxDiscountAmount() != null) {
			amount = Math.min(amount, benefit.maxDiscountAmount());
		}
		return Math.min(amount, base);
	}

	/**
	 * Splits {@code amount} over the lines in proportion to their gross totals, floored; the đồng left go one each to
	 * the lines with the largest remainders, the earlier line first on a tie (Cart §6.7: proportional, deterministic
	 * remainder). A line of 0 gets nothing.
	 */
	static Map<UUID, Long> allocate(long amount, List<Line> lines) {
		Map<UUID, Long> shares = new LinkedHashMap<>();
		lines.forEach(line -> shares.put(line.ref(), 0L));
		long total = lines.stream().mapToLong(Line::grossLineTotal).sum();
		if (amount <= 0 || total <= 0) {
			return shares;
		}
		BigInteger whole = BigInteger.valueOf(total);
		long given = 0;
		List<long[]> remainders = new ArrayList<>();
		for (int i = 0; i < lines.size(); i++) {
			BigInteger[] split = BigInteger.valueOf(amount)
				.multiply(BigInteger.valueOf(lines.get(i).grossLineTotal()))
				.divideAndRemainder(whole);
			long share = split[0].longValueExact();
			shares.put(lines.get(i).ref(), share);
			given += share;
			remainders.add(new long[] { split[1].longValueExact(), i });
		}
		remainders.sort(Comparator.comparingLong((long[] r) -> r[0]).reversed().thenComparingLong(r -> r[1]));
		// Fewer đồng are left than there are lines: each floor lost less than one.
		for (int k = 0; given < amount; k++) {
			shares.merge(lines.get((int) remainders.get(k)[1]).ref(), 1L, Long::sum);
			given++;
		}
		return shares;
	}

}
