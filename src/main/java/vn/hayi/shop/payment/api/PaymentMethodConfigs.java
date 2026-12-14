package vn.hayi.shop.payment.api;

import java.util.List;
import java.util.UUID;

/**
 * The payment methods a Branch offers and their rules in force (API 05 §3.5, Payment §9.5–9.8), saved or still the
 * default: what checkout shows and what Create Order applies. Read-only. Implemented by the Payment module.
 */
public interface PaymentMethodConfigs {

	/**
	 * Every configurable method of the Branch ({@code PAY_AT_STORE}, {@code MANUAL_QR_TRANSFER}), offered or not, in
	 * that order. Does not check that the Branch exists.
	 */
	List<EffectivePaymentMethod> effective(UUID branchId);

	/**
	 * What each configurable method would ask of a checkout of {@code payableAmount} (API 03 §2
	 * {@code availablePaymentMethods}), computed by Payment exactly as {@link PaymentObligations#open} will. Same
	 * order as {@link #effective}; a method not offered is kept with {@code enabled} {@code false}.
	 */
	List<PaymentQuote> quotes(UUID branchId, long payableAmount);

	/**
	 * @param paymentDueInMinutes {@code null} for {@code PAY_AT_STORE}
	 */
	record PaymentQuote(String method, boolean enabled, String prepaymentRequirement, long requiredPrepaymentAmount,
			Integer paymentDueInMinutes) {
	}

	/**
	 * One method's rules in force.
	 * @param prepaymentRequirement {@code NOT_REQUIRED}, {@code FULL_PREPAYMENT_REQUIRED} or
	 * {@code PARTIAL_PREPAYMENT_REQUIRED}
	 * @param depositType {@code FIXED} (VND) or {@code PERCENTAGE} (basis points); {@code null} unless partial
	 * @param qrReceiver {@code null} unless {@code MANUAL_QR_TRANSFER} has one
	 */
	record EffectivePaymentMethod(String method, boolean enabled, String prepaymentRequirement, String depositType,
			Long depositValue, Integer dueMinutes, Integer reviewGraceMinutes, Integer transactionTtlMinutes,
			QrReceiverInfo qrReceiver) {
	}

	/** The bank account a QR transfer pays into. */
	record QrReceiverInfo(String bankCode, String accountNo, String accountName) {
	}

}
