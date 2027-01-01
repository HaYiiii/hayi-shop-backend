package vn.hayi.shop.promotion.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import vn.hayi.shop.promotion.domain.PromotionCalculator.Basket;
import vn.hayi.shop.promotion.domain.PromotionCalculator.Candidate;
import vn.hayi.shop.promotion.domain.PromotionCalculator.Line;
import vn.hayi.shop.promotion.domain.PromotionCalculator.Outcome;
import vn.hayi.shop.promotion.domain.PromotionConfig.ActivationType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Benefit;
import vn.hayi.shop.promotion.domain.PromotionConfig.BenefitType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Eligibility;
import vn.hayi.shop.promotion.domain.PromotionConfig.FulfillmentType;
import vn.hayi.shop.promotion.domain.PromotionConfig.OrderType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Scope;
import vn.hayi.shop.promotion.domain.PromotionConfig.ScopeType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Stacking;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingGroup;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingMode;
import vn.hayi.shop.promotion.domain.PromotionConfig.TimeWindow;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.shared.time.BranchTime;

/** The order-level Promotion engine (Promotion §10.4–10.7, Cart & Pricing §6.7): amounts, stacking, allocation. */
class PromotionCalculatorTest {

	private static final UUID BRANCH = UuidV7.generate();

	/** A Friday, 09:30 in the Branch's zone. */
	private static final ZonedDateTime AT = ZonedDateTime.of(2027, 1, 8, 9, 30, 0, 0, BranchTime.DEFAULT_ZONE);

	private final UUID first = UuidV7.generate();

	private final UUID second = UuidV7.generate();

	private final UUID third = UuidV7.generate();

	@Test
	void aPercentageIsFlooredToTheDongAndCappedByItsMaximum() {
		Basket basket = basket(33333);

		assertThat(apply(basket, candidate(percent(1000, null), StackingMode.EXCLUSIVE, 0)).total()).isEqualTo(3333);
		assertThat(apply(basket, candidate(percent(5000, 10000L), StackingMode.EXCLUSIVE, 0)).total())
			.isEqualTo(10000);
	}

	@Test
	void noDiscountTakesTheTotalBelowZero() {
		Basket basket = basket(30000);

		Outcome outcome = apply(basket, candidate(fixed(50000), StackingMode.STACKABLE, 2),
				candidate(fixed(10000), StackingMode.STACKABLE, 1));

		assertThat(outcome.total()).isEqualTo(30000);
		assertThat(outcome.applied()).hasSize(1);
	}

	@Test
	void stackablePromotionsApplyInPriorityOrderEachOnWhatIsLeft() {
		Basket basket = basket(100000);
		Candidate tenPercent = candidate(percent(1000, null), StackingMode.STACKABLE, 1);
		Candidate twentyThousand = candidate(fixed(20000), StackingMode.STACKABLE, 5);

		Outcome outcome = apply(basket, tenPercent, twentyThousand);

		// 20,000 first (priority 5), then 10% of the 80,000 left.
		assertThat(outcome.applied()).extracting(PromotionCalculator.Applied::amount).containsExactly(20000L, 8000L);
		assertThat(outcome.total()).isEqualTo(28000);
	}

	@Test
	void anExclusivePromotionAppliesAlone() {
		Basket basket = basket(100000);
		Candidate exclusive = candidate(fixed(5000), StackingMode.EXCLUSIVE, 9);
		Candidate stackable = candidate(fixed(20000), StackingMode.STACKABLE, 1);

		Outcome outcome = apply(basket, stackable, exclusive);

		assertThat(outcome.applied()).extracting(one -> one.candidate()).containsExactly(exclusive);
		assertThat(outcome.skipped()).containsExactly(stackable);
		assertThat(apply(basket, candidate(fixed(20000), StackingMode.STACKABLE, 9),
				candidate(fixed(5000), StackingMode.EXCLUSIVE, 1))
			.total()).isEqualTo(20000);
	}

	@Test
	void aSelectivePromotionCombinesOnlyWithTheGroupsItNamesBothWays() {
		Basket basket = basket(100000);
		Candidate loyalty = new Candidate(UuidV7.generate(), config(fixed(1000),
				new Stacking(StackingMode.STACKABLE, StackingGroup.LOYALTY_REWARD, null), 9, Eligibility.NONE), false);
		Candidate withLoyalty = new Candidate(UuidV7.generate(), config(fixed(2000),
				new Stacking(StackingMode.STACKABLE_WITH_SELECTED_GROUPS, StackingGroup.ORDER_DISCOUNT,
						List.of(StackingGroup.LOYALTY_REWARD)),
				1, Eligibility.NONE), false);
		Candidate withProduct = new Candidate(UuidV7.generate(), config(fixed(4000),
				new Stacking(StackingMode.STACKABLE_WITH_SELECTED_GROUPS, StackingGroup.ORDER_DISCOUNT,
						List.of(StackingGroup.PRODUCT_DISCOUNT)),
				1, Eligibility.NONE), false);

		assertThat(apply(basket, loyalty, withLoyalty).total()).isEqualTo(3000);
		assertThat(apply(basket, loyalty, withProduct).skipped()).containsExactly(withProduct);
	}

