package vn.hayi.shop.payment.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.payment.api.PaymentReviews;
import vn.hayi.shop.payment.domain.Payment;
import vn.hayi.shop.payment.domain.PaymentErrorCode;
import vn.hayi.shop.payment.domain.PaymentRepository;
import vn.hayi.shop.payment.domain.PaymentTransaction;
import vn.hayi.shop.payment.domain.PaymentHold;
import vn.hayi.shop.payment.domain.PaymentHoldRepository;
import vn.hayi.shop.payment.domain.PaymentTransactionRepository;
import vn.hayi.shop.payment.domain.Refund;
import vn.hayi.shop.payment.domain.RefundRepository;
import vn.hayi.shop.payment.domain.RefundStatus;
import vn.hayi.shop.payment.domain.ReviewLabel;
import vn.hayi.shop.payment.domain.TransactionStatus;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.storage.api.StoredObjects;

/**
 * The Payment Review queue, the Staff view of a Payment and its evidence (API 05 §3.1–§3.2, BE #161). The queue
 * filters and pages in SQL with the same rules as {@link ReviewLabel#of}, then derives the labels of the page in Java
 * from the same facts: a count, a page and its reported transactions, whatever the page size.
 */
@Service
class PaymentReviewService implements PaymentReviews {

	/** Neither cancelled nor refunded: money is still collected, so the collection labels apply (BH1, BK10). */
	private static final String OPEN_FOR_COLLECTION = "p.settlement_status NOT IN ('CANCELLED', 'REFUNDED')";

	/**
	 * The Payment of a cancelled Order: {@code CANCELLED}, or {@code REFUNDED} after it (Decision BR5). Must match
	 * {@code Facts.orderCancelled} with {@code Facts.closed}.
	 */
	private static final String ORDER_CANCELLED = "(p.settlement_status = 'CANCELLED'"
			+ " OR (p.settlement_status = 'REFUNDED' AND p.cancelled_at IS NOT NULL))";

	/** The SQL of each label; the queue shows a Payment when one holds. Must match {@link ReviewLabel#of}. */
	private static final Map<ReviewLabel, String> LABEL_SQL = new LinkedHashMap<>();

	static {
		LABEL_SQL.put(ReviewLabel.PENDING_VERIFICATION, "EXISTS (SELECT 1 FROM pay_payment_transaction t"
				+ " WHERE t.payment_id = p.id AND t.status = 'CUSTOMER_REPORTED')");
		LABEL_SQL.put(ReviewLabel.PARTIALLY_PAID, "p.settlement_status = 'PARTIALLY_PAID'");
		LABEL_SQL.put(ReviewLabel.REVIEW_REQUIRED, "p.workflow_state = 'REVIEW_REQUIRED'");
		LABEL_SQL.put(ReviewLabel.PAYMENT_EXPIRING, "(p.payment_due_at > :now AND p.payment_due_at <= :expiringBefore"
				+ " AND p.verified_net_paid_amount < p.required_prepayment_amount)");
		LABEL_SQL.put(ReviewLabel.OVERPAYMENT, "p.verified_net_paid_amount > p.payable_amount");
		LABEL_SQL.put(ReviewLabel.UNDERPAYMENT, "(p.verified_net_paid_amount < p.required_prepayment_amount"
				+ " AND EXISTS (SELECT 1 FROM pay_payment_transaction t WHERE t.payment_id = p.id"
				+ " AND t.status = 'SUCCEEDED'))");
		LABEL_SQL.put(ReviewLabel.STAFF_HOLD, "EXISTS (SELECT 1 FROM pay_payment_hold h WHERE h.payment_id = p.id"
				+ " AND h.released_at IS NULL AND h.held_until > :now)");
		// a cancelled or refunded Payment collects nothing more: only its refund labels hold (Decision BK10)
		LABEL_SQL.replaceAll((label, sql) -> "(" + OPEN_FOR_COLLECTION + " AND " + sql + ")");
		// the exception (Decision BR2): a reported transfer of a cancelled Order waits for Staff; its source is the
		// PENDING_VERIFICATION one below
		LABEL_SQL.put(ReviewLabel.CANCELLED_TRANSFER_PENDING, "(" + ORDER_CANCELLED + " AND EXISTS (SELECT 1"
				+ " FROM pay_payment_transaction t WHERE t.payment_id = p.id AND t.status = 'CUSTOMER_REPORTED'))");
		LABEL_SQL.put(ReviewLabel.REFUND_REQUESTED, "EXISTS (SELECT 1 FROM pay_refund r WHERE r.payment_id = p.id"
				+ " AND r.status = 'REQUESTED' AND r.requested_by_user_id IS NULL)");
		LABEL_SQL.put(ReviewLabel.REFUND_APPROVAL_REQUIRED, "EXISTS (SELECT 1 FROM pay_refund r"
				+ " WHERE r.payment_id = p.id AND r.status = 'REQUESTED' AND r.requested_by_user_id IS NOT NULL)");
		LABEL_SQL.put(ReviewLabel.REFUND_PROCESSING, "EXISTS (SELECT 1 FROM pay_refund r WHERE r.payment_id = p.id"
				+ " AND r.status IN ('APPROVED', 'PROCESSING'))");
	}

