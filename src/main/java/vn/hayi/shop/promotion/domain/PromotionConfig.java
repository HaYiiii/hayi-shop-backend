package vn.hayi.shop.promotion.domain;

import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.error.RuleViolationsException.Violation;

/**
 * Everything an admin configures on a Promotion (API 11 §2, Promotion §10.2–10.9), as one value: create takes it
 * whole, an edit builds the next one from the current. {@link #requireValid()} is the one place that decides what the
 * engine can run.
 */
public record PromotionConfig(String code, String name, String description, ActivationType activationType,
		int priority, Instant startsAt, Instant endsAt, Benefit benefit, Scope scope, Stacking stacking,
		Eligibility eligibility, Limits limits, CancellationUsagePolicy cancellationUsagePolicy,
		RiskPolicy riskPolicy) {

	/** Benefit types S11 runs; {@code FREE_DELIVERY} and {@code FIXED_DELIVERY_DISCOUNT} come with S19. */
	private static final Set<BenefitType> SUPPORTED_BENEFITS = EnumSet.of(BenefitType.PERCENTAGE,
			BenefitType.FIXED_AMOUNT);

	/** Scopes S11 runs (BE #261); the rest come with S19. */
	private static final Set<ScopeType> SUPPORTED_SCOPES = EnumSet.of(ScopeType.ORDER, ScopeType.PRODUCT,
			ScopeType.CATEGORY);

	/** {@code VARIANT} and {@code COLLECTION} targets come with S19. */
	private static final Set<TargetType> SUPPORTED_TARGETS = EnumSet.of(TargetType.PRODUCT, TargetType.CATEGORY);

	/** Basis points: 10000 = 100% (API 11 §2). */
	public static final long MAX_PERCENTAGE = 10_000;

	/**
	 * The largest VND amount a Promotion may name (1 billion), far above any order, so sums of amounts cannot
	 * overflow a {@code long}.
	 */
	public static final long MAX_AMOUNT = 1_000_000_000;

	/**
	 * The limits usage is held to, in the preview and when an Order consumes it: a {@code firstOrderOnly} Promotion
	 * is used at most once per Customer (BU7), so two first orders placed at once cannot both get it.
	 */
	public Limits usageLimits() {
		if (this.eligibility == null || !this.eligibility.firstOrderOnly()) {
			return this.limits;
		}
		Integer perCustomer = (this.limits.perCustomer() != null) ? Math.min(this.limits.perCustomer(), 1) : 1;
		return new Limits(this.limits.total(), perCustomer, this.limits.daily(), this.limits.perBranch());
	}

	public PromotionConfig {
		eligibility = (eligibility != null) ? eligibility : Eligibility.NONE;
		limits = (limits != null) ? limits : Limits.NONE;
		cancellationUsagePolicy = (cancellationUsagePolicy != null) ? cancellationUsagePolicy
				: CancellationUsagePolicy.RESTORE_USAGE;
		riskPolicy = (riskPolicy != null) ? riskPolicy : RiskPolicy.NONE;
	}

	public enum ActivationType {

		AUTOMATIC, COUPON

	}

	public enum BenefitType {

		PERCENTAGE, FIXED_AMOUNT, FREE_DELIVERY, FIXED_DELIVERY_DISCOUNT

	}

	public enum ScopeType {

		ORDER, PRODUCT, VARIANT, CATEGORY, COLLECTION, DELIVERY_FEE

	}

	public enum TargetType {

		PRODUCT, VARIANT, CATEGORY, COLLECTION

	}

	public enum StackingMode {

		EXCLUSIVE, STACKABLE, STACKABLE_WITH_SELECTED_GROUPS

	}

	public enum StackingGroup {

		PRODUCT_DISCOUNT, ORDER_DISCOUNT, DELIVERY_DISCOUNT, LOYALTY_REWARD

	}

	public enum FulfillmentType {

		PICKUP, DELIVERY

	}

	/** {@code GROUP} is an eligibility condition, not a scope (Promotion §10.5). */
	public enum OrderType {

		INDIVIDUAL, GROUP

	}

	public enum CancellationUsagePolicy {

		RESTORE_USAGE, KEEP_USAGE

	}

	public enum RiskPolicy {

		NONE, REQUIRE_VERIFICATION, REVIEW_REQUIRED

	}

	/** {@code value}: basis points for {@code PERCENTAGE}, VND otherwise. */
	public record Benefit(BenefitType type, long value, Long maxDiscountAmount) {
	}

	public record Target(TargetType type, UUID id, boolean excluded) {
	}

	public record Scope(ScopeType type, List<Target> targets) {

		/** Sorted, so the same targets always compare equal whatever order they were sent or stored in. */
		private static final Comparator<Target> ORDER = Comparator
			.comparing(Target::type, Comparator.nullsFirst(Comparator.naturalOrder()))
			.thenComparing(Target::id, Comparator.nullsFirst(Comparator.naturalOrder()))
			.thenComparing(Target::excluded);

		public Scope {
			targets = (targets != null) ? targets.stream().sorted(ORDER).toList() : List.of();
		}

	}

	public record Stacking(StackingMode mode, StackingGroup group, List<StackingGroup> compatibleGroups) {

		public Stacking {
			compatibleGroups = (compatibleGroups != null) ? List.copyOf(compatibleGroups) : List.of();
		}

	}

	/** A local time window in {@code Asia/Ho_Chi_Minh}, {@code start} inclusive, {@code end} exclusive. */
	public record TimeWindow(LocalTime start, LocalTime end) {
	}

	/**
	 * Empty lists do not restrict: {@code branchIds} empty = every Branch (API 11 §2). {@code weekdays} are ISO, 1 =
	 * Monday.
	 */
	public record Eligibility(List<UUID> branchIds, List<FulfillmentType> fulfillmentTypes,
			List<OrderType> orderTypes, List<Integer> weekdays, List<TimeWindow> timeWindows,
			Long minEligibleSubtotal, boolean firstOrderOnly) {

		public static final Eligibility NONE = new Eligibility(List.of(), List.of(), List.of(), List.of(), List.of(),
				null, false);

		public Eligibility {
			// A set: sorted and without repeats, so the same Branches always compare equal.
			branchIds = (branchIds != null) ? List.copyOf(new TreeSet<>(branchIds)) : List.of();
			// Sets as well: a repeat adds nothing, so it is dropped, keeping the order sent.
			fulfillmentTypes = distinct(fulfillmentTypes);
			orderTypes = distinct(orderTypes);
			weekdays = (weekdays != null) ? List.copyOf(new TreeSet<>(weekdays)) : List.of();
			timeWindows = (timeWindows != null) ? List.copyOf(timeWindows) : List.of();
		}

		private static <T> List<T> distinct(List<T> list) {
			return (list != null) ? List.copyOf(new LinkedHashSet<>(list)) : List.of();
		}

	}

	/** {@code null} = no limit. */
	public record Limits(Integer total, Integer perCustomer, Integer daily, Integer perBranch) {

		public static final Limits NONE = new Limits(null, null, null, null);

	}

	/** @throws RuleViolationsException {@code PROMOTION_INVALID_CONFIG} with every violation found */
	public void requireValid() {
		List<Violation> violations = new ArrayList<>();
		checkBenefit(violations);
		checkScope(violations);
		checkStacking(violations);
		checkEligibility(violations);
		checkLimits(violations);
		if (this.startsAt != null && this.endsAt != null && !this.endsAt.isAfter(this.startsAt)) {
			violations.add(new Violation("endsAt", "MUST_BE_AFTER_STARTS_AT"));
		}
		if (this.riskPolicy != RiskPolicy.NONE) {
			violations.add(new Violation("riskPolicy", "NOT_SUPPORTED"));
		}
		if (!violations.isEmpty()) {
			throw invalid(violations);
		}
	}

	static RuleViolationsException invalid(List<Violation> violations) {
		return new RuleViolationsException(PromotionErrorCode.PROMOTION_INVALID_CONFIG, violations);
	}

	private void checkBenefit(List<Violation> violations) {
		if (!SUPPORTED_BENEFITS.contains(this.benefit.type())) {
			violations.add(new Violation("benefit.type", "NOT_SUPPORTED"));
			return;
		}
		long max = (this.benefit.type() == BenefitType.PERCENTAGE) ? MAX_PERCENTAGE : MAX_AMOUNT;
		if (this.benefit.value() < 1 || this.benefit.value() > max) {
			violations.add(new Violation("benefit.value", "OUT_OF_RANGE"));
		}
		if (this.benefit.maxDiscountAmount() != null
				&& (this.benefit.maxDiscountAmount() < 1 || this.benefit.maxDiscountAmount() > MAX_AMOUNT)) {
			violations.add(new Violation("benefit.maxDiscountAmount", "OUT_OF_RANGE"));
		}
	}

	private void checkScope(List<Violation> violations) {
		if (!SUPPORTED_SCOPES.contains(this.scope.type())) {
			violations.add(new Violation("scope.type", "NOT_SUPPORTED"));
		}
		else if (this.scope.type() == ScopeType.ORDER && !this.scope.targets().isEmpty()) {
			violations.add(new Violation("scope.targets", "NOT_ALLOWED"));
		}
		else if (this.scope.type() != ScopeType.ORDER) {
			// PRODUCT / CATEGORY name what they take (Decision BU4): Products and Categories, included or left out.
			if (this.scope.targets().isEmpty()) {
				violations.add(new Violation("scope.targets", "NOT_BLANK"));
			}
			if (this.scope.targets().stream().anyMatch(target -> !SUPPORTED_TARGETS.contains(target.type()))) {
				violations.add(new Violation("scope.targets", "NOT_SUPPORTED"));
			}
			if (this.scope.targets().stream().map(target -> target.type() + ":" + target.id()).distinct().count()
					< this.scope.targets().size()) {
				violations.add(new Violation("scope.targets", "DUPLICATE"));
			}
		}
	}

	private void checkStacking(List<Violation> violations) {
		boolean selected = this.stacking.mode() == StackingMode.STACKABLE_WITH_SELECTED_GROUPS;
		if (selected && this.stacking.compatibleGroups().isEmpty()) {
			violations.add(new Violation("stacking.compatibleGroups", "NOT_BLANK"));
		}
		else if (!selected && !this.stacking.compatibleGroups().isEmpty()) {
			violations.add(new Violation("stacking.compatibleGroups", "NOT_ALLOWED"));
		}
	}

	private void checkEligibility(List<Violation> violations) {
		if (this.eligibility.weekdays().stream().anyMatch(day -> day < 1 || day > 7)) {
			violations.add(new Violation("eligibility.weekdays", "OUT_OF_RANGE"));
		}
		List<TimeWindow> windows = this.eligibility.timeWindows();
		for (int i = 0; i < windows.size(); i++) {
			if (!windows.get(i).end().isAfter(windows.get(i).start())) {
				violations.add(new Violation("eligibility.timeWindows[" + i + "].end", "MUST_BE_AFTER_START"));
			}
		}
		Long minimum = this.eligibility.minEligibleSubtotal();
		if (minimum != null && (minimum < 0 || minimum > MAX_AMOUNT)) {
			violations.add(new Violation("eligibility.minEligibleSubtotal", "OUT_OF_RANGE"));
		}
	}

	private void checkLimits(List<Violation> violations) {
		positive(violations, "limits.total", this.limits.total());
		positive(violations, "limits.perCustomer", this.limits.perCustomer());
		positive(violations, "limits.daily", this.limits.daily());
		// A Branch limit comes with S19 (IMPLEMENTATION-PLAN §3.12).
		if (this.limits.perBranch() != null) {
			violations.add(new Violation("limits.perBranch", "NOT_SUPPORTED"));
		}
	}

	private static void positive(List<Violation> violations, String field, Integer limit) {
		if (limit != null && limit < 1) {
			violations.add(new Violation(field, "OUT_OF_RANGE"));
		}
	}

}