	@Test
	void theOrderDiscountIsSplitInProportionWithTheDongLeftToTheLargestRemainders() {
		Basket basket = new Basket(BRANCH, AT, FulfillmentType.PICKUP, OrderType.INDIVIDUAL,
				List.of(new Line(this.first, 10000), new Line(this.second, 10000), new Line(this.third, 10000)));

		Outcome outcome = apply(basket, candidate(fixed(1000), StackingMode.EXCLUSIVE, 0));

		// 333.33 each: the one đồng left goes to the first line (equal remainders).
		assertThat(outcome.allocation()).containsEntry(this.first, 334L)
			.containsEntry(this.second, 333L)
			.containsEntry(this.third, 333L);

		Basket uneven = new Basket(BRANCH, AT, FulfillmentType.PICKUP, OrderType.INDIVIDUAL,
				List.of(new Line(this.first, 10000), new Line(this.second, 20000), new Line(this.third, 0)));
		// 333.33 and 666.67: the đồng goes to the larger remainder; a free line gets nothing.
		assertThat(apply(uneven, candidate(fixed(1000), StackingMode.EXCLUSIVE, 0)).allocation())
			.containsEntry(this.first, 333L)
			.containsEntry(this.second, 667L)
			.containsEntry(this.third, 0L);
	}

	@Test
	void eligibilityChecksWindowBranchWeekdayTimeFulfillmentOrderTypeAndMinimum() {
		Basket basket = basket(100000);
		Benefit benefit = fixed(1000);
		Stacking exclusive = new Stacking(StackingMode.EXCLUSIVE, StackingGroup.ORDER_DISCOUNT, null);

		assertThat(PromotionCalculator.eligible(config(benefit, exclusive, 0, Eligibility.NONE), basket)).isTrue();
		assertThat(PromotionCalculator.eligible(config(benefit, exclusive, 0,
				new Eligibility(List.of(UuidV7.generate()), null, null, null, null, null, false)), basket))
			.isFalse();
		// Friday is 5.
		assertThat(PromotionCalculator.eligible(config(benefit, exclusive, 0,
				new Eligibility(null, null, null, List.of(1, 2), null, null, false)), basket))
			.isFalse();
		assertThat(PromotionCalculator.eligible(config(benefit, exclusive, 0,
				new Eligibility(null, null, null, List.of(5), null, null, false)), basket))
			.isTrue();
		// The window's end is excluded, its start included.
		assertThat(PromotionCalculator.eligible(config(benefit, exclusive, 0, new Eligibility(null, null, null, null,
				List.of(new TimeWindow(LocalTime.of(7, 0), LocalTime.of(9, 30))), null, false)), basket))
			.isFalse();
		assertThat(PromotionCalculator.eligible(config(benefit, exclusive, 0, new Eligibility(null, null, null, null,
				List.of(new TimeWindow(LocalTime.of(9, 30), LocalTime.of(11, 0))), null, false)), basket))
			.isTrue();
		assertThat(PromotionCalculator.eligible(config(benefit, exclusive, 0,
				new Eligibility(null, List.of(FulfillmentType.DELIVERY), null, null, null, null, false)), basket))
			.isFalse();
		assertThat(PromotionCalculator.eligible(config(benefit, exclusive, 0,
				new Eligibility(null, null, List.of(OrderType.GROUP), null, null, null, false)), basket))
			.isFalse();
		assertThat(PromotionCalculator.eligible(config(benefit, exclusive, 0,
				new Eligibility(null, null, null, null, null, 100001L, false)), basket))
			.isFalse();
		assertThat(PromotionCalculator.eligible(config(benefit, exclusive, 0,
				new Eligibility(null, null, null, null, null, 100000L, false)), basket))
			.isTrue();
	}

	@Test
	void aPromotionOutsideItsStartAndEndIsNotEligible() {
		Basket basket = basket(100000);
		Stacking exclusive = new Stacking(StackingMode.EXCLUSIVE, StackingGroup.ORDER_DISCOUNT, null);
		PromotionConfig later = new PromotionConfig("UNIT", "Unit", null, ActivationType.AUTOMATIC, 0,
				AT.plusMinutes(1).toInstant(), null, fixed(1000), new Scope(ScopeType.ORDER, null), exclusive, null,
				null, null, null);
		PromotionConfig ended = new PromotionConfig("UNIT", "Unit", null, ActivationType.AUTOMATIC, 0, null,
				AT.toInstant(), fixed(1000), new Scope(ScopeType.ORDER, null), exclusive, null, null, null, null);

		assertThat(PromotionCalculator.eligible(later, basket)).isFalse();
		assertThat(PromotionCalculator.eligible(ended, basket)).isFalse();
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	private Basket basket(long gross) {
		return new Basket(BRANCH, AT, FulfillmentType.PICKUP, OrderType.INDIVIDUAL,
				List.of(new Line(this.first, gross)));
	}

	private static Outcome apply(Basket basket, Candidate... candidates) {
		return PromotionCalculator.apply(List.of(candidates), basket);
	}

	private static Candidate candidate(Benefit benefit, StackingMode mode, int priority) {
		return new Candidate(UuidV7.generate(),
				config(benefit, new Stacking(mode, StackingGroup.ORDER_DISCOUNT, null), priority, Eligibility.NONE),
				false);
	}

	private static Benefit percent(long basisPoints, Long max) {
		return new Benefit(BenefitType.PERCENTAGE, basisPoints, max);
	}

	private static Benefit fixed(long amount) {
		return new Benefit(BenefitType.FIXED_AMOUNT, amount, null);
	}

	private static PromotionConfig config(Benefit benefit, Stacking stacking, int priority, Eligibility eligibility) {
		return new PromotionConfig("UNIT", "Unit", null, ActivationType.AUTOMATIC, priority, null, null, benefit,
				new Scope(ScopeType.ORDER, null), stacking, eligibility, null, null, null);
	}

}
