package vn.hayi.shop.promotion.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import vn.hayi.shop.promotion.domain.PromotionConfig.ActivationType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Benefit;
import vn.hayi.shop.promotion.domain.PromotionConfig.BenefitType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Scope;
import vn.hayi.shop.promotion.domain.PromotionConfig.ScopeType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Stacking;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingGroup;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingMode;
import vn.hayi.shop.shared.error.DomainException;

/** The derived status and the edit rules of a Promotion (Promotion §10.3, API 11 §1). */
class PromotionTest {

	static final Instant NOW = Instant.parse("2027-01-01T03:00:00Z");

	@Test
	void aScheduledPromotionIsActiveFromItsStartAndExpiredFromItsEnd() {
		Promotion promotion = Promotion.draft(config(NOW.plus(Duration.ofHours(1)), NOW.plus(Duration.ofHours(2))),
				NOW);
		promotion.schedule(NOW);

		assertThat(promotion.statusAt(NOW)).isEqualTo(PromotionStatus.SCHEDULED);
		assertThat(promotion.statusAt(NOW.plus(Duration.ofHours(1)))).isEqualTo(PromotionStatus.ACTIVE);
		assertThat(promotion.statusAt(NOW.plus(Duration.ofHours(2)))).isEqualTo(PromotionStatus.EXPIRED);
	}

	@Test
	void aDraftNeverExpires() {
		Promotion promotion = Promotion.draft(config(null, NOW.plus(Duration.ofHours(1))), NOW);

		assertThat(promotion.statusAt(NOW.plus(Duration.ofDays(1)))).isEqualTo(PromotionStatus.DRAFT);
	}

	@Test
	void aUsedPromotionKeepsItsPriceButMayRunLonger() {
		Instant end = NOW.plus(Duration.ofDays(1));
		Promotion promotion = Promotion.draft(config(null, end), NOW);
		PromotionConfig current = promotion.config();

		assertThatThrownBy(() -> promotion.edit(with(current, new Benefit(BenefitType.PERCENTAGE, 2000, null), end),
				true, NOW))
			.isInstanceOf(DomainException.class)
			.extracting(ex -> ((DomainException) ex).code())
			.isEqualTo(PromotionErrorCode.PROMOTION_LOCKED_BY_USAGE);
		assertThat(promotion.edit(with(current, current.benefit(), end.plus(Duration.ofDays(1))), true, NOW)
			.newValues()).containsOnlyKeys("endsAt");
	}

	private static PromotionConfig with(PromotionConfig config, Benefit benefit, Instant endsAt) {
		return new PromotionConfig(config.code(), config.name(), config.description(), config.activationType(),
				config.priority(), config.startsAt(), endsAt, benefit, config.scope(), config.stacking(),
				config.eligibility(), config.limits(), config.cancellationUsagePolicy(), config.riskPolicy());
	}

	private static PromotionConfig config(Instant startsAt, Instant endsAt) {
		return new PromotionConfig("UNIT", "Unit", null, ActivationType.AUTOMATIC, 0, startsAt, endsAt,
				new Benefit(BenefitType.PERCENTAGE, 1000, null), new Scope(ScopeType.ORDER, null),
				new Stacking(StackingMode.EXCLUSIVE, StackingGroup.ORDER_DISCOUNT, null), null, null, null, null);
	}

}
