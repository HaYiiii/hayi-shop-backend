package vn.hayi.shop.promotion.domain;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** What the usage log {@code prm_promotion_usage} says about Promotions (ERD 10, Promotion §10.9). */
public interface PromotionUsages {

	/** {@code used}: consumed at least once, restored or not, so its price-changing config is locked (API 11 §1). */
	record Summary(long usedCount, boolean used) {

		public static final Summary NONE = new Summary(0, false);

	}

	/** One entry per id; a Promotion never used gets {@link Summary#NONE}. */
	Map<UUID, Summary> summaries(Collection<UUID> promotionIds);

	/**
	 * Net uses (consumed minus restored): all, by one Customer, at one Branch, and between {@code dayStart} and
	 * {@code dayEnd}.
	 */
	record Counts(long total, long byCustomer, long atBranch, long onDay) {
	}

	Counts counts(UUID promotionId, UUID customerId, UUID branchId, Instant dayStart, Instant dayEnd);

	default Summary summary(UUID promotionId) {
		return summaries(List.of(promotionId)).get(promotionId);
	}

}
