package vn.hayi.shop.promotion.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Set;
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
import vn.hayi.shop.promotion.domain.PromotionConfig.TargetType;
import vn.hayi.shop.promotion.domain.PromotionConfig.TimeWindow;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.shared.time.BranchTime;

/** The Promotion engine (Promotion §10.4–10.8, Cart & Pricing §6.7, Decision BU): amounts, best set, allocation. */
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
	void anExclusivePromotionNeverCombinesAndTheSetThatTakesMostWins() {
		Basket basket = basket(100000);
		Candidate exclusive = candidate(fixed(5000), StackingMode.EXCLUSIVE, 9);
		Candidate stackable = candidate(fixed(20000), StackingMode.STACKABLE, 1);

		Outcome outcome = apply(basket, stackable, exclusive);

		// Decision BU2: the larger discount, whatever the priority.
		assertThat(outcome.applied()).extracting(one -> one.candidate()).containsExactly(stackable);
		assertThat(outcome.skipped()).containsExactly(exclusive);
		Candidate bigExclusive = candidate(fixed(30000), StackingMode.EXCLUSIVE, 1);
		assertThat(apply(basket, stackable, bigExclusive).applied()).extracting(one -> one.candidate())
			.containsExactly(bigExclusive);
	}

	@Test
	void theBestSetBeatsTheGreedyOneAndATieGoesToTheHigherPriority() {
		Basket basket = basket(100000);
		// Greedy by priority would take the selective one (9) and then could not add the two others.
		Candidate selective = new Candidate(UuidV7.generate(), config(fixed(15000),
				new Stacking(StackingMode.STACKABLE_WITH_SELECTED_GROUPS, StackingGroup.ORDER_DISCOUNT,
						List.of(StackingGroup.LOYALTY_REWARD)),
				9, Eligibility.NONE), false);
		Candidate ten = candidate(fixed(10000), StackingMode.STACKABLE, 1);
		Candidate eight = candidate(fixed(8000), StackingMode.STACKABLE, 1);

		assertThat(apply(basket, selective, ten, eight).applied()).extracting(one -> one.candidate())
			.containsExactlyInAnyOrder(ten, eight);

		Candidate low = candidate(fixed(5000), StackingMode.EXCLUSIVE, 1);
		Candidate high = candidate(fixed(5000), StackingMode.EXCLUSIVE, 7);
		assertThat(apply(basket, low, high).applied()).extracting(one -> one.candidate()).containsExactly(high);
	}

	@Test
	void beyondTwelveCandidatesTheyAreTakenByPriority() {
		Basket basket = basket(1000000);
		List<Candidate> many = new java.util.ArrayList<>();
		// A low-priority exclusive worth more than all the others together: greedy never reaches it.
		Candidate exclusive = candidate(fixed(900000), StackingMode.EXCLUSIVE, 0);
		many.add(exclusive);
		for (int i = 0; i < PromotionCalculator.EXHAUSTIVE_LIMIT; i++) {
			many.add(candidate(fixed(1000), StackingMode.STACKABLE, 5));
		}

		Outcome outcome = PromotionCalculator.apply(many, basket);

		assertThat(outcome.total()).isEqualTo(12000);
		assertThat(outcome.skipped()).containsExactly(exclusive);
	}

	@Test
	void beyondTwelveACandidateThatTakesNothingDoesNotBlockTheOthers() {
		Basket basket = basket(1000);
		List<Candidate> many = new java.util.ArrayList<>();
		// Highest priority and exclusive, but 0.01% of 1,000 floors to 0: it takes nothing.
		Candidate nothing = candidate(percent(1, null), StackingMode.EXCLUSIVE, 9);
		many.add(nothing);
		for (int i = 0; i < PromotionCalculator.EXHAUSTIVE_LIMIT; i++) {
			many.add(candidate(fixed(10), StackingMode.STACKABLE, 5));
		}

		Outcome outcome = PromotionCalculator.apply(many, basket);

		assertThat(outcome.total()).isEqualTo(120);
		assertThat(outcome.skipped()).containsExactly(nothing);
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
		// They do not combine: the larger one alone (BU2).
		assertThat(apply(basket, loyalty, withProduct).skipped()).containsExactly(loyalty);
	}

	@Test
	void theOrderDiscountIsSplitInProportionWithTheDongLeftToTheLargestRemainders() {
		Basket basket = basket(line(this.first, 10000), line(this.second, 10000), line(this.third, 10000));

		Outcome outcome = apply(basket, candidate(fixed(1000), StackingMode.EXCLUSIVE, 0));

		// 333.33 each: the one đồng left goes to the first line (equal remainders).
		assertThat(outcome.orderDiscounts()).containsEntry(this.first, 334L)
			.containsEntry(this.second, 333L)
			.containsEntry(this.third, 333L);

		Basket uneven = basket(line(this.first, 10000), line(this.second, 20000), line(this.third, 0));
		// 333.33 and 666.67: the đồng goes to the larger remainder; a free line gets nothing.
		assertThat(apply(uneven, candidate(fixed(1000), StackingMode.EXCLUSIVE, 0)).orderDiscounts())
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
	void everyTimeRuleGoesByWhenTheOrderIsPlacedNotByTheSlot() {
		// Placed Thursday 22:00 for a Friday 09:30 slot (Decision BU1).
		ZonedDateTime placed = AT.minusHours(11).minusMinutes(30);
		Basket basket = new Basket(BRANCH, placed, AT, FulfillmentType.PICKUP, OrderType.INDIVIDUAL,
				List.of(line(this.first, 100000)));
		Stacking exclusive = new Stacking(StackingMode.EXCLUSIVE, StackingGroup.ORDER_DISCOUNT, null);

		PromotionConfig endsBeforeTheSlot = new PromotionConfig("UNIT", "Unit", null, ActivationType.AUTOMATIC, 0,
				null, placed.plusSeconds(1).toInstant(), fixed(1000), new Scope(ScopeType.ORDER, null), exclusive,
				null, null, null, null);
		PromotionConfig endedAtPlacing = new PromotionConfig("UNIT", "Unit", null, ActivationType.AUTOMATIC, 0,
				null, placed.toInstant(), fixed(1000), new Scope(ScopeType.ORDER, null), exclusive, null, null, null,
				null);
		PromotionConfig startsAtTheSlot = new PromotionConfig("UNIT", "Unit", null, ActivationType.AUTOMATIC, 0,
				AT.toInstant(), null, fixed(1000), new Scope(ScopeType.ORDER, null), exclusive, null, null, null, null);
		PromotionConfig startedAtPlacing = new PromotionConfig("UNIT", "Unit", null, ActivationType.AUTOMATIC, 0,
				placed.toInstant(), null, fixed(1000), new Scope(ScopeType.ORDER, null), exclusive, null, null, null,
				null);

		assertThat(PromotionCalculator.eligible(endsBeforeTheSlot, basket)).isTrue();
		assertThat(PromotionCalculator.eligible(endedAtPlacing, basket)).isFalse();
		assertThat(PromotionCalculator.eligible(startsAtTheSlot, basket)).isFalse();
		assertThat(PromotionCalculator.eligible(startedAtPlacing, basket)).isTrue();
		// Placed outside a Friday 09:00–10:00 window for a slot inside it: no discount.
		assertThat(PromotionCalculator.eligible(config(fixed(1000), exclusive, 0,
				new Eligibility(null, null, null, List.of(5), List.of(new TimeWindow(LocalTime.of(9, 0),
						LocalTime.of(10, 0))), null, false)), basket))
			.isFalse();
		// Placed inside a Thursday 21:00–23:00 window for a slot outside it: the discount applies.
		assertThat(PromotionCalculator.eligible(config(fixed(1000), exclusive, 0,
				new Eligibility(null, null, null, List.of(4), List.of(new TimeWindow(LocalTime.of(21, 0),
						LocalTime.of(23, 0))), null, false)), basket))
			.isTrue();
	}

	@Test
	void productDiscountsComeFirstAndTheOrderDiscountTakesWhatTheyLeft() {
		UUID tea = UuidV7.generate();
		Basket basket = basket(new Line(this.first, tea, Set.of(), 2, 30000, 60000), line(this.second, 40000));
		Candidate tenPercentOnTea = new Candidate(UuidV7.generate(), product(percent(1000, null), target(TargetType.PRODUCT,
				tea, false)), false);
		Candidate tenPercentOrder = candidate(percent(1000, null), StackingMode.STACKABLE, 9);

		Outcome outcome = apply(basket, tenPercentOrder, tenPercentOnTea);

		// 6,000 off the tea; then 10% of the 94,000 left, split by what each line has left (54,000 / 40,000).
		assertThat(outcome.applied()).extracting(one -> one.candidate()).containsExactly(tenPercentOnTea,
				tenPercentOrder);
		assertThat(outcome.productDiscounts()).containsEntry(this.first, 6000L).containsEntry(this.second, 0L);
		assertThat(outcome.orderTotal()).isEqualTo(9400);
		assertThat(outcome.orderDiscounts()).containsEntry(this.first, 5400L).containsEntry(this.second, 4000L);
	}

	@Test
	void aFixedProductAmountIsTakenOffEachUnitNeverMoreThanItsPriceAndCappedInTotal() {
		UUID tea = UuidV7.generate();
		UUID cake = UuidV7.generate();
		Basket basket = basket(new Line(this.first, tea, Set.of(), 3, 20000, 60000),
				new Line(this.second, cake, Set.of(), 1, 4000, 4000));
		PromotionConfig.Target both = target(TargetType.PRODUCT, tea, false);
		PromotionConfig.Target alsoCake = target(TargetType.PRODUCT, cake, false);

		Outcome perUnit = apply(basket,
				new Candidate(UuidV7.generate(), product(fixed(5000), both, alsoCake), false));
		// 3 × 5,000 on the tea; the cake costs 4,000, so 4,000.
		assertThat(perUnit.productDiscounts()).containsEntry(this.first, 15000L).containsEntry(this.second, 4000L);

		Outcome capped = apply(basket, new Candidate(UuidV7.generate(),
				product(new Benefit(BenefitType.FIXED_AMOUNT, 5000, 9500L), both, alsoCake), false));
		// 9,500 split over 15,000 / 4,000.
		assertThat(capped.productTotal()).isEqualTo(9500);
		assertThat(capped.productDiscounts()).containsEntry(this.first, 7500L).containsEntry(this.second, 2000L);
	}

	@Test
	void aCategoryTakesItsChildrenAndAnExclusionWins() {
		UUID drinks = UuidV7.generate();
		UUID tea = UuidV7.generate();
		UUID matcha = UuidV7.generate();
		Basket basket = basket(new Line(this.first, matcha, Set.of(tea, drinks), 1, 50000, 50000),
				new Line(this.second, UuidV7.generate(), Set.of(tea, drinks), 1, 30000, 30000),
				new Line(this.third, UuidV7.generate(), Set.of(), 1, 20000, 20000));

		Outcome parent = apply(basket,
				new Candidate(UuidV7.generate(), product(percent(1000, null), target(TargetType.CATEGORY, drinks, false),
						target(TargetType.PRODUCT, matcha, true)), false));
		assertThat(parent.productDiscounts()).containsEntry(this.first, 0L)
			.containsEntry(this.second, 3000L)
			.containsEntry(this.third, 0L);

		Outcome allButMatcha = apply(basket, new Candidate(UuidV7.generate(),
				product(percent(1000, null), target(TargetType.PRODUCT, matcha, true)), false));
		assertThat(allButMatcha.productDiscounts()).containsEntry(this.first, 0L)
			.containsEntry(this.second, 3000L)
			.containsEntry(this.third, 2000L);
	}

	@Test
	void aProductPromotionsMinimumCountsOnlyTheLinesItTakes() {
		UUID tea = UuidV7.generate();
		Basket basket = basket(new Line(this.first, tea, Set.of(), 1, 30000, 30000), line(this.second, 90000));
		PromotionConfig.Target onTea = target(TargetType.PRODUCT, tea, false);

		assertThat(PromotionCalculator.eligible(product(fixed(1000), 30000L, onTea), basket)).isTrue();
		assertThat(PromotionCalculator.eligible(product(fixed(1000), 30001L, onTea), basket)).isFalse();
		assertThat(PromotionCalculator.eligible(
				product(fixed(1000), target(TargetType.PRODUCT, UuidV7.generate(), false)), basket))
			.isFalse();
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
		return basket(line(this.first, gross));
	}

	private static Basket basket(Line... lines) {
		return new Basket(BRANCH, AT, AT, FulfillmentType.PICKUP, OrderType.INDIVIDUAL, List.of(lines));
	}

	private static Line line(UUID ref, long gross) {
		return new Line(ref, UuidV7.generate(), Set.of(), 1, gross, gross);
	}

	private static PromotionConfig.Target target(TargetType type, UUID id, boolean excluded) {
		return new PromotionConfig.Target(type, id, excluded);
	}

	private static PromotionConfig product(Benefit benefit, PromotionConfig.Target... targets) {
		return product(benefit, null, targets);
	}

	private static PromotionConfig product(Benefit benefit, Long minimum, PromotionConfig.Target... targets) {
		boolean category = java.util.Arrays.stream(targets).anyMatch(one -> one.type() == TargetType.CATEGORY);
		return new PromotionConfig("UNIT", "Unit", null, ActivationType.AUTOMATIC, 0, null, null, benefit,
				new Scope(category ? ScopeType.CATEGORY : ScopeType.PRODUCT, List.of(targets)),
				new Stacking(StackingMode.STACKABLE, StackingGroup.PRODUCT_DISCOUNT, null),
				new Eligibility(null, null, null, null, null, minimum, false), null, null, null);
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