	private static final String IN_SCOPE = "p.branch_id = :branchId";

	/**
	 * Where the queue finds the Payments that can carry a label, each read through its own key (BE #175), so it does
	 * not scan the Branch's settled history. Every label must be reachable from one source: a new label adds its
	 * source here. The labels are then checked on these candidates only.
	 */
	private static final List<String> CANDIDATE_SOURCES = List.of(
			// PARTIALLY_PAID, REVIEW_REQUIRED, OVERPAYMENT, PAYMENT_EXPIRING, UNDERPAYMENT (review_open, ERD 09)
			"SELECT o.id FROM pay_payment o WHERE o.branch_id = :branchId AND o.review_open = 1",
			// PENDING_VERIFICATION
			"SELECT t.payment_id FROM pay_payment_transaction t WHERE t.status = 'CUSTOMER_REPORTED'",
			// STAFF_HOLD
			"SELECT h.payment_id FROM pay_payment_hold h WHERE h.released_at IS NULL AND h.held_until > :now",
			// REFUND_REQUESTED, REFUND_APPROVAL_REQUIRED, REFUND_PROCESSING (ix_pay_refund__open, ERD 09, BE #188)
			"SELECT r.payment_id FROM pay_refund r WHERE r.status IN ('REQUESTED', 'APPROVED', 'PROCESSING')");

	private static final String CANDIDATES = "JOIN (" + String.join(" UNION ", CANDIDATE_SOURCES)
			+ ") candidate ON candidate.id = p.id";

	private final JdbcClient jdbc;

	private final PaymentRepository payments;

	private final PaymentTransactionRepository transactions;

	private final PaymentHoldRepository holds;

	private final RefundRepository refunds;

	private final StoredObjects storedObjects;

	private final Clock clock;

	/** {@code PAYMENT_EXPIRING} this long before {@code paymentDueAt} (Decision BH, default 5 minutes). */
	private final Duration expiringWindow;

	PaymentReviewService(JdbcClient jdbc, PaymentRepository payments, PaymentTransactionRepository transactions,
			PaymentHoldRepository holds, RefundRepository refunds, StoredObjects storedObjects, Clock clock,
			@Value("${hayi.payment.review.expiring-window:5m}") Duration expiringWindow) {
		this.expiringWindow = expiringWindow;
		this.jdbc = jdbc;
		this.payments = payments;
		this.transactions = transactions;
		this.holds = holds;
		this.refunds = refunds;
		this.storedObjects = storedObjects;
		this.clock = clock;
	}

