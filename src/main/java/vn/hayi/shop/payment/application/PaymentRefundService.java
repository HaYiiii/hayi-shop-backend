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
import vn.hayi.shop.payment.domain.PaymentMethod;
import vn.hayi.shop.payment.domain.PaymentRepository;
import vn.hayi.shop.payment.domain.PaymentTransactionRepository;
import vn.hayi.shop.payment.domain.Refund;
import vn.hayi.shop.payment.domain.RefundMethod;
import vn.hayi.shop.payment.domain.RefundRepository;
import vn.hayi.shop.payment.domain.RefundStatus;
import vn.hayi.shop.payment.domain.TransactionStatus;
import vn.hayi.shop.platform.outbox.OutboxWriter;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.error.RuleViolationsException.Violation;
import vn.hayi.shop.storage.api.StoredObjectInfo;
import vn.hayi.shop.storage.api.StoredObjects;

/**
 * Staff Refund commands (API 05 §3.4, Payment §9.9, BE #184). The Payment row is locked first, so the open Refunds
 * summed under it stay exact against a concurrent request.
 */
@Service
class PaymentRefundService implements PaymentRefunds {

	/** The Refund statuses whose amount is promised (API 05 §3.4). */
	static final Set<RefundStatus> OPEN = EnumSet.of(RefundStatus.REQUESTED, RefundStatus.APPROVED,
			RefundStatus.PROCESSING);

	/** Outbox event type of a Refund paid back (AGGREGATE-MAP: Loyalty, Report, Notification consume it later). */
	static final String REFUND_COMPLETED = "RefundCompleted";

	private static final char[] CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();

	private final PaymentRepository payments;

	private final RefundRepository refunds;

	private final PaymentTransactionRepository transactions;

	private final StoredObjects storedObjects;

	private final AuditRecorder audit;

	private final OutboxWriter outbox;

	private final Clock clock;

	private final RandomGenerator random = new SecureRandom();

	PaymentRefundService(PaymentRepository payments, RefundRepository refunds,
			PaymentTransactionRepository transactions, StoredObjects storedObjects, AuditRecorder audit,
			OutboxWriter outbox, Clock clock) {
		this.payments = payments;
		this.refunds = refunds;
		this.transactions = transactions;
		this.storedObjects = storedObjects;
		this.audit = audit;
		this.outbox = outbox;
		this.clock = clock;
	}

