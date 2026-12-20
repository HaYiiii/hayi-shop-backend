package vn.hayi.shop.payment.application;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.random.RandomGenerator;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.audit.api.AuditEntry;
import vn.hayi.shop.audit.api.AuditRecorder;
import vn.hayi.shop.audit.api.AuditSource;
import vn.hayi.shop.payment.api.PaymentRefunds;
import vn.hayi.shop.payment.api.PaymentSettlements.Actor;
import vn.hayi.shop.payment.application.PaymentSettlementService.PaymentChanged;
import vn.hayi.shop.payment.domain.Payment;
import vn.hayi.shop.payment.domain.PaymentErrorCode;
import vn.hayi.shop.payment.domain.PaymentRepository;
import vn.hayi.shop.payment.domain.Refund;
import vn.hayi.shop.payment.domain.RefundMethod;
import vn.hayi.shop.payment.domain.RefundRepository;
import vn.hayi.shop.payment.domain.RefundStatus;
import vn.hayi.shop.platform.outbox.OutboxWriter;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.error.RuleViolationsException.Violation;

/**
 * Staff Refund commands (API 05 §3.4, Payment §9.9, BE #184). The Payment row is locked first, so the open Refunds
 * summed under it stay exact against a concurrent request.
 */
@Service
class PaymentRefundService implements PaymentRefunds {

	/** The Refund statuses whose amount is promised (API 05 §3.4). */
	static final Set<RefundStatus> OPEN = EnumSet.of(RefundStatus.REQUESTED, RefundStatus.APPROVED,
			RefundStatus.PROCESSING);

	private static final char[] CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();

	private final PaymentRepository payments;

	private final RefundRepository refunds;

	private final AuditRecorder audit;

	private final OutboxWriter outbox;

	private final Clock clock;

	private final RandomGenerator random = new SecureRandom();

	PaymentRefundService(PaymentRepository payments, RefundRepository refunds, AuditRecorder audit,
			OutboxWriter outbox, Clock clock) {
		this.payments = payments;
		this.refunds = refunds;
		this.audit = audit;
		this.outbox = outbox;
		this.clock = clock;
	}

