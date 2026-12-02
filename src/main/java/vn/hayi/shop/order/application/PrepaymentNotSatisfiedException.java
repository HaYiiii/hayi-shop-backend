package vn.hayi.shop.order.application;

import java.util.Map;
import java.util.UUID;

import vn.hayi.shop.order.domain.OrderErrorCode;
import vn.hayi.shop.payment.api.PaymentObligations.PrepaymentEligibility;
import vn.hayi.shop.shared.error.DomainException;

/**
 * {@code 422 PREPAYMENT_NOT_SATISFIED} with {@code requiredPrepaymentAmount}, {@code verifiedNetPaidAmount} and
 * {@code reasons[]} (API 04 §3.2, Order §7.11–§7.12).
 */
public class PrepaymentNotSatisfiedException extends DomainException {

	private final PrepaymentEligibility eligibility;

	PrepaymentNotSatisfiedException(UUID orderId, PrepaymentEligibility eligibility) {
		super(OrderErrorCode.PREPAYMENT_NOT_SATISFIED, "Order " + orderId + " is not prepaid: " + eligibility.reasons());
		this.eligibility = eligibility;
	}

	@Override
	public Map<String, Object> problemProperties() {
		return Map.of("requiredPrepaymentAmount", this.eligibility.requiredPrepaymentAmount(), "verifiedNetPaidAmount",
				this.eligibility.verifiedNetPaidAmount(), "reasons", this.eligibility.reasons());
	}

}
