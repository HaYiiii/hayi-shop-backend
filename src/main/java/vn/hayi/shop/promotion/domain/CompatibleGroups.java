package vn.hayi.shop.promotion.domain;

import java.util.List;

import vn.hayi.shop.promotion.domain.PromotionConfig.StackingGroup;

/**
 * The JSON column {@code compatible_groups} (ERD 10), converted by
 * {@code promotion.infrastructure.CompatibleGroupsConverter}.
 */
public record CompatibleGroups(List<StackingGroup> groups) {

	public CompatibleGroups {
		groups = (groups != null) ? List.copyOf(groups) : List.of();
	}

}
