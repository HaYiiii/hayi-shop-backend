package vn.hayi.shop.payment.application;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.audit.api.AuditEntry;
import vn.hayi.shop.audit.api.AuditRecorder;
import vn.hayi.shop.audit.api.AuditSource;
import vn.hayi.shop.payment.api.PaymentHolds;
import vn.hayi.shop.payment.api.PaymentSettlements.Actor;
import vn.hayi.shop.payment.application.PaymentSettlementService.PaymentChanged;
import vn.hayi.shop.payment.domain.Payment;
import vn.hayi.shop.payment.domain.PaymentErrorCode;
import vn.hayi.shop.payment.domain.PaymentHold;
import vn.hayi.shop.payment.domain.PaymentHoldRepository;
import vn.hayi.shop.payment.domain.PaymentRepository;
import vn.hayi.shop.platform.outbox.OutboxWriter;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.error.RuleViolationsException.Violation;

/** Staff holds (API 05 §3.3, Decision BJ5–BJ6), serialised with the auto-cancel job by the Payment row lock. */
@Service
class PaymentHoldService implements PaymentHolds {

	private final PaymentRepository payments;

	private final PaymentHoldRepository holds;

	private final AuditRecorder audit;

	private final OutboxWriter outbox;

	private final Clock clock;

	PaymentHoldService(PaymentRepository payments, PaymentHoldRepository holds, AuditRecorder audit,
			OutboxWriter outbox, Clock clock) {
		this.payments = payments;
		this.holds = holds;
		this.audit = audit;
		this.outbox = outbox;
		this.clock = clock;
	}

	@Override
	@Transactional
	public UUID place(UUID branchId, UUID paymentId, String reason, Instant holdUntil, Actor actor) {
		Instant now = this.clock.instant();
		String trimmed = (reason != null) ? reason.strip() : "";
		List<Violation> violations = new ArrayList<>();
		if (trimmed.isEmpty()) {
			violations.add(new Violation("reason", "REQUIRED"));
		}
		else if (trimmed.length() > PaymentHold.REASON_MAX) {
			violations.add(new Violation("reason", "TOO_LONG"));
		}
		if (holdUntil == null || !holdUntil.isAfter(now)) {
			violations.add(new Violation("holdUntil", "MUST_BE_FUTURE"));
		}
		if (!violations.isEmpty()) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED, violations);
		}
		Payment payment = lock(branchId, paymentId);
		payment.requireHoldable();
		PaymentHold hold = this.holds.save(PaymentHold.place(paymentId, trimmed, holdUntil, actor.userId(), now));
		Map<String, Object> after = new LinkedHashMap<>();
		after.put("holdId", hold.getId());
		after.put("holdUntil", holdUntil.toString());
		record(payment, "PAYMENT_HOLD", null, after, trimmed, actor, now);
		return hold.getId();
	}

	@Override
	@Transactional
	public void release(UUID branchId, UUID paymentId, UUID holdId, Actor actor) {
		Instant now = this.clock.instant();
		Payment payment = lock(branchId, paymentId);
		PaymentHold hold = this.holds.findByIdAndPaymentId(holdId, paymentId)
			.orElseThrow(() -> new DomainException(PaymentErrorCode.PAYMENT_HOLD_NOT_FOUND,
					"No hold " + holdId + " on Payment " + paymentId));
		if (!hold.release(actor.userId(), now)) {
			return;
		}
		this.holds.save(hold);
		record(payment, "PAYMENT_HOLD_RELEASE", Map.of("holdId", holdId, "holdUntil", hold.getHeldUntil().toString()),
				Map.of("holdId", holdId, "releasedAt", now.toString()), null, actor, now);
	}

	private Payment lock(UUID branchId, UUID paymentId) {
		return this.payments.lockByIdAndBranchId(paymentId, branchId)
			.orElseThrow(() -> new DomainException(PaymentErrorCode.PAYMENT_NOT_FOUND, "No Payment " + paymentId));
	}

	private void record(Payment payment, String action, Map<String, Object> before, Map<String, Object> after,
			String reason, Actor actor, Instant now) {
		this.audit.record(AuditEntry
			.of(ActorContext.staff(actor.userId(), null), AuditSource.BACKOFFICE_WEB, action, "Payment",
					payment.getId())
			.withBranch(payment.getBranchId())
			.withOldValue(before)
			.withNewValue(after)
			.withReason(reason)
			.withClient(actor.ipAddress(), actor.userAgent()));
		// The queue and the Board refresh on it (STAFF_HOLD, Decision BH2 / BJ7).
		this.outbox.append(PaymentSettlementService.PAYMENT_CHANGED, "payment", "Payment", payment.getId(),
				new PaymentChanged(payment.getId(), payment.getOrderId(), payment.getBranchId(),
						payment.getSettlementStatus().name(), payment.getWorkflowState(),
						payment.getPaidAmount() - payment.getRefundedAmount(), payment.getVersion(), action,
						actor.userId(), now));
	}

}
