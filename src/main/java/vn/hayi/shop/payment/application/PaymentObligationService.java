package vn.hayi.shop.payment.application;

import java.time.Clock;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.payment.api.PaymentMethodConfigs.PaymentQuote;
import vn.hayi.shop.payment.api.PaymentObligations;
import vn.hayi.shop.payment.domain.Payment;
import vn.hayi.shop.payment.domain.PaymentErrorCode;
import vn.hayi.shop.payment.domain.PaymentHoldRepository;
import vn.hayi.shop.payment.domain.PaymentMethod;
import vn.hayi.shop.payment.domain.PaymentRepository;
import vn.hayi.shop.payment.domain.PrepaymentRequirement;
import vn.hayi.shop.shared.error.DomainException;

/** Opens Payments for new Orders inside their creating transaction (T1). */
@Service
class PaymentObligationService implements PaymentObligations {

	private static final String PAY_BY_QR = "PAY_BY_QR";

	private final PaymentRepository payments;

	private final PaymentHoldRepository holds;

	private final PaymentRefundService refunds;

	private final Clock clock;

	PaymentObligationService(PaymentRepository payments, PaymentHoldRepository holds, PaymentRefundService refunds,
			Clock clock) {
		this.payments = payments;
		this.holds = holds;
		this.refunds = refunds;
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
		return this.payments.findByOrderId(orderId)
			.map(PaymentObligationService::eligibility)
			.orElseThrow(() -> new IllegalStateException("Order " + orderId + " has no Payment"));
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public PrepaymentEligibility lockedPrepaymentEligibility(UUID orderId) {
		return this.payments.lockByOrderId(orderId)
			.map(PaymentObligationService::eligibility)
			.orElseThrow(() -> new IllegalStateException("Order " + orderId + " has no Payment"));
	}

	@Override
	@Transactional(readOnly = true)
	public Map<UUID, PrepaymentEligibility> prepaymentEligibilities(Collection<UUID> orderIds) {
		if (orderIds.isEmpty()) {
			return Map.of();
		}
		Map<UUID, PrepaymentEligibility> found = new HashMap<>();
		this.payments.findByOrderIdIn(orderIds)
			.forEach(payment -> found.put(payment.getOrderId(), eligibility(payment)));
		return found;
	}

	/** Payment §9.12, from the Payment's own amounts (paid = Σ SUCCEEDED received, BI2). */
	private static PrepaymentEligibility eligibility(Payment payment) {
		return new PrepaymentEligibility(payment.getPrepaymentRequirement(), payment.getRequiredPrepaymentAmount(),
				payment.getPaidAmount() - payment.getRefundedAmount(), payment.prepaymentReasons());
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
	public ReviewCancellation reviewCancellation(UUID orderId) {
		Instant now = this.clock.instant();
		Payment payment = this.payments.lockByOrderId(orderId).orElse(null);
		if (payment == null || !payment.reviewExpired(now)) {
			return ReviewCancellation.NOT_DUE;
		}
		return this.holds
			.findByPaymentIdAndReleasedAtIsNullAndHeldUntilAfterOrderByCreatedAtAscIdAsc(payment.getId(), now)
			.isEmpty() ? ReviewCancellation.DUE : ReviewCancellation.HELD;
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public void cancelForOrder(UUID orderId) {
		Instant now = this.clock.instant();
		this.payments.lockByOrderId(orderId).ifPresent(payment -> {
			if (payment.cancelForOrder(now)) {
				this.refunds.requestForCancelledOrder(payment, now);
			}
		});
	}

}
