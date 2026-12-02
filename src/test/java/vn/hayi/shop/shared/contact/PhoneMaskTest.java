package vn.hayi.shop.shared.contact;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** API 04 §3.1: Staff without {@code CUSTOMER_PII_VIEW} see the first 3 and last 3 digits only. */
class PhoneMaskTest {

	@Test
	void keepsTheFirstAndLastThreeDigitsOfTheNationalForm() {
		assertThat(PhoneMask.national("+84901234567")).isEqualTo("0901234567");
		assertThat(PhoneMask.mask("+84901234567")).isEqualTo("090****567");
		assertThat(PhoneMask.mask("0901234567")).isEqualTo("090****567");
	}

	@Test
	void shortOrMissingPhonesRevealNothing() {
		assertThat(PhoneMask.mask("123456")).isEqualTo("******");
		assertThat(PhoneMask.mask(null)).isNull();
	}

}
