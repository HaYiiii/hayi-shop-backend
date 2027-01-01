package vn.hayi.shop.promotion.application;

import java.time.Instant;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import vn.hayi.shop.promotion.domain.PromotionConfig;

/**
 * A Promotion's config as the web layer sends and reads it (API 11 §2): {@link PromotionConfig} with its enums as
 * their names, which must be valid API enum values. {@code null} nested objects and policies take the defaults.
 */
public record PromotionSettings(String code, String name, String description, String activationType, int priority,
		Instant startsAt, Instant endsAt, Benefit benefit, Scope scope, Stacking stacking, Eligibility eligibility,
		Limits limits, String cancellationUsagePolicy, String riskPolicy) {

	public record Benefit(String type, long value, Long maxDiscountAmount) {
	}

	public record Target(String type, UUID id, boolean excluded) {
	}

	public record Scope(String type, List<Target> targets) {
	}

	public record Stacking(String mode, String group, List<String> compatibleGroups) {
	}

	public record TimeWindow(LocalTime start, LocalTime end) {
	}

	public record Eligibility(List<UUID> branchIds, List<String> fulfillmentTypes, List<String> orderTypes,
			List<Integer> weekdays, List<TimeWindow> timeWindows, Long minEligibleSubtotal, boolean firstOrderOnly) {
	}

	public record Limits(Integer total, Integer perCustomer, Integer daily, Integer perBranch) {
	}

	PromotionConfig toConfig() {
		return new PromotionConfig(this.code, this.name, this.description,
				PromotionConfig.ActivationType.valueOf(this.activationType), this.priority, this.startsAt, this.endsAt,
				new PromotionConfig.Benefit(PromotionConfig.BenefitType.valueOf(this.benefit.type()),
						this.benefit.value(), this.benefit.maxDiscountAmount()),
				new PromotionConfig.Scope(PromotionConfig.ScopeType.valueOf(this.scope.type()),
						map(this.scope.targets(),
								target -> new PromotionConfig.Target(
										PromotionConfig.TargetType.valueOf(target.type()), target.id(),
										target.excluded()))),
				new PromotionConfig.Stacking(PromotionConfig.StackingMode.valueOf(this.stacking.mode()),
						PromotionConfig.StackingGroup.valueOf(this.stacking.group()),
						map(this.stacking.compatibleGroups(), PromotionConfig.StackingGroup::valueOf)),
				(this.eligibility != null) ? new PromotionConfig.Eligibility(this.eligibility.branchIds(),
						map(this.eligibility.fulfillmentTypes(), PromotionConfig.FulfillmentType::valueOf),
						map(this.eligibility.orderTypes(), PromotionConfig.OrderType::valueOf),
						this.eligibility.weekdays(),
						map(this.eligibility.timeWindows(),
								window -> new PromotionConfig.TimeWindow(window.start(), window.end())),
						this.eligibility.minEligibleSubtotal(), this.eligibility.firstOrderOnly()) : null,
				(this.limits != null) ? new PromotionConfig.Limits(this.limits.total(), this.limits.perCustomer(),
						this.limits.daily(), this.limits.perBranch()) : null,
				(this.cancellationUsagePolicy != null)
						? PromotionConfig.CancellationUsagePolicy.valueOf(this.cancellationUsagePolicy) : null,
				(this.riskPolicy != null) ? PromotionConfig.RiskPolicy.valueOf(this.riskPolicy) : null);
	}

	static PromotionSettings of(PromotionConfig config) {
		PromotionConfig.Eligibility eligibility = config.eligibility();
		PromotionConfig.Limits limits = config.limits();
		return new PromotionSettings(config.code(), config.name(), config.description(),
				config.activationType().name(), config.priority(), config.startsAt(), config.endsAt(),
				new Benefit(config.benefit().type().name(), config.benefit().value(),
						config.benefit().maxDiscountAmount()),
				new Scope(config.scope().type().name(),
						map(config.scope().targets(),
								target -> new Target(target.type().name(), target.id(), target.excluded()))),
				new Stacking(config.stacking().mode().name(), config.stacking().group().name(),
						map(config.stacking().compatibleGroups(), Enum::name)),
				new Eligibility(eligibility.branchIds(), map(eligibility.fulfillmentTypes(), Enum::name),
						map(eligibility.orderTypes(), Enum::name), eligibility.weekdays(),
						map(eligibility.timeWindows(), window -> new TimeWindow(window.start(), window.end())),
						eligibility.minEligibleSubtotal(), eligibility.firstOrderOnly()),
				new Limits(limits.total(), limits.perCustomer(), limits.daily(), limits.perBranch()),
				config.cancellationUsagePolicy().name(), config.riskPolicy().name());
	}

	private static <T, R> List<R> map(List<T> list, Function<T, R> mapper) {
		return (list != null) ? list.stream().map(mapper).toList() : List.of();
	}

}
