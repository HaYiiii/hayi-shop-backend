package vn.hayi.shop.payment.application;

import java.time.Clock;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.payment.api.PaymentObligations;
import vn.hayi.shop.payment.domain.Payment;
import vn.hayi.shop.payment.domain.PaymentRepository;

/** Opens Payments for new Orders inside their creating transaction (T1). */
@Service
class PaymentObligationService implements PaymentObligations {

	private final PaymentRepository payments;

	private final Clock clock;

	PaymentObligationService(PaymentRepository payments, Clock clock) {
		this.payments = payments;
		this.clock = clock;
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public PaymentSummary openPayAtStore(UUID orderId, UUID branchId, UUID payerCustomerId, long payableAmount) {
		Payment payment = this.payments
			.save(Payment.payAtStore(orderId, branchId, payerCustomerId, payableAmount, this.clock.instant()));
		return new PaymentSummary(payment.getId(), payment.getPaymentMethod().name(),
				payment.getSettlementStatus().name(), payment.getRequiredPrepaymentAmount(), payment.getPaymentDueAt());
	}

	@Override
	@Transactional(readOnly = true)
	public PrepaymentEligibility prepaymentEligibility(UUID orderId) {
		// PAY_AT_STORE only (Decision BA5, S6): nothing to prepay. S7 adds MANUAL_QR_TRANSFER's verified amount.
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
