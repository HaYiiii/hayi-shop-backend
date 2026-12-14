package vn.hayi.shop.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * What must be prepaid for a payable amount (Payment §9.6): Payment computes it from the committed total and the
 * method's rule. Whole VND; a percentage rounds up so the shop never gets less than its share; never above the total.
 */
class RequiredPrepaymentTest {

	@Test
	void nothingRequiredIsZero() {
		assertThat(rules(PrepaymentRequirement.NOT_REQUIRED, null).requiredPrepayment(117_000)).isZero();
	}

	@Test
	void fullIsThePayableAmount() {
		assertThat(rules(PrepaymentRequirement.FULL_PREPAYMENT_REQUIRED, null).requiredPrepayment(117_000))
			.isEqualTo(117_000);
	}

	@Test
	void fixedDepositIsItsValue() {
		assertThat(partial(DepositType.FIXED, 20_000).requiredPrepayment(117_000)).isEqualTo(20_000);
	}

	@Test
	void fixedDepositAboveTheTotalIsTheTotal() {
		assertThat(partial(DepositType.FIXED, 50_000).requiredPrepayment(35_000)).isEqualTo(35_000);
	}

	@Test
	void percentageOfAnEvenTotalIsExact() {
		assertThat(partial(DepositType.PERCENTAGE, 5000).requiredPrepayment(117_000)).isEqualTo(58_500);
	}

	@Test
	void percentageRoundsUpToWholeDong() {
		// 33.33% of 10 001 = 3 333.33… → 3 334
		assertThat(partial(DepositType.PERCENTAGE, 3333).requiredPrepayment(10_001)).isEqualTo(3_334);
		// 0.01% of 1 = 0.0001 → 1
		assertThat(partial(DepositType.PERCENTAGE, 1).requiredPrepayment(1)).isEqualTo(1);
	}

	@Test
	void fullPercentageIsTheTotal() {
		assertThat(partial(DepositType.PERCENTAGE, 10_000).requiredPrepayment(117_000)).isEqualTo(117_000);
	}

	@Test
	void freeOrderRequiresNothing() {
		assertThat(partial(DepositType.PERCENTAGE, 5000).requiredPrepayment(0)).isZero();
		assertThat(partial(DepositType.FIXED, 20_000).requiredPrepayment(0)).isZero();
		assertThat(rules(PrepaymentRequirement.FULL_PREPAYMENT_REQUIRED, null).requiredPrepayment(0)).isZero();
	}

	@Test
	void largeTotalsDoNotOverflow() {
		long total = Long.MAX_VALUE / 2;
		assertThat(partial(DepositType.PERCENTAGE, 10_000).requiredPrepayment(total)).isEqualTo(total);
	}

	private static PaymentMethodRules partial(DepositType type, long value) {
		return rules(PrepaymentRequirement.PARTIAL_PREPAYMENT_REQUIRED, new Deposit(type, value));
	}

	private static PaymentMethodRules rules(PrepaymentRequirement requirement, Deposit deposit) {
		return new PaymentMethodRules(true, requirement, deposit, 15, 60, 30,
				new QrReceiver("VCB", "0123456789", "NGUYEN VAN A"));
	}

}
