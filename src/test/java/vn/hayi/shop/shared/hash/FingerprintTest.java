package vn.hayi.shop.shared.hash;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Length-prefixed fields cannot collide however their values look (review of #128, Decision AZ5, AY3). */
class FingerprintTest {

	@Test
	void aSeparatorInsideAValueDoesNotShiftTheFields() {
		String split = Fingerprint.of("t").add("Ngọc|Hà").add("0901").sha256Hex();
		String moved = Fingerprint.of("t").add("Ngọc").add("Hà|0901").sha256Hex();
		String newline = Fingerprint.of("t").add("Ngọc\nHà").add("0901").sha256Hex();

		assertThat(split).isNotEqualTo(moved).isNotEqualTo(newline).hasSize(64).matches("[0-9a-f]{64}");
	}

	@Test
	void nullEmptyAndTheSchemeAreDistinct() {
		assertThat(Fingerprint.of("t").add(null).sha256Hex()).isNotEqualTo(Fingerprint.of("t").add("").sha256Hex())
			.isNotEqualTo(Fingerprint.of("t").add("~").sha256Hex());
		assertThat(Fingerprint.of("a").add("x").sha256Hex()).isNotEqualTo(Fingerprint.of("b").add("x").sha256Hex());
		assertThat(Fingerprint.of("t").add("x").sha256Hex()).isEqualTo(Fingerprint.of("t").add("x").sha256Hex());
	}

}
