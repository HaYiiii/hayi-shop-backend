package vn.hayi.shop.promotion.infrastructure;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

import tools.jackson.databind.json.JsonMapper;
import vn.hayi.shop.promotion.domain.EligibilityRules;

/** Stores {@link EligibilityRules} in the JSON column {@code prm_promotion.eligibility} (ERD 10). */
@Converter(autoApply = true)
class EligibilityRulesConverter implements AttributeConverter<EligibilityRules, String> {

	private static final JsonMapper JSON = JsonMapper.builder().build();

	@Override
	public String convertToDatabaseColumn(EligibilityRules rules) {
		return (rules != null) ? JSON.writeValueAsString(rules) : null;
	}

	@Override
	public EligibilityRules convertToEntityAttribute(String json) {
		return (json != null) ? JSON.readValue(json, EligibilityRules.class)
				: new EligibilityRules(null, null, null, null);
	}

}
