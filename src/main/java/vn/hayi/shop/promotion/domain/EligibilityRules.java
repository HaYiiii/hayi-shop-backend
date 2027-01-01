package vn.hayi.shop.promotion.domain;

import java.util.List;

import vn.hayi.shop.promotion.domain.PromotionConfig.FulfillmentType;
import vn.hayi.shop.promotion.domain.PromotionConfig.OrderType;
import vn.hayi.shop.promotion.domain.PromotionConfig.TimeWindow;

/**
 * The eligibility conditions kept in the JSON column {@code eligibility} (ERD 10); Branch, minimum and first order
 * have columns or a table of their own. Converted by {@code promotion.infrastructure.EligibilityRulesConverter}.
 */
public record EligibilityRules(List<FulfillmentType> fulfillmentTypes, List<OrderType> orderTypes,
		List<Integer> weekdays, List<TimeWindow> timeWindows) {

	public EligibilityRules {
		fulfillmentTypes = (fulfillmentTypes != null) ? List.copyOf(fulfillmentTypes) : List.of();
		orderTypes = (orderTypes != null) ? List.copyOf(orderTypes) : List.of();
		weekdays = (weekdays != null) ? List.copyOf(weekdays) : List.of();
		timeWindows = (timeWindows != null) ? List.copyOf(timeWindows) : List.of();
	}

}
