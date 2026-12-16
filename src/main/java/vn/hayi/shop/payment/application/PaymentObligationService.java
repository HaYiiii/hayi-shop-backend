package vn.hayi.shop.payment.application;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.payment.api.PaymentMethodConfigs.PaymentQuote;
import vn.hayi.shop.payment.api.PaymentObligations;
import vn.hayi.shop.payment.domain.Payment;
import vn.hayi.shop.payment.domain.PaymentErrorCode;
import vn.hayi.shop.payment.domain.PaymentMethod;
import vn.hayi.shop.payment.domain.PaymentRepository;
import vn.hayi.shop.payment.domain.PrepaymentRequirement;
import vn.hayi.shop.shared.error.DomainException;

/** Opens Payments for new Orders inside their creating transaction (T1). */
@Service
class PaymentObligationService implements PaymentObligations {

	private static final String PAY_BY_QR = "PAY_BY_QR";

	private final PaymentRepository payments;

	private final Clock clock;

	PaymentObligationService(PaymentRepository payments, Clock clock) {
		this.payments = payments;
		this.clock = clock;
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public PaymentSummary open(UUID orderId, UUID branchId, UUID payerCustomerId, PaymentQuote quote,
			long payableAmount) {
		PaymentMethod chosen = PaymentMethodConfigService.CONFIGURABLE.stream()
			.filter(candidate -> candidate.name().equals(quote.method()))
			.findFirst()
			.orElseThrow(() -> notAvailable(quote.method(), branchId));
		if (!quote.enabled()) {
			throw notAvailable(quote.method(), branchId);
		}
		// The rule quoted in this request, not a second read of the config (BE #169).
		Payment payment = this.payments.save(Payment.open(orderId, branchId, payerCustomerId, chosen,
				PrepaymentRequirement.valueOf(quote.prepaymentRequirement()), quote.requiredPrepaymentAmount(),
				quote.paymentDueInMinutes(), payableAmount, this.clock.instant()));
		return new PaymentSummary(payment.getId(), chosen.name(), payment.getSettlementStatus().name(),
				payment.getRequiredPrepaymentAmount(), payment.getPaymentDueAt(),
				(chosen == PaymentMethod.MANUAL_QR_TRANSFER) ? PAY_BY_QR : null);
	}

	private static DomainException notAvailable(String method, UUID branchId) {
		return new DomainException(PaymentErrorCode.PAYMENT_METHOD_NOT_AVAILABLE,
				"Branch " + branchId + " does not offer " + method);
	}

	@Override
	@Transactional(readOnly = true)
	public PrepaymentEligibility prepaymentEligibility(UUID orderId) {
		// Payment §9.12 through the one rule Staff verification also answers with (BE #162); BE #163 adds the rest.
		return this.payments.findByOrderId(orderId)
			.map(payment -> new PrepaymentEligibility(payment.prepaymentSatisfied(),
					payment.getRequiredPrepaymentAmount(), payment.getPaidAmount() - payment.getRefundedAmount(),
					payment.prepaymentSatisfied() ? List.of() : List.of("PREPAYMENT_REQUIRED")))
			.orElseThrow(() -> new IllegalStateException("Order " + orderId + " has no Payment"));
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean holdsVerifiedMoney(UUID orderId) {
		return this.payments.lockByOrderId(orderId)
			.map(payment -> payment.getPaidAmount() - payment.getRefundedAmount() > 0)
			.orElse(false);
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public void cancelForOrder(UUID orderId) {
		this.payments.findByOrderId(orderId)
			.ifPresent(payment -> payment.cancelUncollected(this.clock.instant()));
	}

}
