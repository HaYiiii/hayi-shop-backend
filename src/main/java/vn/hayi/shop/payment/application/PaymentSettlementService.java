package vn.hayi.shop.payment.application;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.random.RandomGenerator;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.audit.api.AuditEntry;
import vn.hayi.shop.audit.api.AuditRecorder;
import vn.hayi.shop.audit.api.AuditSource;
import vn.hayi.shop.payment.api.PaymentSettlements;
import vn.hayi.shop.payment.domain.Payment;
import vn.hayi.shop.payment.domain.PaymentErrorCode;
import vn.hayi.shop.payment.domain.PaymentMethod;
import vn.hayi.shop.payment.domain.PaymentRepository;
import vn.hayi.shop.payment.domain.PaymentTransaction;
import vn.hayi.shop.payment.domain.PaymentTransactionRepository;
import vn.hayi.shop.payment.domain.TransactionStatus;
import vn.hayi.shop.platform.outbox.OutboxWriter;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.error.RuleViolationsException.Violation;

/**
 * Staff verify, reject and collect (API 05 §3.2, Payment §9.7, §9.11, Decision BD1, BI, BE #162). The Payment row is
 * locked first, so two commands on one Payment run one after the other and amounts stay exact; the caller's
 * transaction is {@code READ_COMMITTED} so the second sees what the first committed.
 */
@Service
class PaymentSettlementService implements PaymentSettlements {

	/** The outbox event of every change Staff make to a Payment (Decision BI11). */
	static final String PAYMENT_CHANGED = "PaymentChanged";

	/** The unique key that backs the reference dedup (ERD 09). */
	private static final String REFERENCE_KEY = "uk_pay_payment_transaction__method_reference";

	private static final char[] CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();

	private final PaymentRepository payments;

	private final PaymentTransactionRepository transactions;

	private final AuditRecorder audit;

	private final OutboxWriter outbox;

	private final Clock clock;

	private final PaymentRefundService refunds;

	private final RandomGenerator random = new SecureRandom();

	PaymentSettlementService(PaymentRepository payments, PaymentTransactionRepository transactions,
			AuditRecorder audit, OutboxWriter outbox, Clock clock, PaymentRefundService refunds) {
		this.refunds = refunds;
		this.payments = payments;
		this.transactions = transactions;
		this.audit = audit;
		this.outbox = outbox;
		this.clock = clock;
	}

	/** The payload of {@code PaymentChanged}: enough for a listener to address its signal (API 15 §4). */
	record PaymentChanged(UUID paymentId, UUID orderId, UUID branchId, String settlementStatus, String workflowState,
			long verifiedNetPaidAmount, long version, String change, UUID actorUserId, Instant occurredAt) {
	}

