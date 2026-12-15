package vn.hayi.shop.payment.domain;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.error.RuleViolationsException.Violation;

/**
 * The editable rules of one payment method at one Branch (API 05 §3.5, Payment §9.5–9.8): whether it is offered, what
 * must be prepaid, the deadlines and, for {@code MANUAL_QR_TRANSFER}, the receiving account.
 * @param deposit only with {@code PARTIAL_PREPAYMENT_REQUIRED}
 * @param dueMinutes {@code paymentDueAt} = placed + this
 * @param reviewGraceMinutes how long a missed due stays in review before the Order may be cancelled
 * @param transactionTtlMinutes how long one QR transaction is valid
 */
public record PaymentMethodRules(boolean enabled, PrepaymentRequirement prepaymentRequirement, Deposit deposit,
		Integer dueMinutes, Integer reviewGraceMinutes, Integer transactionTtlMinutes, QrReceiver qrReceiver) {

	private static final PaymentMethodRules PAY_AT_STORE_DEFAULTS = new PaymentMethodRules(true,
			PrepaymentRequirement.NOT_REQUIRED, null, null, null, null, null);

	/** Off until the Owner sets a receiver; the deadlines are the API 05 §3.5 example. */
	private static final PaymentMethodRules QR_DEFAULTS = new PaymentMethodRules(false,
			PrepaymentRequirement.FULL_PREPAYMENT_REQUIRED, null, 15, 60, 30, null);

	/**
	 * What a Branch has before its first save (user decision 2026-12-14): {@code PAY_AT_STORE} offered with nothing to
	 * prepay, {@code MANUAL_QR_TRANSFER} not offered.
	 */
	public static PaymentMethodRules defaultsFor(PaymentMethod method) {
		return switch (method) {
			case PAY_AT_STORE -> PAY_AT_STORE_DEFAULTS;
			case MANUAL_QR_TRANSFER -> QR_DEFAULTS;
			case COD -> throw new IllegalArgumentException("COD is not configurable in the MVP");
		};
	}

	/**
	 * Every violation at once, in field order.
	 * @throws RuleViolationsException {@code PAYMENT_CONFIG_INVALID}
	 */
	public PaymentMethodRules validated(PaymentMethod method) {
		List<Violation> violations = new ArrayList<>();
		boolean payAtStore = method == PaymentMethod.PAY_AT_STORE;
		if (payAtStore && this.prepaymentRequirement != PrepaymentRequirement.NOT_REQUIRED) {
			violations.add(new Violation("prepaymentRequirement", "NOT_ALLOWED_FOR_METHOD"));
		}
		checkDeposit(!payAtStore && this.prepaymentRequirement == PrepaymentRequirement.PARTIAL_PREPAYMENT_REQUIRED,
				violations);
		boolean qrOffered = method == PaymentMethod.MANUAL_QR_TRANSFER && this.enabled;
		minutes(this.dueMinutes, "dueMinutes", qrOffered, violations);
		minutes(this.reviewGraceMinutes, "reviewGraceMinutes", qrOffered, violations);
		minutes(this.transactionTtlMinutes, "transactionTtlMinutes", qrOffered, violations);
		checkReceiver(payAtStore, qrOffered, violations);
		if (!violations.isEmpty()) {
			throw new RuleViolationsException(PaymentErrorCode.PAYMENT_CONFIG_INVALID, violations);
		}
		return this;
	}

	/** @param partial a partial prepayment the method can take: the deposit is required, otherwise refused */
	private void checkDeposit(boolean partial, List<Violation> violations) {
		if (this.deposit == null) {
			if (partial) {
				violations.add(new Violation("deposit", "REQUIRED"));
			}
			return;
		}
		if (!partial) {
			violations.add(new Violation("deposit", "NOT_ALLOWED"));
			return;
		}
		long max = (this.deposit.type() == DepositType.PERCENTAGE) ? Deposit.FULL_BASIS_POINTS : Long.MAX_VALUE;
		if (this.deposit.value() < 1 || this.deposit.value() > max) {
			violations.add(new Violation("deposit.value", "OUT_OF_RANGE"));
		}
	}

	private void checkReceiver(boolean payAtStore, boolean qrOffered, List<Violation> violations) {
		if (this.qrReceiver == null) {
			if (qrOffered) {
				violations.add(new Violation("qrReceiver", "REQUIRED"));
			}
			return;
		}
		if (payAtStore) {
			violations.add(new Violation("qrReceiver", "NOT_ALLOWED_FOR_METHOD"));
			return;
		}
		notBlank(this.qrReceiver.bankCode(), "qrReceiver.bankCode", violations);
		if (this.qrReceiver.bankCode() != null && !this.qrReceiver.bankCode().isBlank()
				&& VietQrBank.of(this.qrReceiver.bankCode()).isEmpty()) {
			// A QR to a bank outside the list could not be built (BE #159).
			violations.add(new Violation("qrReceiver.bankCode", "NOT_SUPPORTED"));
		}
		notBlank(this.qrReceiver.accountNo(), "qrReceiver.accountNo", violations);
		notBlank(this.qrReceiver.accountName(), "qrReceiver.accountName", violations);
	}

	private static void minutes(Integer value, String field, boolean required, List<Violation> violations) {
		if (value == null) {
			if (required) {
				violations.add(new Violation(field, "REQUIRED"));
			}
		}
		else if (value < 1) {
			violations.add(new Violation(field, "BELOW_ONE"));
		}
	}

	private static void notBlank(String value, String field, List<Violation> violations) {
		if (value == null || value.isBlank()) {
			violations.add(new Violation(field, "BLANK"));
		}
	}

	/**
	 * What must be prepaid of {@code payableAmount} (Payment §9.6), in whole VND: all of it, a fixed deposit, or a
	 * percentage rounded up so the shop never gets less than its share; never more than {@code payableAmount}.
	 */
	public long requiredPrepayment(long payableAmount) {
		long required = switch (this.prepaymentRequirement) {
			case NOT_REQUIRED -> 0;
			case FULL_PREPAYMENT_REQUIRED -> payableAmount;
			case PARTIAL_PREPAYMENT_REQUIRED -> (this.deposit.type() == DepositType.FIXED) ? this.deposit.value()
					: BigInteger.valueOf(payableAmount)
						.multiply(BigInteger.valueOf(this.deposit.value()))
						.add(BigInteger.valueOf(Deposit.FULL_BASIS_POINTS - 1))
						.divide(BigInteger.valueOf(Deposit.FULL_BASIS_POINTS))
						.longValueExact();
		};
		return Math.min(required, payableAmount);
	}

	/** The fields whose value differs from {@code previous}, by API name: {@code [old, new]} maps for Audit. */
	public List<Map<String, Object>> diffFrom(PaymentMethodRules previous) {
		Map<String, Object> before = previous.asMap();
		Map<String, Object> after = asMap();
		Map<String, Object> oldValues = new LinkedHashMap<>();
		Map<String, Object> newValues = new LinkedHashMap<>();
		after.forEach((field, value) -> {
			if (!Objects.equals(before.get(field), value)) {
				oldValues.put(field, before.get(field));
				newValues.put(field, value);
			}
		});
		return List.of(oldValues, newValues);
	}

	private Map<String, Object> asMap() {
		Map<String, Object> values = new LinkedHashMap<>();
		values.put("isEnabled", this.enabled);
		values.put("prepaymentRequirement", this.prepaymentRequirement.name());
		values.put("deposit", (this.deposit != null)
				? Map.of("type", this.deposit.type().name(), "value", this.deposit.value()) : null);
		values.put("dueMinutes", this.dueMinutes);
		values.put("reviewGraceMinutes", this.reviewGraceMinutes);
		values.put("transactionTtlMinutes", this.transactionTtlMinutes);
		values.put("qrReceiver",
				(this.qrReceiver != null) ? Map.of("bankCode", this.qrReceiver.bankCode(), "accountNo",
						this.qrReceiver.accountNo(), "accountName", this.qrReceiver.accountName()) : null);
		return values;
	}

}
