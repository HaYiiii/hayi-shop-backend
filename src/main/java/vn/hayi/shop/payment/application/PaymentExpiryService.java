package vn.hayi.shop.payment.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import vn.hayi.shop.payment.application.PaymentSettlementService.PaymentChanged;
import vn.hayi.shop.payment.domain.Payment;
import vn.hayi.shop.payment.domain.PaymentMethod;
import vn.hayi.shop.payment.domain.PaymentMethodRules;
import vn.hayi.shop.payment.domain.PaymentRepository;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.platform.outbox.OutboxWriter;

/**
 * Payment Expiry (API 05 §4, Payment §9.8, BE #164): QR transactions past {@code expiresAt} become {@code EXPIRED},
 * and QR Payments past {@code paymentDueAt} without the deposit go to {@code REVIEW_REQUIRED}. The framework schedules
 * it under a lock ({@code PaymentExpiryJob}); the rule is here and in {@link Payment#flagMissedDue}.
 *
 * <p>
 * Batches keep each transaction short. Every row is decided again under its own lock, so a run that overlaps a Staff
 * verify, or a second run, changes nothing more.
 */
@Service
public class PaymentExpiryService {

	static final int BATCH = 200;

	static final String CHANGE = "PAYMENT_REVIEW_REQUIRED";

	/** API 05 §3.5 (Decision BC): the QR default when a Branch has no grace set. */
	private static final Duration DEFAULT_GRACE = Duration.ofMinutes(60);

	private final JdbcClient jdbc;

	private final PaymentRepository payments;

	private final PaymentMethodConfigService configs;

	private final OutboxWriter outbox;

	private final TransactionTemplate transactions;

	private final Clock clock;

	PaymentExpiryService(JdbcClient jdbc, PaymentRepository payments, PaymentMethodConfigService configs,
			OutboxWriter outbox, PlatformTransactionManager transactionManager, Clock clock) {
		this.jdbc = jdbc;
		this.payments = payments;
		this.configs = configs;
		this.outbox = outbox;
		this.transactions = new TransactionTemplate(transactionManager);
		this.clock = clock;
	}

	/** What one run did. */
	public record Result(int transactionsExpired, int paymentsFlagged) {
	}

	public Result run() {
		Instant now = this.clock.instant();
		return new Result(expireTransactions(now), flagMissedDue(now));
	}

	/**
	 * Only {@code CREATED} transactions expire: one the Customer reported waits for Staff (Decision BG5), and the
	 * condition is in the statement, so a row that changed meanwhile is skipped.
	 */
	private int expireTransactions(Instant now) {
		LocalDateTime at = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
		int total = 0;
		int updated;
		do {
			updated = this.jdbc.sql("""
					UPDATE pay_payment_transaction SET status = 'EXPIRED', updated_at = ?
					WHERE status = 'CREATED' AND expires_at <= ?
					LIMIT %d
					""".formatted(BATCH)).params(at, at).update();
			total += updated;
		}
		while (updated == BATCH);
		return total;
	}

	private int flagMissedDue(Instant now) {
		LocalDateTime at = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
		int flagged = 0;
		byte[] after = new byte[16];
		List<byte[]> ids;
		do {
			ids = this.jdbc.sql("""
					SELECT id FROM pay_payment
					WHERE payment_method = 'MANUAL_QR_TRANSFER' AND settlement_status IN ('UNPAID', 'PARTIALLY_PAID')
					  AND workflow_state <> 'REVIEW_REQUIRED' AND payment_due_at <= ?
					  AND paid_amount - refunded_amount < required_prepayment_amount AND id > ?
					ORDER BY id
					LIMIT %d
					""".formatted(BATCH)).params(at, after).query(byte[].class).list();
			for (byte[] id : ids) {
				if (Boolean.TRUE.equals(this.transactions.execute(status -> flag(UuidBinary.fromBytes(id), now)))) {
					flagged++;
				}
				after = id;
			}
		}
		while (ids.size() == BATCH);
		return flagged;
	}

	private boolean flag(UUID paymentId, Instant now) {
		Payment payment = this.payments.lockById(paymentId).orElse(null);
		if (payment == null || !payment.flagMissedDue(now, grace(payment.getBranchId()))) {
			return false;
		}
		this.payments.save(payment);
		this.outbox.append(PaymentSettlementService.PAYMENT_CHANGED, "payment", "Payment", payment.getId(),
				new PaymentChanged(payment.getId(), payment.getOrderId(), payment.getBranchId(),
						payment.getSettlementStatus().name(), payment.getWorkflowState(),
						payment.getPaidAmount() - payment.getRefundedAmount(), payment.getVersion(), CHANGE, null, now));
		return true;
	}

	/** The grace in force for the Branch now (API 05 §3.5). */
	private Duration grace(UUID branchId) {
		PaymentMethodRules rules = this.configs.rulesInForce(branchId).get(PaymentMethod.MANUAL_QR_TRANSFER);
		Integer minutes = (rules != null) ? rules.reviewGraceMinutes() : null;
		return (minutes != null) ? Duration.ofMinutes(minutes) : DEFAULT_GRACE;
	}

}