	@Override
	@Transactional
	public void verify(UUID branchId, UUID paymentId, UUID transactionId, Verify input, Actor actor) {
		Instant now = this.clock.instant();
		Payment payment = lock(branchId, paymentId);
		Map<String, Object> before = snapshot(payment);
		PaymentTransaction transaction = transaction(paymentId, transactionId);
		String from = transaction.getStatus().name();
		String reference = trimmed(input.providerReference());
		if (reference == null) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new Violation("providerReference", "REQUIRED")));
		}
		// Before the change: the query flushes, and must not find this transaction's own new reference.
		requireUnusedReference(PaymentMethod.MANUAL_QR_TRANSFER, reference);
		boolean late = payment.isOrderCancelled();
		if (late) {
			requireReported(transaction);
		}
		transaction.verify(input.receivedAmount(), reference, actor.userId(), now);
		save(transaction);
		if (late) {
			payment.receivedAfterCancel(input.receivedAmount(), stillReported(paymentId, transactionId), now);
		}
		else {
			payment.received(input.receivedAmount(), stillReported(paymentId, transactionId), now);
		}
		finish(payment, "PAYMENT_VERIFY", before, transactionId, from, transaction, input.note(), actor, now,
				Map.of("receivedAmount", input.receivedAmount(), "expectedAmount", transaction.getAmount(),
						"providerReference", reference));
		if (late) {
			// Decision BR3: the Order is cancelled, so the money goes back as in G6 (system Refund REQUESTED).
			this.refunds.requestForLateTransfer(payment, input.receivedAmount(), now);
		}
	}

	/** Decision BR3: on a cancelled Payment only a transfer the Customer reported can still be settled. */
	private static void requireReported(PaymentTransaction transaction) {
		if (transaction.getStatus() != TransactionStatus.CUSTOMER_REPORTED) {
			throw new DomainException(PaymentErrorCode.PAYMENT_TRANSACTION_INVALID_STATE, "Transaction "
					+ transaction.getId() + " is " + transaction.getStatus() + " on a cancelled Payment");
		}
	}

	@Override
	@Transactional
	public void reject(UUID branchId, UUID paymentId, UUID transactionId, String reason, Actor actor) {
		Instant now = this.clock.instant();
		Payment payment = lock(branchId, paymentId);
		Map<String, Object> before = snapshot(payment);
		PaymentTransaction transaction = transaction(paymentId, transactionId);
		String from = transaction.getStatus().name();
		boolean late = payment.isOrderCancelled();
		if (late) {
			requireReported(transaction);
		}
		transaction.reject(reason, now);
		save(transaction);
		if (late) {
			payment.transfersSettledAfterCancel(stillReported(paymentId, transactionId), now);
		}
		else {
			payment.transfersSettled(stillReported(paymentId, transactionId), now);
		}
		finish(payment, "PAYMENT_REJECT", before, transactionId, from, transaction, reason, actor, now, Map.of());
	}

	@Override
	@Transactional
	public void collect(UUID branchId, UUID paymentId, Collect input, Actor actor) {
		Instant now = this.clock.instant();
		Payment payment = lock(branchId, paymentId);
		Map<String, Object> before = snapshot(payment);
		PaymentMethod method = PaymentMethod.valueOf(input.method());
		String reference = trimmed(input.providerReference());
		if (reference == null && method == PaymentMethod.MANUAL_QR_TRANSFER) {
			// Decision BD1: a transfer outside the app QR is deduplicated by its bank reference.
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new Violation("providerReference", "REQUIRED")));
		}
		if (reference != null) {
			requireUnusedReference(method, reference);
		}
		PaymentTransaction transaction = PaymentTransaction.collected(paymentId, newCode(), method, input.amount(),
				reference, actor.userId(), now);
		// Refuse before anything is saved: a cancelled or refunded Payment takes no money.
		payment.received(input.amount(), stillReported(paymentId, null), now);
		save(transaction);
		Map<String, Object> detail = new LinkedHashMap<>();
		detail.put("method", method.name());
		detail.put("amount", input.amount());
		detail.put("providerReference", reference);
		finish(payment, "PAYMENT_COLLECT", before, transaction.getId(), null, transaction, input.note(), actor, now,
				detail);
	}

	private Payment lock(UUID branchId, UUID paymentId) {
		return this.payments.lockByIdAndBranchId(paymentId, branchId)
			.orElseThrow(() -> new DomainException(PaymentErrorCode.PAYMENT_NOT_FOUND, "No Payment " + paymentId));
	}

	private PaymentTransaction transaction(UUID paymentId, UUID transactionId) {
		return this.transactions.findByIdAndPaymentId(transactionId, paymentId)
			.orElseThrow(() -> new DomainException(PaymentErrorCode.PAYMENT_TRANSACTION_NOT_FOUND,
					"No transaction " + transactionId + " of Payment " + paymentId));
	}

	/** Whether a reported transfer other than {@code settled} still waits for Staff. */
	private boolean stillReported(UUID paymentId, UUID settled) {
		List<PaymentTransaction> all = this.transactions.findByPaymentIdOrderByCreatedAtAscIdAsc(paymentId);
		return all.stream()
			.anyMatch(t -> !t.getId().equals(settled) && t.getStatus() == TransactionStatus.CUSTOMER_REPORTED);
	}

	private void requireUnusedReference(PaymentMethod method, String reference) {
		if (this.transactions.existsByMethodAndProviderReference(method, reference)) {
			throw duplicate(method, reference);
		}
	}

	/** The unique key is the backstop when two Payments are verified with one reference at the same time. */
	private void save(PaymentTransaction transaction) {
		try {
			this.transactions.saveAndFlush(transaction);
		}
		catch (DataIntegrityViolationException ex) {
			if (String.valueOf(ex.getMostSpecificCause().getMessage()).contains(REFERENCE_KEY)) {
				throw duplicate(transaction.getMethod(), transaction.getProviderReference());
			}
			throw ex;
		}
	}

	private static String trimmed(String value) {
		return (value == null || value.isBlank()) ? null : value.strip();
	}

	private static DomainException duplicate(PaymentMethod method, String reference) {
		return new DomainException(PaymentErrorCode.PAYMENT_REFERENCE_DUPLICATE,
				"Reference " + reference + " was already used for " + method);
	}

	private void finish(Payment payment, String action, Map<String, Object> before, UUID transactionId,
			String fromStatus, PaymentTransaction transaction, String reason, Actor actor, Instant now,
			Map<String, ?> detail) {
		// Flushed so the version is the new one, in the event and in the answer read after it.
		this.payments.saveAndFlush(payment);
		Map<String, Object> after = snapshot(payment);
		Map<String, Object> oldValue = new LinkedHashMap<>(before);
		oldValue.put("transactionStatus", fromStatus);
		after.put("transactionId", transactionId);
		after.put("transactionStatus", transaction.getStatus().name());
		after.putAll(detail);
		this.audit.record(AuditEntry
			.of(ActorContext.staff(actor.userId(), null), AuditSource.BACKOFFICE_WEB, action, "Payment",
					payment.getId())
			.withBranch(payment.getBranchId())
			.withOldValue(oldValue)
			.withNewValue(after)
			.withReason(reason)
			.withClient(actor.ipAddress(), actor.userAgent()));
		this.outbox.append(PAYMENT_CHANGED, "payment", "Payment", payment.getId(),
				new PaymentChanged(payment.getId(), payment.getOrderId(), payment.getBranchId(),
						payment.getSettlementStatus().name(), payment.getWorkflowState(),
						payment.getPaidAmount() - payment.getRefundedAmount(), payment.getVersion(), action,
						actor.userId(), now));
	}

	private static Map<String, Object> snapshot(Payment payment) {
		Map<String, Object> values = new LinkedHashMap<>();
		values.put("paidAmount", payment.getPaidAmount());
		values.put("settlementStatus", payment.getSettlementStatus().name());
		values.put("workflowState", payment.getWorkflowState());
		return values;
	}

	private String newCode() {
		StringBuilder code = new StringBuilder("HYCOL");
		for (int i = 0; i < 8; i++) {
			code.append(CODE_ALPHABET[this.random.nextInt(CODE_ALPHABET.length)]);
		}
		return code.toString();
	}

}
