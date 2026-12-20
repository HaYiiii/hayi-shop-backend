package vn.hayi.shop.payment.domain;

import java.util.Map;
import java.util.UUID;

import vn.hayi.shop.shared.error.DomainException;

/**
 * {@code 422 REFUND_AMOUNT_EXCEEDS_REFUNDABLE} with {@code refundableAmount} and {@code requestedAmount} (API 05 §3.4,
 * §5, BE #200), so the screen shows the limit without computing it.
 */
public class RefundAmountExceedsRefundableException extends DomainException {

	private final long refundableAmount;

	private final long requestedAmount;

	RefundAmountExceedsRefundableException(UUID paymentId, long refundableAmount, long requestedAmount) {
		super(PaymentErrorCode.REFUND_AMOUNT_EXCEEDS_REFUNDABLE, "Refund of " + requestedAmount
				+ " exceeds the refundable " + refundableAmount + " of Payment " + paymentId);
		this.refundableAmount = refundableAmount;
		this.requestedAmount = requestedAmount;
	}

	public long refundableAmount() {
		return this.refundableAmount;
	}

	@Override
	public Map<String, Object> problemProperties() {
		return Map.of("refundableAmount", this.refundableAmount, "requestedAmount", this.requestedAmount);
	}

}