	@Override
	@Transactional(readOnly = true)
	public ReviewPage queue(UUID branchId, String label, int page, int size) {
		Instant now = this.clock.instant();
		Map<String, Object> params = new LinkedHashMap<>();
		params.put("branchId", UuidBinary.toBytes(branchId));
		params.put("now", Timestamp.from(now));
		params.put("expiringBefore", Timestamp.from(now.plus(this.expiringWindow)));
		String labelled = (label != null) ? LABEL_SQL.get(ReviewLabel.valueOf(label))
				: LABEL_SQL.values().stream().collect(Collectors.joining(" OR ", "(", ")"));
		String where = IN_SCOPE + " AND " + labelled;
		long total = this.jdbc.sql("SELECT COUNT(*) FROM pay_payment p " + CANDIDATES + " WHERE " + where)
			.params(params)
			.query(Long.class)
			.single();
		params.put("limit", size);
		params.put("offset", (long) page * size);
		List<Row> rows = this.jdbc.sql("""
				SELECT p.id, p.order_id, p.payment_method, p.payable_amount, p.required_prepayment_amount,
				  p.verified_net_paid_amount, p.settlement_status, p.workflow_state, p.payment_due_at,
				  p.cancelled_at IS NOT NULL AS order_cancelled,
				  EXISTS (SELECT 1 FROM pay_payment_transaction t WHERE t.payment_id = p.id
				    AND t.status = 'CUSTOMER_REPORTED') AS has_reported,
				  EXISTS (SELECT 1 FROM pay_payment_transaction t WHERE t.payment_id = p.id
				    AND t.status = 'SUCCEEDED') AS has_verified,
				  EXISTS (SELECT 1 FROM pay_payment_hold h WHERE h.payment_id = p.id AND h.released_at IS NULL
				    AND h.held_until > :now) AS has_hold,
				  EXISTS (SELECT 1 FROM pay_refund r WHERE r.payment_id = p.id AND r.status = 'REQUESTED'
				    AND r.requested_by_user_id IS NULL) AS has_system_refund,
				  EXISTS (SELECT 1 FROM pay_refund r WHERE r.payment_id = p.id AND r.status = 'REQUESTED'
				    AND r.requested_by_user_id IS NOT NULL) AS has_staff_refund,
				  EXISTS (SELECT 1 FROM pay_refund r WHERE r.payment_id = p.id
				    AND r.status IN ('APPROVED', 'PROCESSING')) AS has_refund_in_progress
				FROM pay_payment p %s
				WHERE %s
				ORDER BY p.payment_due_at IS NULL, p.payment_due_at, p.created_at, p.id
				LIMIT :limit OFFSET :offset
				""".formatted(CANDIDATES, where)).params(params).query(PaymentReviewService::row).list();
		List<UUID> paymentIds = rows.stream().map(Row::paymentId).toList();
		Map<UUID, List<ReportedTransaction>> reported = reported(paymentIds);
		Map<UUID, OpenRefund> openRefunds = openRefunds(paymentIds);
		List<ReviewItem> items = rows.stream()
			.map(row -> new ReviewItem(row.paymentId(), row.orderId(), names(ReviewLabel.of(row.facts(), now, this.expiringWindow)),
					row.method(), row.facts().requiredPrepayment(), row.facts().verifiedNetPaid(),
					reported.getOrDefault(row.paymentId(), List.of()), row.facts().paymentDueAt(),
					openRefunds.get(row.paymentId())))
			.toList();
		return new ReviewPage(items, total);
	}

	@Override
	@Transactional(readOnly = true)
	public StaffPayment payment(UUID branchId, UUID paymentId) {
		Instant now = this.clock.instant();
		Payment payment = atBranch(branchId, paymentId);
		List<PaymentTransaction> attempts = this.transactions.findByPaymentIdOrderByCreatedAtAscIdAsc(paymentId);
		List<PaymentHold> active = this.holds
			.findByPaymentIdAndReleasedAtIsNullAndHeldUntilAfterOrderByCreatedAtAscIdAsc(paymentId, now);
		List<Refund> refunds = this.refunds.findByPaymentIdOrderByCreatedAtAscIdAsc(paymentId);
		ReviewLabel.OpenRefunds openRefunds = new ReviewLabel.OpenRefunds(
				refunds.stream().anyMatch(r -> r.getStatus() == RefundStatus.REQUESTED && r.isSystemRequested()),
				refunds.stream().anyMatch(r -> r.getStatus() == RefundStatus.REQUESTED && !r.isSystemRequested()),
				refunds.stream()
					.anyMatch(r -> r.getStatus() == RefundStatus.APPROVED || r.getStatus() == RefundStatus.PROCESSING));
		ReviewLabel.Facts facts = new ReviewLabel.Facts(payment.getSettlementStatus().name(),
				payment.getWorkflowState(), payment.getPayableAmount(), payment.getRequiredPrepaymentAmount(),
				payment.getPaidAmount() - payment.getRefundedAmount(), payment.getPaymentDueAt(),
				attempts.stream().anyMatch(t -> t.getStatus() == TransactionStatus.CUSTOMER_REPORTED),
				attempts.stream().anyMatch(t -> t.getStatus() == TransactionStatus.SUCCEEDED),
				!active.isEmpty(), openRefunds, payment.isOrderCancelled());
		long open = refunds.stream().filter(r -> r.getStatus().isOpen()).mapToLong(Refund::getAmount).sum();
		return new StaffPayment(payment.getId(), payment.getOrderId(), payment.getBranchId(),
				payment.getPaymentMethod().name(), payment.getPrepaymentRequirement(), payment.getPayableAmount(),
				payment.getRequiredPrepaymentAmount(), payment.getPaidAmount(), payment.getRefundedAmount(),
				facts.verifiedNetPaid(), payment.getOutstandingAmount(), payment.refundableAmount(open),
				facts.settlementStatus(),
				payment.getWorkflowState(), payment.getPaymentDueAt(),
				names(ReviewLabel.of(facts, now, this.expiringWindow)),
				attempts.stream()
					.map(t -> new StaffTransaction(t.getId(), t.getTransactionCode(), t.getMethod().name(),
							t.getAmount(), t.getStatus().name(), t.getCustomerReportedAt(), t.getVerifiedAt(),
							t.getExpiresAt(), t.getEvidenceObjectId() != null, t.getProviderReference(),
							t.getFailureReason(), t.getReceivedAmount()))
					.toList(),
				active.stream()
					.map(h -> new StaffHold(h.getId(), h.getReason(), h.getHeldUntil(), h.getHeldByUserId(),
							h.getCreatedAt()))
					.toList(),
				refunds.stream()
					.map(r -> new StaffRefund(r.getId(), r.getRefundCode(), r.getAmount(), r.getStatus().name(),
							r.getMethod().name(), r.getReasonCode(), r.getReasonText(), r.getProviderReference(),
							r.getRequestedByUserId(), r.getApprovedByUserId(), r.getCreatedAt(), r.getApprovedAt(),
							r.getProcessingStartedAt(), r.getCompletedAt(), r.getFailReason(),
							r.getEvidenceObjectId() != null))
					.toList(),
				payment.getVersion());
	}

