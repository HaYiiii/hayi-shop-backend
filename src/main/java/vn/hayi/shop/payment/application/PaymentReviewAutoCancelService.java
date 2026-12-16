package vn.hayi.shop.payment.application;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import vn.hayi.shop.payment.domain.Payment;
import vn.hayi.shop.payment.domain.PaymentHoldRepository;
import vn.hayi.shop.payment.domain.PaymentRepository;
import vn.hayi.shop.platform.outbox.OutboxWriter;
import vn.hayi.shop.platform.persistence.UuidBinary;

/**
 * Payment Review Auto-cancel (API 05 §3.3 and §4, Payment §9.8, Decision BJ2–BJ4, BE #165): a Payment in review past
 * {@code review_expires_at}, without an active hold, still {@code UNPAID} and without verified money (BI13), requests
 * the cancellation of its Order. Payment never changes the Order (§9.11): it writes
 * {@value #CANCELLATION_REQUESTED}, and Order decides and cancels ({@code CancelOrder}, actor {@code JOB}), which
 * also cancels the Payment and releases the slot.
 *
 * <p>
 * Each candidate is decided again under its Payment row lock, the lock a hold also takes, so a hold placed meanwhile
 * wins. A review asks once: the request is not written again while one of this review exists.
 */
@Service
public class PaymentReviewAutoCancelService {

	public static final String CANCELLATION_REQUESTED = "PaymentCancellationRequested";

	/** Order's system cancel code (API 04 §5, Decision BJ1). */
	public static final String REASON_CODE = "PAYMENT_REVIEW_EXPIRED";

	static final int BATCH = 200;

	private final JdbcClient jdbc;

	private final PaymentRepository payments;

	private final PaymentHoldRepository holds;

	private final OutboxWriter outbox;

	private final TransactionTemplate transactions;

	private final Clock clock;

	PaymentReviewAutoCancelService(JdbcClient jdbc, PaymentRepository payments, PaymentHoldRepository holds,
			OutboxWriter outbox, PlatformTransactionManager transactionManager, Clock clock) {
		this.jdbc = jdbc;
		this.payments = payments;
		this.holds = holds;
		this.outbox = outbox;
		this.transactions = new TransactionTemplate(transactionManager);
		this.clock = clock;
	}

	/** The {@value #CANCELLATION_REQUESTED} payload, read by Order. */
	public record CancellationRequested(UUID paymentId, UUID orderId, UUID branchId, String reasonCode,
			Instant reviewExpiresAt, Instant requestedAt) {
	}

	/** @return how many Orders were asked to cancel */
	public int run() {
		Instant now = this.clock.instant();
		LocalDateTime at = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
		int requested = 0;
		byte[] after = new byte[16];
		List<byte[]> ids;
		do {
			ids = this.jdbc.sql("""
					SELECT p.id FROM pay_payment p
					WHERE p.workflow_state = 'REVIEW_REQUIRED' AND p.review_expires_at <= ?
					  AND p.settlement_status = 'UNPAID' AND p.paid_amount - p.refunded_amount = 0
					  AND NOT EXISTS (SELECT 1 FROM pay_payment_hold h WHERE h.payment_id = p.id
					    AND h.released_at IS NULL AND h.held_until > ?)
					  AND p.id > ?
					ORDER BY p.id
					LIMIT %d
					""".formatted(BATCH)).params(at, at, after).query(byte[].class).list();
			for (byte[] id : ids) {
				if (Boolean.TRUE.equals(this.transactions.execute(status -> request(UuidBinary.fromBytes(id), now)))) {
					requested++;
				}
				after = id;
			}
		}
		while (ids.size() == BATCH);
		return requested;
	}

	private boolean request(UUID paymentId, Instant now) {
		Payment payment = this.payments.lockById(paymentId).orElse(null);
		if (payment == null || !payment.reviewExpired(now) || !this.holds
			.findByPaymentIdAndReleasedAtIsNullAndHeldUntilAfterOrderByCreatedAtAscIdAsc(paymentId, now)
			.isEmpty() || alreadyRequested(payment)) {
			return false;
		}
		this.outbox.append(CANCELLATION_REQUESTED, "payment", "Payment", paymentId,
				new CancellationRequested(paymentId, payment.getOrderId(), payment.getBranchId(), REASON_CODE,
						payment.getReviewExpiresAt(), now));
		return true;
	}

	/**
	 * One request per review, unless a hold came after it: Order refuses a request that a hold overtook (Decision
	 * BJ4), so once that hold is over the review asks again. Any other answer of Order is final.
	 */
	private boolean alreadyRequested(Payment payment) {
		return this.jdbc.sql("""
				SELECT COUNT(*) FROM evt_outbox_event e
				WHERE e.aggregate_type = 'Payment' AND e.aggregate_id = ? AND e.event_type = ? AND e.occurred_at >= ?
				  AND NOT EXISTS (SELECT 1 FROM pay_payment_hold h WHERE h.payment_id = ?
				    AND h.created_at >= e.occurred_at)
				""")
			.params(UuidBinary.toBytes(payment.getId()), CANCELLATION_REQUESTED,
					LocalDateTime.ofInstant(payment.getReviewRequiredAt(), ZoneOffset.UTC),
					UuidBinary.toBytes(payment.getId()))
			.query(Long.class)
			.single() > 0;
	}

}
