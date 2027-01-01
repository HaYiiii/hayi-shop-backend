package vn.hayi.shop.promotion.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import java.util.HashSet;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.Test;

class CouponCodeGeneratorTest {

	@Test
	void codesAlreadyTakenAreDrawnAgainUntilThereAreExactlyCount() {
		Set<String> stored = new HashSet<>();
		// The first draw of this seed is stored already, so the first round keeps one code fewer.
		stored.addAll(new CouponCodeGenerator(new Random(7)).generate(1, "hy", 6, batch -> Set.of()));

		Set<String> codes = new CouponCodeGenerator(new Random(7)).generate(10, "hy", 6, batch -> {
			Set<String> taken = new HashSet<>(batch);
			taken.retainAll(stored);
			return taken;
		});

		assertThat(codes).hasSize(10).doesNotContainAnyElementsOf(stored).allMatch(code -> code.startsWith("HY"));
	}

	@Test
	void givesUpWhenEveryCodeIsTaken() {
		CouponCodeGenerator generator = new CouponCodeGenerator(new Random(1));

		assertThatIllegalStateException().isThrownBy(() -> generator.generate(3, "", 6, batch -> batch));
	}

}
