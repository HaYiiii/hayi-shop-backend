package vn.hayi.shop.promotion.domain;

import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import vn.hayi.shop.promotion.domain.PromotionConfig.Benefit;
import vn.hayi.shop.promotion.domain.PromotionConfig.BenefitType;
import vn.hayi.shop.promotion.domain.PromotionConfig.FulfillmentType;
import vn.hayi.shop.promotion.domain.PromotionConfig.OrderType;
import vn.hayi.shop.promotion.domain.PromotionConfig.ScopeType;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingMode;
import vn.hayi.shop.promotion.domain.PromotionConfig.Target;
import vn.hayi.shop.promotion.domain.PromotionConfig.TargetType;
import vn.hayi.shop.promotion.domain.PromotionConfig.TimeWindow;

/**
 * Product and order discounts of a basket (Promotion §10.5–10.8, Cart & Pricing §6.6–6.7, Decision BU). Pure: the
 * caller loads the running Promotions, their usage and each Product's Categories.
 */
public final class PromotionCalculator {

	/** Up to this many candidates every compatible set is tried; beyond, they are chosen by priority (BU2). */
	static final int EXHAUSTIVE_LIMIT = 12;

	private PromotionCalculator() {
	}

	/**
	 * One item of the basket.
	 * @param categoryIds its Product's primary Category and that Category's parent (BU4)
	 * @param unitPrice the price of one, options included
	 */
	public record Line(UUID ref, UUID productId, Set<UUID> categoryIds, int quantity, long unitPrice,
			long grossLineTotal) {

		public Line {
			categoryIds = (categoryIds != null) ? Set.copyOf(categoryIds) : Set.of();
		}

	}

	/**
	 * @param orderedAt when the order is placed, in the Branch's zone
	 * @param slotAt when it is picked up (the slot start), in the Branch's zone; prices only, no time rule uses it
	 * @param firstOrder whether the Customer has no Order but {@code CANCELLED} ones (BU7)
	 */
	public record Basket(UUID branchId, ZonedDateTime orderedAt, ZonedDateTime slotAt,
			FulfillmentType fulfillmentType, OrderType orderType, List<Line> lines, boolean firstOrder) {

		public Basket {
			lines = List.copyOf(lines);
		}

		/** A first order. */
		public Basket(UUID branchId, ZonedDateTime orderedAt, ZonedDateTime slotAt, FulfillmentType fulfillmentType,
				OrderType orderType, List<Line> lines) {
			this(branchId, orderedAt, slotAt, fulfillmentType, orderType, lines, true);
		}

		public long grossSubtotal() {
			return this.lines.stream().mapToLong(Line::grossLineTotal).sum();
		}

	}

	/** A running Promotion that may apply; {@code viaCoupon} when the basket's coupon activates it. */
	public record Candidate(UUID promotionId, PromotionConfig config, boolean viaCoupon) {

		ScopeType scope() {
			return this.config.scope().type();
		}

	}

	/** @param lines what it takes off each line it touches (for the Order's allocation, ERD 07) */
	public record Applied(Candidate candidate, long amount, Map<UUID, Long> lines) {

		public Applied {
			lines = Map.copyOf(lines);
		}

	}

	/**
	 * @param applied in the order they applied: product discounts first, then order discounts (§10.7)
	 * @param skipped candidates that were eligible but are not in the set chosen (stacking, or nothing left to take)
	 * @param productDiscounts each line's product discounts
	 * @param orderDiscounts each line's share of the order discounts, on what its product discounts left (BU6)
	 */
	public record Outcome(List<Applied> applied, List<Candidate> skipped, Map<UUID, Long> productDiscounts,
			Map<UUID, Long> orderDiscounts) {

		public long total() {
			return this.applied.stream().mapToLong(Applied::amount).sum();
		}

		public long productTotal() {
			return this.productDiscounts.values().stream().mapToLong(Long::longValue).sum();
		}

		public long orderTotal() {
			return this.orderDiscounts.values().stream().mapToLong(Long::longValue).sum();
		}

	}

	// --- eligibility ----------------------------------------------------------------------------------------------