	@Override
	@Transactional(readOnly = true)
	public EvidenceLink evidence(UUID branchId, UUID paymentId, UUID transactionId) {
		atBranch(branchId, paymentId);
		PaymentTransaction transaction = this.transactions.findByIdAndPaymentId(transactionId, paymentId)
			.orElseThrow(() -> new DomainException(PaymentErrorCode.PAYMENT_TRANSACTION_NOT_FOUND,
					"No transaction " + transactionId + " of Payment " + paymentId));
		if (transaction.getEvidenceObjectId() == null) {
			throw new DomainException(PaymentErrorCode.PAYMENT_EVIDENCE_NOT_FOUND,
					"Transaction " + transactionId + " has no evidence");
		}
		return this.storedObjects.downloadLink(transaction.getEvidenceObjectId())
			.map(link -> new EvidenceLink(link.url(), link.expiresAt()))
			.orElseThrow(() -> new DomainException(PaymentErrorCode.PAYMENT_EVIDENCE_NOT_FOUND,
					"The evidence of transaction " + transactionId + " is no longer usable"));
	}

	@Override
	@Transactional(readOnly = true)
	public EvidenceLink refundEvidence(UUID branchId, UUID paymentId, UUID refundId) {
		atBranch(branchId, paymentId);
		Refund refund = this.refunds.findByIdAndPaymentId(refundId, paymentId)
			.orElseThrow(() -> new DomainException(PaymentErrorCode.REFUND_NOT_FOUND,
					"No Refund " + refundId + " on Payment " + paymentId));
		// Only complete() links evidence (BK7); BH8's code covers "none" and "no longer usable" alike.
		if (refund.getEvidenceObjectId() == null) {
			throw new DomainException(PaymentErrorCode.PAYMENT_EVIDENCE_NOT_FOUND,
					"Refund " + refundId + " has no evidence");
		}
		return this.storedObjects.downloadLink(refund.getEvidenceObjectId())
			.map(link -> new EvidenceLink(link.url(), link.expiresAt()))
			.orElseThrow(() -> new DomainException(PaymentErrorCode.PAYMENT_EVIDENCE_NOT_FOUND,
					"The evidence of Refund " + refundId + " is no longer usable"));
	}

	private Payment atBranch(UUID branchId, UUID paymentId) {
		return this.payments.findByIdAndBranchId(paymentId, branchId)
			.orElseThrow(() -> new DomainException(PaymentErrorCode.PAYMENT_NOT_FOUND, "No Payment " + paymentId));
	}

