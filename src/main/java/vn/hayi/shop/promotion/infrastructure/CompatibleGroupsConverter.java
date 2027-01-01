package vn.hayi.shop.promotion.infrastructure;

import java.util.List;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

import tools.jackson.databind.JavaType;
import tools.jackson.databind.json.JsonMapper;
import vn.hayi.shop.promotion.domain.CompatibleGroups;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingGroup;

/**
 * Stores {@link CompatibleGroups} in the JSON column {@code prm_promotion.compatible_groups} (ERD 10) as a plain
 * array; none is {@code NULL}.
 */
@Converter(autoApply = true)
class CompatibleGroupsConverter implements AttributeConverter<CompatibleGroups, String> {

	private static final JsonMapper JSON = JsonMapper.builder().build();

	private static final JavaType GROUPS = JSON.getTypeFactory().constructCollectionType(List.class, StackingGroup.class);

	@Override
	public String convertToDatabaseColumn(CompatibleGroups groups) {
		return (groups != null && !groups.groups().isEmpty()) ? JSON.writeValueAsString(groups.groups()) : null;
	}

	@Override
	public CompatibleGroups convertToEntityAttribute(String json) {
		return new CompatibleGroups((json != null) ? JSON.readValue(json, GROUPS) : null);
	}

}