	/**
	 * Whether {@code config} lets {@code basket} have it: its time (see {@link #inTime}), Branch, fulfillment type,
	 * order type, at least one line it takes for a product scope, and the minimum on the gross before discounts of the
	 * lines it takes, or of the whole basket for ORDER scope (BU5), and {@code firstOrderOnly} (BU7).
	 */
	public static boolean eligible(PromotionConfig config, Basket basket) {
		if (!inTime(config, basket)) {
			return false;
		}
		PromotionConfig.Eligibility rules = config.eligibility();
		if (rules.firstOrderOnly() && !basket.firstOrder()) {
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
		long basis = basket.lines()
			.stream()
			.filter(line -> takes(config, line))
			.mapToLong(Line::grossLineTotal)
			.sum();
		if (config.scope().type() != ScopeType.ORDER && basis == 0) {
			return false;
		}
		return rules.minEligibleSubtotal() == null || basis >= rules.minEligibleSubtotal();
	}

	/**
	 * The one place time is checked (Decision BU1): {@code startsAt} / {@code endsAt}, weekdays and time windows all
	 * against when the order is placed, in the Branch's local time; the slot never changes the discount.
	 */
	static boolean inTime(PromotionConfig config, Basket basket) {
		Instant ordered = basket.orderedAt().toInstant();
		if ((config.startsAt() != null && config.startsAt().isAfter(ordered))
				|| (config.endsAt() != null && !config.endsAt().isAfter(ordered))) {
			return false;
		}
		PromotionConfig.Eligibility rules = config.eligibility();
		ZonedDateTime placed = basket.orderedAt();
		if (!rules.weekdays().isEmpty() && !rules.weekdays().contains(placed.getDayOfWeek().getValue())) {
			return false;
		}
		LocalTime time = placed.toLocalTime();
		return rules.timeWindows().isEmpty() || rules.timeWindows().stream().anyMatch(window -> within(window, time));
	}

	private static boolean within(TimeWindow window, LocalTime time) {
		return !time.isBefore(window.start()) && time.isBefore(window.end());
	}

	/**
	 * Whether a Promotion takes {@code line}: ORDER scope takes every line; a product scope takes a line that one of
	 * its targets names (the Product, or one of its Categories) and no excluded target names. Only excluded targets →
	 * every other line (BU4).
	 */
	static boolean takes(PromotionConfig config, Line line) {
		if (config.scope().type() == ScopeType.ORDER) {
			return true;
		}
		List<Target> targets = config.scope().targets();
		if (targets.stream().anyMatch(target -> target.excluded() && names(target, line))) {
			return false;
		}
		List<Target> included = targets.stream().filter(target -> !target.excluded()).toList();
		return included.isEmpty() || included.stream().anyMatch(target -> names(target, line));
	}

	private static boolean names(Target target, Line line) {
		return (target.type() == TargetType.PRODUCT && target.id().equals(line.productId()))
				|| (target.type() == TargetType.CATEGORY && line.categoryIds().contains(target.id()));
	}

	// --- choosing the set -----------------------------------------------------------------------------------------

	/**
	 * Applies the best set of eligible candidates (Decision BU2): among the sets whose members may all combine, the
	 * one that takes the most off; on a tie, the set whose highest priority is higher, then the one with the smaller
	 * ids. Up to {@link #EXHAUSTIVE_LIMIT} candidates every such set is tried; beyond, they are taken by priority
	 * (higher first, then id), each one that may combine with those taken before.
	 */
	public static Outcome apply(List<Candidate> candidates, Basket basket) {
		List<Candidate> ordered = new ArrayList<>(candidates);
		ordered.sort(BY_PRIORITY);
		Outcome best = evaluate(List.of(), basket);
		if (ordered.size() <= EXHAUSTIVE_LIMIT) {
			int n = ordered.size();
			boolean[][] combine = new boolean[n][n];
			for (int i = 0; i < n; i++) {
				for (int j = i + 1; j < n; j++) {
					combine[i][j] = combine(ordered.get(i).config(), ordered.get(j).config());
				}
			}
			for (int mask = 1; mask < (1 << n); mask++) {
				if (!compatible(mask, combine, n)) {
					continue;
				}
				List<Candidate> set = new ArrayList<>();
				for (int i = 0; i < n; i++) {
					if ((mask & (1 << i)) != 0) {
						set.add(ordered.get(i));
					}
				}
				Outcome outcome = evaluate(set, basket);
				if (better(outcome, best)) {
					best = outcome;
				}
			}
		}
		else {
			List<Candidate> taken = new ArrayList<>();
			for (Candidate candidate : ordered) {
				if (taken.stream().allMatch(other -> combine(other.config(), candidate.config()))) {
					List<Candidate> with = new ArrayList<>(taken);
					with.add(candidate);
					// One that takes nothing here does not block the ones after it.
					if (evaluate(with, basket).total() > evaluate(taken, basket).total()) {
						taken = with;
					}
				}
			}
			best = evaluate(taken, basket);
		}
		List<Candidate> used = best.applied().stream().map(Applied::candidate).toList();
		List<Candidate> skipped = ordered.stream().filter(candidate -> !used.contains(candidate)).toList();
		return new Outcome(best.applied(), skipped, best.productDiscounts(), best.orderDiscounts());
	}

	private static final Comparator<Candidate> BY_PRIORITY = Comparator
		.comparingInt((Candidate candidate) -> candidate.config().priority())
		.reversed()
		.thenComparing(Candidate::promotionId);

	private static boolean compatible(int mask, boolean[][] combine, int n) {
		for (int i = 0; i < n; i++) {
			if ((mask & (1 << i)) == 0) {
				continue;
			}
			for (int j = i + 1; j < n; j++) {
				if ((mask & (1 << j)) != 0 && !combine[i][j]) {
					return false;
				}
			}
		}
		return true;
	}

	/** More off; then a higher best priority; then the smaller ids, compared in order (BU2). */
	private static boolean better(Outcome candidate, Outcome best) {
		if (candidate.total() != best.total()) {
			return candidate.total() > best.total();
		}
		int priority = Integer.compare(highestPriority(candidate), highestPriority(best));
		if (priority != 0) {
			return priority > 0;
		}
		List<UUID> mine = ids(candidate);
		List<UUID> theirs = ids(best);
		for (int i = 0; i < Math.min(mine.size(), theirs.size()); i++) {
			int compared = mine.get(i).compareTo(theirs.get(i));
			if (compared != 0) {
				return compared < 0;
			}
		}
		return mine.size() < theirs.size();
	}

	private static int highestPriority(Outcome outcome) {
		return outcome.applied().stream().mapToInt(one -> one.candidate().config().priority()).max()
			.orElse(Integer.MIN_VALUE);
	}

	private static List<UUID> ids(Outcome outcome) {
		return outcome.applied().stream().map(one -> one.candidate().promotionId()).sorted().toList();
	}

	static boolean combine(PromotionConfig first, PromotionConfig second) {
		return accepts(first, second) && accepts(second, first);
	}

	private static boolean accepts(PromotionConfig own, PromotionConfig other) {
		return switch (own.stacking().mode()) {
			case EXCLUSIVE -> false;
			case STACKABLE -> other.stacking().mode() != StackingMode.EXCLUSIVE;
			case STACKABLE_WITH_SELECTED_GROUPS -> own.stacking().compatibleGroups().contains(other.stacking().group());
		};
	}

	// --- amounts --------------------------------------------------------------------------------------------------

	/**
	 * The discounts of one set (§10.7, BU6): product discounts first, each on what the ones before left of each line;
	 * then order discounts, each on what is left of the basket, split over the lines by what is left of each. Within
	 * each kind, higher priority first, then id. A member that takes nothing is not applied.
	 */
	static Outcome evaluate(List<Candidate> set, Basket basket) {
		List<Candidate> ordered = new ArrayList<>(set);
		ordered.sort(BY_PRIORITY);
		Map<UUID, Long> left = new LinkedHashMap<>();
		Map<UUID, Long> productDiscounts = new LinkedHashMap<>();
		basket.lines().forEach(line -> {
			left.put(line.ref(), line.grossLineTotal());
			productDiscounts.put(line.ref(), 0L);
		});
		List<Applied> applied = new ArrayList<>();
		for (Candidate candidate : ordered) {
			if (candidate.scope() == ScopeType.ORDER) {
				continue;
			}
			Map<UUID, Long> amounts = productAmounts(candidate.config(), basket, left);
			long amount = amounts.values().stream().mapToLong(Long::longValue).sum();
			if (amount > 0) {
				applied.add(new Applied(candidate, amount, amounts));
				amounts.forEach((ref, one) -> {
					left.merge(ref, -one, Long::sum);
					productDiscounts.merge(ref, one, Long::sum);
				});
			}
		}
		long remaining = left.values().stream().mapToLong(Long::longValue).sum();
		Map<UUID, Long> orderDiscounts = new LinkedHashMap<>();
		basket.lines().forEach(line -> orderDiscounts.put(line.ref(), 0L));
		for (Candidate candidate : ordered) {
			if (candidate.scope() != ScopeType.ORDER) {
				continue;
			}
			long amount = discount(candidate.config().benefit(), remaining);
			if (amount > 0) {
				// Each order discount is split over what the lines have left after the ones before it.
				Map<UUID, Long> shares = allocate(amount, left);
				applied.add(new Applied(candidate, amount, shares));
				shares.forEach((ref, one) -> {
					left.merge(ref, -one, Long::sum);
					orderDiscounts.merge(ref, one, Long::sum);
				});
				remaining -= amount;
			}
		}
		return new Outcome(List.copyOf(applied), List.of(), productDiscounts, orderDiscounts);
	}

	/**
	 * A product Promotion's amount on each line it takes (BU3): a percentage of what is left of the line, floored; a
	 * fixed amount off each unit, at most the unit's price and never more than is left of the line. Its
	 * {@code maxDiscountAmount} caps the total, split over the lines in proportion to their amounts.
	 */
	private static Map<UUID, Long> productAmounts(PromotionConfig config, Basket basket, Map<UUID, Long> left) {
		Benefit benefit = config.benefit();
		Map<UUID, Long> amounts = new LinkedHashMap<>();
		for (Line line : basket.lines()) {
			long base = left.get(line.ref());
			if (!takes(config, line) || base <= 0) {
				continue;
			}
			long amount = (benefit.type() == BenefitType.PERCENTAGE) ? percent(base, benefit.value())
					: Math.min(Math.multiplyExact(Math.min(benefit.value(), line.unitPrice()), line.quantity()), base);
			amounts.put(line.ref(), amount);
		}
		long total = amounts.values().stream().mapToLong(Long::longValue).sum();
		if (benefit.maxDiscountAmount() != null && total > benefit.maxDiscountAmount()) {
			return allocate(benefit.maxDiscountAmount(), amounts);
		}
		return amounts;
	}

	/** An order discount on {@code base}: a percentage floored to the đồng (Cart §6.7), capped; never more than it. */
	static long discount(Benefit benefit, long base) {
		if (base <= 0) {
			return 0;
		}
		long amount = (benefit.type() == BenefitType.PERCENTAGE) ? percent(base, benefit.value()) : benefit.value();
		if (benefit.maxDiscountAmount() != null) {
			amount = Math.min(amount, benefit.maxDiscountAmount());
		}
		return Math.min(amount, base);
	}

	/** Basis points, floored. */
	private static long percent(long base, long basisPoints) {
		return BigInteger.valueOf(base)
			.multiply(BigInteger.valueOf(basisPoints))
			.divide(BigInteger.valueOf(PromotionConfig.MAX_PERCENTAGE))
			.longValueExact();
	}

	/**
	 * Splits {@code amount} over {@code weights} in proportion, floored; the đồng left go one each to the largest
	 * remainders, the earlier entry first on a tie (Cart §6.7: proportional, deterministic remainder). A weight of 0
	 * gets nothing.
	 */
	static Map<UUID, Long> allocate(long amount, Map<UUID, Long> weights) {
		Map<UUID, Long> shares = new LinkedHashMap<>();
		weights.keySet().forEach(ref -> shares.put(ref, 0L));
		long total = weights.values().stream().mapToLong(Long::longValue).sum();
		if (amount <= 0 || total <= 0) {
			return shares;
		}
		BigInteger whole = BigInteger.valueOf(total);
		List<UUID> refs = new ArrayList<>(weights.keySet());
		long given = 0;
		List<long[]> remainders = new ArrayList<>();
		for (int i = 0; i < refs.size(); i++) {
			BigInteger[] split = BigInteger.valueOf(amount)
				.multiply(BigInteger.valueOf(weights.get(refs.get(i))))
				.divideAndRemainder(whole);
			long share = split[0].longValueExact();
			shares.put(refs.get(i), share);
			given += share;
			remainders.add(new long[] { split[1].longValueExact(), i });
		}
		remainders.sort(Comparator.comparingLong((long[] r) -> r[0]).reversed().thenComparingLong(r -> r[1]));
		// Fewer đồng are left than there are entries: each floor lost less than one.
		for (int k = 0; given < amount; k++) {
			shares.merge(refs.get((int) remainders.get(k)[1]), 1L, Long::sum);
			given++;
		}
		return shares;
	}

}