	@Override
	@Transactional
	public UUID request(UUID branchId, UUID paymentId, Request input, Actor actor) {
		Instant now = this.clock.instant();
		String reasonText = trimmed(input.reasonText());
		List<Violation> violations = new ArrayList<>();
		// Decision BK1: a fixed list; ORDER_CANCELLED is the system's (G6), OTHER says why in words.
		if (!STAFF_REASON_CODES.contains(input.reasonCode())) {
			violations.add(new Violation("reasonCode", "NOT_ALLOWED"));
		}
		if (reasonText == null && "OTHER".equals(input.reasonCode())) {
			violations.add(new Violation("reasonText", "REQUIRED"));
		}
		else if (reasonText != null && reasonText.length() > Refund.REASON_TEXT_MAX) {
			violations.add(new Violation("reasonText", "TOO_LONG"));
		}
		if (!violations.isEmpty()) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED, violations);
		}
		Payment payment = lock(branchId, paymentId);
		long open = this.refunds.sumAmount(paymentId, OPEN);
		Refund refund = this.refunds.save(Refund.request(payment, open, newCode(), input.amount(),
				RefundMethod.valueOf(input.method()), input.reasonCode(), reasonText, actor.userId(), now));
		Map<String, Object> after = new LinkedHashMap<>();
		after.put("refundId", refund.getId());
		after.put("refundCode", refund.getRefundCode());
		after.put("refundStatus", refund.getStatus().name());
		after.put("amount", refund.getAmount());
		after.put("method", refund.getMethod().name());
		after.put("reasonCode", refund.getReasonCode());
		after.put("refundableBefore", payment.refundableAmount(open));
		record(payment, "REFUND_REQUEST", null, after, reasonText, actor, now);
		return refund.getId();
	}

	@Override
	@Transactional
	public void approve(UUID branchId, UUID paymentId, UUID refundId, Actor actor) {
		Instant now = this.clock.instant();
		Payment payment = lock(branchId, paymentId);
		Refund refund = refund(paymentId, refundId);
		String from = refund.getStatus().name();
		refund.approve(actor.userId(), now);
		this.refunds.save(refund);
		Map<String, Object> after = new LinkedHashMap<>();
		after.put("refundId", refundId);
		after.put("refundStatus", refund.getStatus().name());
		after.put("amount", refund.getAmount());
		// Decision G7: a self-approval is allowed, and marked for later checks.
		after.put("selfApproved", refund.isRequestedBy(actor.userId()));
		record(payment, "REFUND_APPROVE", Map.of("refundId", refundId, "refundStatus", from), after, null, actor,
				now);
	}

	@Override
	@Transactional
	public void adjust(UUID branchId, UUID paymentId, UUID refundId, long amount, String adjustReason,
			Actor actor) {
		Instant now = this.clock.instant();
		String reason = requiredReason("adjustReason", adjustReason);
		Payment payment = lock(branchId, paymentId);
		Refund refund = refund(paymentId, refundId);
		long before = refund.getAmount();
		refund.adjust(payment, this.refunds.sumAmount(paymentId, OPEN), amount, now);
		this.refunds.save(refund);
		record(payment, "REFUND_ADJUST", Map.of("refundId", refundId, "amount", before),
				Map.of("refundId", refundId, "amount", amount), reason, actor, now);
	}

	@Override
	@Transactional
	public void reject(UUID branchId, UUID paymentId, UUID refundId, String reason, Actor actor) {
		Instant now = this.clock.instant();
		String why = requiredReason("reason", reason);
		Payment payment = lock(branchId, paymentId);
		Refund refund = refund(paymentId, refundId);
		String from = refund.getStatus().name();
		refund.reject(now);
		this.refunds.save(refund);
		record(payment, "REFUND_REJECT", Map.of("refundId", refundId, "refundStatus", from),
				Map.of("refundId", refundId, "refundStatus", refund.getStatus().name(), "amount", refund.getAmount()),
				why, actor, now);
	}

	private Payment lock(UUID branchId, UUID paymentId) {
		return this.payments.lockByIdAndBranchId(paymentId, branchId)
			.orElseThrow(() -> new DomainException(PaymentErrorCode.PAYMENT_NOT_FOUND, "No Payment " + paymentId));
	}

	private Refund refund(UUID paymentId, UUID refundId) {
		return this.refunds.findByIdAndPaymentId(refundId, paymentId)
			.orElseThrow(() -> new DomainException(PaymentErrorCode.REFUND_NOT_FOUND,
					"No Refund " + refundId + " on Payment " + paymentId));
	}

	private static String requiredReason(String field, String value) {
		String trimmed = trimmed(value);
		if (trimmed == null) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED, List.of(new Violation(field, "REQUIRED")));
		}
		if (trimmed.length() > Refund.REASON_TEXT_MAX) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED, List.of(new Violation(field, "TOO_LONG")));
		}
		return trimmed;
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
		// The Payment row is not changed: its version stays, the signal tells screens to read the Refunds again.
		this.outbox.append(PaymentSettlementService.PAYMENT_CHANGED, "payment", "Payment", payment.getId(),
				new PaymentChanged(payment.getId(), payment.getOrderId(), payment.getBranchId(),
						payment.getSettlementStatus().name(), payment.getWorkflowState(),
						payment.getPaidAmount() - payment.getRefundedAmount(), payment.getVersion(), action,
						actor.userId(), now));
	}

	private static String trimmed(String value) {
		return (value == null || value.isBlank()) ? null : value.strip();
	}

	private String newCode() {
		StringBuilder code = new StringBuilder("HYRF");
		for (int i = 0; i < 8; i++) {
			code.append(CODE_ALPHABET[this.random.nextInt(CODE_ALPHABET.length)]);
		}
		return code.toString();
	}

}
