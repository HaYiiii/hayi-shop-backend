package vn.hayi.shop.payment.application;

import vn.hayi.shop.payment.api.PaymentMethodConfigs.QrReceiverInfo;

/**
 * The whole config of one method as sent (API 05 §3.5); enum names come from the contract.
 * @param orderType only {@code null} in the MVP
 * @param depositType {@code FIXED} or {@code PERCENTAGE}; {@code null} without a deposit
 */
public record PaymentMethodConfigInput(String orderType, boolean enabled, String prepaymentRequirement,
		String depositType, Long depositValue, Integer dueMinutes, Integer reviewGraceMinutes,
		Integer transactionTtlMinutes, QrReceiverInfo qrReceiver) {

}
