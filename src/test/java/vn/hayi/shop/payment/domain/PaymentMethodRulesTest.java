package vn.hayi.shop.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.util.List;

import org.junit.jupiter.api.Test;

import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.error.RuleViolationsException.Violation;

/** The value rules of one payment method config (API 05 §3.5, Payment §9.5–9.6). */
class PaymentMethodRulesTest {

	static final QrReceiver RECEIVER = new QrReceiver("VCB", "0123456789", "NGUYEN VAN A");

	static final PaymentMethodRules QR_FULL = new PaymentMethodRules(true,
			PrepaymentRequirement.FULL_PREPAYMENT_REQUIRED, null, 15, 60, 30, RECEIVER);

	@Test
	void defaultsOfferPayAtStoreAndKeepQrOff() {
		PaymentMethodRules payAtStore = PaymentMethodRules.defaultsFor(PaymentMethod.PAY_AT_STORE);
		PaymentMethodRules qr = PaymentMethodRules.defaultsFor(PaymentMethod.MANUAL_QR_TRANSFER);

		assertThat(payAtStore.enabled()).isTrue();
		assertThat(payAtStore.prepaymentRequirement()).isEqualTo(PrepaymentRequirement.NOT_REQUIRED);
		assertThat(qr.enabled()).isFalse();
		assertThat(qr.qrReceiver()).isNull();
		// The defaults pass their own rules, so the client can save them back unchanged.
		payAtStore.validated(PaymentMethod.PAY_AT_STORE);
		qr.validated(PaymentMethod.MANUAL_QR_TRANSFER);
	}

	@Test
	void enabledQrNeedsReceiverAndDeadlines() {
		PaymentMethodRules rules = new PaymentMethodRules(true, PrepaymentRequirement.FULL_PREPAYMENT_REQUIRED, null,
				null, null, null, null);

		assertThat(violations(rules, PaymentMethod.MANUAL_QR_TRANSFER)).containsExactly(
				new Violation("dueMinutes", "REQUIRED"), new Violation("reviewGraceMinutes", "REQUIRED"),
				new Violation("transactionTtlMinutes", "REQUIRED"), new Violation("qrReceiver", "REQUIRED"));
	}

	@Test
	void disabledQrMayWaitForItsReceiver() {
		PaymentMethodRules rules = new PaymentMethodRules(false, PrepaymentRequirement.FULL_PREPAYMENT_REQUIRED, null,
				null, null, null, null);

		assertThat(rules.validated(PaymentMethod.MANUAL_QR_TRANSFER)).isEqualTo(rules);
	}

	@Test
	void partialPrepaymentNeedsDeposit() {
		PaymentMethodRules rules = new PaymentMethodRules(true, PrepaymentRequirement.PARTIAL_PREPAYMENT_REQUIRED,
				null, 15, 60, 30, RECEIVER);

		assertThat(violations(rules, PaymentMethod.MANUAL_QR_TRANSFER))
			.containsExactly(new Violation("deposit", "REQUIRED"));
	}

	@Test
	void depositOnlyWithPartialPrepayment() {
		PaymentMethodRules rules = new PaymentMethodRules(true, PrepaymentRequirement.FULL_PREPAYMENT_REQUIRED,
				new Deposit(DepositType.FIXED, 20_000), 15, 60, 30, RECEIVER);

		assertThat(violations(rules, PaymentMethod.MANUAL_QR_TRANSFER))
			.containsExactly(new Violation("deposit", "NOT_ALLOWED"));
	}

	@Test
	void percentageDepositIsOneToTenThousandBasisPoints() {
		for (long value : List.of(1L, 5000L, 10_000L)) {
			partial(new Deposit(DepositType.PERCENTAGE, value)).validated(PaymentMethod.MANUAL_QR_TRANSFER);
		}
		for (long value : List.of(0L, -1L, 10_001L)) {
			assertThat(violations(partial(new Deposit(DepositType.PERCENTAGE, value)),
					PaymentMethod.MANUAL_QR_TRANSFER))
				.as("%d bp", value)
				.containsExactly(new Violation("deposit.value", "OUT_OF_RANGE"));
		}
	}