	/** The reported transactions of a page, oldest first, each knowing whether its evidence is linked elsewhere. */
	private Map<UUID, List<ReportedTransaction>> reported(List<UUID> paymentIds) {
		if (paymentIds.isEmpty()) {
			return Map.of();
		}
		Map<UUID, List<ReportedTransaction>> byPayment = new LinkedHashMap<>();
		this.jdbc.sql("""
				SELECT t.payment_id, t.id, t.transaction_code, t.amount, t.customer_reported_at,
				  t.evidence_object_id IS NOT NULL AS has_evidence,
				  EXISTS (SELECT 1 FROM pay_payment_transaction o WHERE o.evidence_object_id = t.evidence_object_id
				    AND o.payment_id <> t.payment_id) AS used_elsewhere
				FROM pay_payment_transaction t
				WHERE t.payment_id IN (:paymentIds) AND t.status = 'CUSTOMER_REPORTED'
				ORDER BY t.customer_reported_at, t.id
				""")
			.param("paymentIds", paymentIds.stream().map(UuidBinary::toBytes).toList())
			.query((rs, n) -> {
				byPayment.computeIfAbsent(UuidBinary.fromBytes(rs.getBytes("payment_id")), id -> new ArrayList<>())
					.add(new ReportedTransaction(UuidBinary.fromBytes(rs.getBytes("id")),
							rs.getString("transaction_code"), rs.getLong("amount"),
							instant(rs, "customer_reported_at"), rs.getBoolean("has_evidence"),
							rs.getBoolean("used_elsewhere")));
				return null;
			})
			.list();
		return byPayment;
	}

	/**
	 * The oldest open Refund of each page row plus the count of open ones, in one query for the whole page (BE #231:
	 * the queue's query count must not grow with its rows). Uses {@code ix_pay_refund__open}.
	 */
	private Map<UUID, PaymentReviews.OpenRefund> openRefunds(List<UUID> paymentIds) {
		if (paymentIds.isEmpty()) {
			return Map.of();
		}
		Map<UUID, OpenRefund> byPayment = new LinkedHashMap<>();
		Map<UUID, Integer> counts = new LinkedHashMap<>();
		this.jdbc.sql("""
				SELECT r.payment_id, r.id, r.amount, r.status, r.method, r.requested_by_user_id, r.created_at,
				  r.approved_by_user_id, r.approved_at
				FROM pay_refund r
				WHERE r.payment_id IN (:paymentIds) AND r.status IN ('REQUESTED', 'APPROVED', 'PROCESSING')
				ORDER BY r.created_at, r.id
				""")
			.param("paymentIds", paymentIds.stream().map(UuidBinary::toBytes).toList())
			.query((rs, n) -> {
				UUID paymentId = UuidBinary.fromBytes(rs.getBytes("payment_id"));
				counts.merge(paymentId, 1, Integer::sum);
				byPayment.putIfAbsent(paymentId, new OpenRefund(UuidBinary.fromBytes(rs.getBytes("id")),
						rs.getLong("amount"), rs.getString("status"), rs.getString("method"),
						uuidOrNull(rs.getBytes("requested_by_user_id")), instant(rs, "created_at"),
						uuidOrNull(rs.getBytes("approved_by_user_id")), instant(rs, "approved_at"), 0));
				return null;
			})
			.list();
		Map<UUID, OpenRefund> result = new LinkedHashMap<>();
		byPayment.forEach((paymentId, r) -> result.put(paymentId,
				new OpenRefund(r.refundId(), r.amount(), r.status(), r.method(), r.requestedByUserId(), r.createdAt(),
						r.approvedByUserId(), r.approvedAt(), counts.get(paymentId))));
		return result;
	}

	private static UUID uuidOrNull(byte[] bytes) {
		return (bytes != null) ? UuidBinary.fromBytes(bytes) : null;
	}

	private static List<String> names(java.util.Set<ReviewLabel> labels) {
		return labels.stream().map(Enum::name).toList();
	}

	private record Row(UUID paymentId, UUID orderId, String method, ReviewLabel.Facts facts) {
	}

	private static Row row(ResultSet rs, int n) throws SQLException {
		return new Row(UuidBinary.fromBytes(rs.getBytes("id")), UuidBinary.fromBytes(rs.getBytes("order_id")),
				rs.getString("payment_method"),
				new ReviewLabel.Facts(rs.getString("settlement_status"), rs.getString("workflow_state"),
						rs.getLong("payable_amount"), rs.getLong("required_prepayment_amount"),
						rs.getLong("verified_net_paid_amount"), instant(rs, "payment_due_at"),
						rs.getBoolean("has_reported"), rs.getBoolean("has_verified"), rs.getBoolean("has_hold"),
						new ReviewLabel.OpenRefunds(rs.getBoolean("has_system_refund"),
								rs.getBoolean("has_staff_refund"), rs.getBoolean("has_refund_in_progress")),
							"CANCELLED".equals(rs.getString("settlement_status")) || rs.getBoolean("order_cancelled")));
	}

	private static Instant instant(ResultSet rs, String column) throws SQLException {
		Timestamp value = rs.getTimestamp(column);
		return (value != null) ? value.toInstant() : null;
	}

}