	/**
	 * The payload of {@code RefundCompleted} (Decision BK7): Report books it on {@code completedAt} (Report §15.4).
	 */
	record RefundCompleted(UUID refundId, String refundCode, UUID paymentId, UUID orderId, UUID branchId, long amount,
			long refundedAmount, String settlementStatus, Instant completedAt) {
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
	public void approve(UUID branchId, UUID paymentId, UUID refundId, ExpectedVersion expected, Actor actor) {
		Instant now = this.clock.instant();
		Payment payment = lock(branchId, paymentId, expected);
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
	public void adjust(UUID branchId, UUID paymentId, UUID refundId, Long amount, String method, String adjustReason,
			ExpectedVersion expected, Actor actor) {
		Instant now = this.clock.instant();
		if (amount == null && method == null) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new Violation("amount", "REQUIRED")));
		}
		String reason = requiredReason("adjustReason", adjustReason);
		Payment payment = lock(branchId, paymentId, expected);
		Refund refund = refund(paymentId, refundId);
		Map<String, Object> before = new LinkedHashMap<>();
		before.put("refundId", refundId);
		before.put("amount", refund.getAmount());
		before.put("method", refund.getMethod().name());
		refund.adjust(payment, this.refunds.sumAmount(paymentId, OPEN),
				(amount != null) ? amount : refund.getAmount(),
				(method != null) ? RefundMethod.valueOf(method) : refund.getMethod(), now);
		this.refunds.save(refund);
		Map<String, Object> after = new LinkedHashMap<>();
		after.put("refundId", refundId);
		after.put("amount", refund.getAmount());
		after.put("method", refund.getMethod().name());
		record(payment, "REFUND_ADJUST", before, after, reason, actor, now);
	}

	@Override
	@Transactional
	public void reject(UUID branchId, UUID paymentId, UUID refundId, String reason, ExpectedVersion expected,
			Actor actor) {
		Instant now = this.clock.instant();
		String why = requiredReason("reason", reason);
		Payment payment = lock(branchId, paymentId, expected);
		Refund refund = refund(paymentId, refundId);
		String from = refund.getStatus().name();
		refund.reject(now);
		this.refunds.save(refund);
		record(payment, "REFUND_REJECT", Map.of("refundId", refundId, "refundStatus", from),
				Map.of("refundId", refundId, "refundStatus", refund.getStatus().name(), "amount", refund.getAmount()),
				why, actor, now);
	}

	@Override
	@Transactional
	public void startProcessing(UUID branchId, UUID paymentId, UUID refundId, ExpectedVersion expected,
			Actor actor) {
		Instant now = this.clock.instant();
		Payment payment = lock(branchId, paymentId, expected);
		Refund refund = refund(paymentId, refundId);
		String from = refund.getStatus().name();
		refund.startProcessing(now);
		this.refunds.save(refund);
		record(payment, "REFUND_START_PROCESSING", Map.of("refundId", refundId, "refundStatus", from),
				Map.of("refundId", refundId, "refundStatus", refund.getStatus().name(), "amount", refund.getAmount()),
				null, actor, now);
	}

	@Override
	@Transactional
	public void complete(UUID branchId, UUID paymentId, UUID refundId, Completion input,
			ExpectedVersion expected, Actor actor) {
		Instant now = this.clock.instant();
		String reference = trimmed(input.providerReference());
		if (reference != null && reference.length() > Refund.PROVIDER_REFERENCE_MAX) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new Violation("providerReference", "TOO_LONG")));
		}
		Payment payment = lock(branchId, paymentId, expected);
		Refund refund = refund(paymentId, refundId);
		// A Refund past PROCESSING answers 409 from complete(), not a complaint about its (already linked) evidence.
		if (refund.getStatus() == RefundStatus.PROCESSING) {
			if (reference == null && refund.getMethod() == RefundMethod.MANUAL_BANK_TRANSFER) {
				// Decision BK7: a bank transfer back has the bank's reference; cash may have none.
				throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
						List.of(new Violation("providerReference", "REQUIRED")));
			}
			requireUsableEvidence(input.evidenceObjectId());
		}
		String from = refund.getStatus().name();
		long refundedBefore = payment.getRefundedAmount();
		String settlementBefore = payment.getSettlementStatus().name();
		refund.complete(payment, reference, input.evidenceObjectId(), now);
		this.refunds.save(refund);
		Map<String, Object> before = new LinkedHashMap<>();
		before.put("refundId", refundId);
		before.put("refundStatus", from);
		before.put("refundedAmount", refundedBefore);
		before.put("settlementStatus", settlementBefore);
		Map<String, Object> after = new LinkedHashMap<>();
		after.put("refundId", refundId);
		after.put("refundStatus", refund.getStatus().name());
		after.put("amount", refund.getAmount());
		after.put("providerReference", reference);
		after.put("evidenceObjectId", input.evidenceObjectId());
		after.put("refundedAmount", payment.getRefundedAmount());
		after.put("settlementStatus", payment.getSettlementStatus().name());
		record(payment, "REFUND_COMPLETE", before, after, null, actor, now);
		this.outbox.append(REFUND_COMPLETED, "payment", "Payment", payment.getId(),
				new RefundCompleted(refundId, refund.getRefundCode(), payment.getId(), payment.getOrderId(),
						payment.getBranchId(), refund.getAmount(), payment.getRefundedAmount(),
						payment.getSettlementStatus().name(), now));
	}

	@Override
	@Transactional
	public void fail(UUID branchId, UUID paymentId, UUID refundId, String reason, ExpectedVersion expected,
			Actor actor) {
		Instant now = this.clock.instant();
		String why = requiredReason("reason", reason);
		Payment payment = lock(branchId, paymentId, expected);
		Refund refund = refund(paymentId, refundId);
		String from = refund.getStatus().name();
		refund.fail(why, now);
		this.refunds.save(refund);
		record(payment, "REFUND_FAIL", Map.of("refundId", refundId, "refundStatus", from),
				Map.of("refundId", refundId, "refundStatus", refund.getStatus().name(), "amount", refund.getAmount()),
				why, actor, now);
	}

	/**
	 * Unknown, not refund evidence, not {@code ACTIVE}, or already on a Refund: one answer (Decision BK7). Read under
	 * a shared lock until the link commits, so the unlinked-evidence cleanup cannot remove it in between (BE #182).
	 */
	private void requireUsableEvidence(UUID evidenceObjectId) {
		boolean usable = evidenceObjectId != null && this.storedObjects.findForUse(evidenceObjectId)
			.filter(info -> info.purpose() == StoredObjectInfo.Purpose.REFUND_EVIDENCE)
			.filter(StoredObjectInfo::isActive)
			.isPresent() && !this.refunds.existsByEvidenceObjectId(evidenceObjectId);
		if (!usable) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new Violation("evidenceObjectId", "NOT_USABLE")));
		}
	}

	private Payment lock(UUID branchId, UUID paymentId) {
		return this.payments.lockByIdAndBranchId(paymentId, branchId)
			.orElseThrow(() -> new DomainException(PaymentErrorCode.PAYMENT_NOT_FOUND, "No Payment " + paymentId));
	}

	/**
	 * The Payment locked, then checked against {@code If-Match} (BE #205, O5): a stale version answers
	 * {@code VERSION_CONFLICT} before anything changes.
	 */
	private Payment lock(UUID branchId, UUID paymentId, ExpectedVersion expected) {
		Payment payment = lock(branchId, paymentId);
		if (expected != null) {
			expected.verify(payment.getVersion());
		}
		return payment;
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

	/**
	 * Decision G6: the Order of {@code payment} was cancelled while it held verified money, so a Refund
	 * {@code REQUESTED} of everything still refundable is made by the system ({@code reasonCode = ORDER_CANCELLED},
	 * no requesting user), for Staff to adjust and approve (BK5: never rejected). Nothing refundable left → none.
	 * Runs in the cancelling transaction with the Payment row locked.
	 * <p>
	 * {@code method} (API 05 §3.4): {@code MANUAL_BANK_TRANSFER} when any of the money came in by bank transfer,
	 * otherwise {@code CASH}.
	 */
	void requestForCancelledOrder(Payment payment, Instant now) {
		requestForCancelledOrder(payment, Long.MAX_VALUE, now);
	}

	/**
	 * Decision BR3: a transfer of the cancelled Order verified late gives back the amount just received (API 05 §3.2),
	 * never more: what Staff kept of the earlier money (BK8) stays kept. Nothing refundable left → none.
	 */
	void requestForLateTransfer(Payment payment, long received, Instant now) {
		requestForCancelledOrder(payment, received, now);
	}

	private void requestForCancelledOrder(Payment payment, long atMost, Instant now) {
		long open = this.refunds.sumAmount(payment.getId(), OPEN);
		long amount = Math.min(atMost, payment.refundableAmount(open));
		if (amount <= 0) {
			return;
		}
		RefundMethod method = this.transactions.findByPaymentIdOrderByCreatedAtAscIdAsc(payment.getId())
			.stream()
			.anyMatch(t -> t.getStatus() == TransactionStatus.SUCCEEDED
					&& t.getMethod() == PaymentMethod.MANUAL_QR_TRANSFER)
				? RefundMethod.MANUAL_BANK_TRANSFER : RefundMethod.CASH;
		Refund refund = this.refunds.save(
				Refund.request(payment, open, newCode(), amount, method, ORDER_CANCELLED, null, null, now));
		Map<String, Object> after = new LinkedHashMap<>();
		after.put("refundId", refund.getId());
		after.put("refundCode", refund.getRefundCode());
		after.put("refundStatus", refund.getStatus().name());
		after.put("amount", refund.getAmount());
		after.put("method", refund.getMethod().name());
		after.put("reasonCode", refund.getReasonCode());
		after.put("refundableBefore", amount);
		write(payment, "REFUND_REQUEST",
				AuditEntry.of(ActorContext.system(), AuditSource.SYSTEM, "REFUND_REQUEST", "Payment", payment.getId())
					.withBranch(payment.getBranchId())
					.withNewValue(after),
				null, now);
	}

	private void record(Payment payment, String action, Map<String, Object> before, Map<String, Object> after,
			String reason, Actor actor, Instant now) {
		write(payment, action,
				AuditEntry
					.of(ActorContext.staff(actor.userId(), null), AuditSource.BACKOFFICE_WEB, action, "Payment",
							payment.getId())
					.withBranch(payment.getBranchId())
					.withOldValue(before)
					.withNewValue(after)
					.withReason(reason)
					.withClient(actor.ipAddress(), actor.userAgent()),
				actor.userId(), now);
	}

	private void write(Payment payment, String action, AuditEntry entry, UUID actorUserId, Instant now) {
		// Decision BK7: every Refund change writes the Payment row; flushed so the event carries the new version.
		payment.refundsChanged(now);
		this.payments.saveAndFlush(payment);
		this.audit.record(entry);
		this.outbox.append(PaymentSettlementService.PAYMENT_CHANGED, "payment", "Payment", payment.getId(),
				new PaymentChanged(payment.getId(), payment.getOrderId(), payment.getBranchId(),
						payment.getSettlementStatus().name(), payment.getWorkflowState(),
						payment.getPaidAmount() - payment.getRefundedAmount(), payment.getVersion(), action,
						actorUserId, now));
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