	@Test
	void fixedDepositIsAtLeastOneDong() {
		partial(new Deposit(DepositType.FIXED, 1)).validated(PaymentMethod.MANUAL_QR_TRANSFER);

		assertThat(violations(partial(new Deposit(DepositType.FIXED, 0)), PaymentMethod.MANUAL_QR_TRANSFER))
			.containsExactly(new Violation("deposit.value", "OUT_OF_RANGE"));
	}

	@Test
	void minutesAreAtLeastOne() {
		PaymentMethodRules rules = new PaymentMethodRules(true, PrepaymentRequirement.FULL_PREPAYMENT_REQUIRED, null,
				0, -1, 0, RECEIVER);

		assertThat(violations(rules, PaymentMethod.MANUAL_QR_TRANSFER)).containsExactly(
				new Violation("dueMinutes", "BELOW_ONE"), new Violation("reviewGraceMinutes", "BELOW_ONE"),
				new Violation("transactionTtlMinutes", "BELOW_ONE"));
	}

	@Test
	void receiverFieldsMustNotBeBlank() {
		PaymentMethodRules rules = new PaymentMethodRules(true, PrepaymentRequirement.FULL_PREPAYMENT_REQUIRED, null,
				15, 60, 30, new QrReceiver(" ", "123", "  "));

		assertThat(violations(rules, PaymentMethod.MANUAL_QR_TRANSFER)).containsExactly(
				new Violation("qrReceiver.bankCode", "BLANK"), new Violation("qrReceiver.accountName", "BLANK"));
	}

	@Test
	void receiverBankMustBeOnTheVietQrList() {
		PaymentMethodRules rules = new PaymentMethodRules(true, PrepaymentRequirement.FULL_PREPAYMENT_REQUIRED, null,
				15, 60, 30, new QrReceiver("XYZBANK", "0123456789", "NGUYEN VAN A"));

		assertThat(violations(rules, PaymentMethod.MANUAL_QR_TRANSFER))
			.containsExactly(new Violation("qrReceiver.bankCode", "NOT_SUPPORTED"));
	}

	@Test
	void payAtStoreHasNothingToPrepay() {
		PaymentMethodRules rules = new PaymentMethodRules(true, PrepaymentRequirement.PARTIAL_PREPAYMENT_REQUIRED,
				new Deposit(DepositType.FIXED, 10_000), null, null, null, RECEIVER);

		assertThat(violations(rules, PaymentMethod.PAY_AT_STORE)).containsExactly(
				new Violation("prepaymentRequirement", "NOT_ALLOWED_FOR_METHOD"),
				new Violation("deposit", "NOT_ALLOWED"), new Violation("qrReceiver", "NOT_ALLOWED_FOR_METHOD"));
	}

	@Test
	void diffListsOnlyChangedFields() {
		PaymentMethodRules changed = new PaymentMethodRules(true, PrepaymentRequirement.PARTIAL_PREPAYMENT_REQUIRED,
				new Deposit(DepositType.PERCENTAGE, 5000), 15, 60, 30, RECEIVER);

		var diff = changed.diffFrom(QR_FULL);

		assertThat(diff.get(0)).containsOnlyKeys("prepaymentRequirement", "deposit")
			.containsEntry("prepaymentRequirement", "FULL_PREPAYMENT_REQUIRED")
			.containsEntry("deposit", null);
		assertThat(diff.get(1)).containsEntry("prepaymentRequirement", "PARTIAL_PREPAYMENT_REQUIRED");
	}

	private static PaymentMethodRules partial(Deposit deposit) {
		return new PaymentMethodRules(true, PrepaymentRequirement.PARTIAL_PREPAYMENT_REQUIRED, deposit, 15, 60, 30,
				RECEIVER);
	}

	private static List<Violation> violations(PaymentMethodRules rules, PaymentMethod method) {
		try {
			rules.validated(method);
		}
		catch (RuleViolationsException ex) {
			assertThat(ex.code()).isEqualTo(PaymentErrorCode.PAYMENT_CONFIG_INVALID);
			return ex.violations();
		}
		return fail("expected PAYMENT_CONFIG_INVALID");
	}

}
