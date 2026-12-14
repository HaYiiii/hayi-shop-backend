package vn.hayi.shop.payment.application;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.payment.api.PaymentObligations;
import vn.hayi.shop.payment.domain.Payment;
import vn.hayi.shop.payment.domain.PaymentErrorCode;
import vn.hayi.shop.payment.domain.PaymentMethod;
import vn.hayi.shop.payment.domain.PaymentMethodRules;
import vn.hayi.shop.payment.domain.PaymentRepository;
import vn.hayi.shop.shared.error.DomainException;

/** Opens Payments for new Orders inside their creating transaction (T1). */
@Service
class PaymentObligationService implements PaymentObligations {

	private static final String PAY_BY_QR = "PAY_BY_QR";

	private final PaymentRepository payments;

	private final PaymentMethodConfigService configs;

	private final Clock clock;

	PaymentObligationService(PaymentRepository payments, PaymentMethodConfigService configs, Clock clock) {
		this.payments = payments;
		this.configs = configs;
		this.clock = clock;
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public PaymentSummary open(UUID orderId, UUID branchId, UUID payerCustomerId, String method, long payableAmount) {
		PaymentMethod chosen = PaymentMethodConfigService.CONFIGURABLE.stream()
			.filter(candidate -> candidate.name().equals(method))
			.findFirst()
			.orElseThrow(() -> notAvailable(method, branchId));
		PaymentMethodRules rules = this.configs.rulesInForce(branchId).get(chosen);
		if (!rules.enabled()) {
			throw notAvailable(method, branchId);
		}
		Payment payment = this.payments.save(
				Payment.open(orderId, branchId, payerCustomerId, chosen, rules, payableAmount, this.clock.instant()));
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
		// The verified QR amount arrives with verification (BE #162) and the real guard with BE #163.
		return this.payments.findByOrderId(orderId)
			.map(payment -> new PrepaymentEligibility(payment.getRequiredPrepaymentAmount() == 0,
					payment.getRequiredPrepaymentAmount(), payment.getPaidAmount() - payment.getRefundedAmount(),
					(payment.getRequiredPrepaymentAmount() == 0) ? List.of() : List.of("PREPAYMENT_REQUIRED")))
			.orElseThrow(() -> new IllegalStateException("Order " + orderId + " has no Payment"));
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public void cancelForOrder(UUID orderId) {
		this.payments.findByOrderId(orderId)
			.ifPresent(payment -> payment.cancelUncollected(this.clock.instant()));
	}

}
