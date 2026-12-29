package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mockingDetails;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.order.application.BranchPaymentReviews;
import vn.hayi.shop.payment.api.PaymentReviews;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * The Payment Review queue, a Payment as Staff see it and its evidence (BE #161, API 05 §3.1–§3.2, Staff Ops §16.6,
 * Decision BH). Payments are placed through Create Order, then put in each state with SQL: verify (BE #162) and holds
 * (BE #165) do not exist yet.
 */
@TestPropertySource(properties = { "hayi.storage.access-key=signing-only", "hayi.storage.secret-key=signing-only" })
class PaymentReviewQueueTest extends CustomerOrderTestSupport {

	@MockitoSpyBean
	JdbcClient spiedJdbc;

	Session manager;

	@Autowired
	BranchPaymentReviews branchReviews;

	@Autowired
	PaymentReviews paymentReviews;

	@Autowired
	TransactionTemplate transactions;

	@BeforeEach
	void setUpManager() {
		this.manager = staffAt(this.branch, "MANAGER");
	}

	// --- queue --------------------------------------------------------------------------------------------------

	@Test
	void theQueueShowsLabelledPaymentsByDueTime() throws Exception {
		Instant now = Instant.now();
		String reported = placeOrder(this.customer, this.branch, 1);
		deposit(reported, 50_000, now.plus(Duration.ofHours(2)));
		UUID transaction = transaction(reported, "CUSTOMER_REPORTED", null);
		String review = placeOrder(this.customer, this.branch, 1);
		set(review, "workflow_state = 'REVIEW_REQUIRED'");
		deposit(review, 50_000, now.minus(Duration.ofMinutes(5)));
		String expiring = placeOrder(this.customer, this.branch, 1);
		deposit(expiring, 50_000, now.plus(Duration.ofMinutes(3)));
		String notYet = placeOrder(this.customer, this.branch, 1);
		deposit(notYet, 50_000, now.plus(Duration.ofMinutes(15)));
		String over = placeOrder(this.customer, this.branch, 1);
		set(over, "paid_amount = payable_amount + 5000, settlement_status = 'PAID'");
		String under = placeOrder(this.customer, this.branch, 1);
		deposit(under, 50_000, null);
		set(under, "paid_amount = 30000, settlement_status = 'PARTIALLY_PAID'");
		transaction(under, "SUCCEEDED", null);
		placeOrder(this.customer, this.branch, 1);
		String cancelled = placeOrder(this.customer, this.branch, 1);
		set(cancelled, "settlement_status = 'CANCELLED', workflow_state = 'REVIEW_REQUIRED'");

		MockHttpServletResponse queue = queue(null, 0, 50);

		assertThat(queue.getStatus()).as(queue.getContentAsString()).isEqualTo(200);
		String body = queue.getContentAsString();
		assertThat(JsonPath.<List<String>>read(body, "$.items[*].orderId")).containsExactly(review, expiring, reported,
				over, under);
		assertThat(JsonPath.<List<String>>read(body, "$.items[0].labels")).containsExactly("REVIEW_REQUIRED");
		assertThat(JsonPath.<List<String>>read(body, "$.items[1].labels")).containsExactly("PAYMENT_EXPIRING");
		assertThat(JsonPath.<List<String>>read(body, "$.items[2].labels")).containsExactly("PENDING_VERIFICATION");
		assertThat(JsonPath.<List<String>>read(body, "$.items[3].labels")).containsExactly("OVERPAYMENT");
		assertThat(JsonPath.<List<String>>read(body, "$.items[4].labels")).containsExactly("PARTIALLY_PAID",
				"UNDERPAYMENT");
		assertThat(JsonPath.<String>read(body, "$.items[2].reportedTransactions[0].transactionId"))
			.isEqualTo(transaction.toString());
		assertThat(JsonPath.<Boolean>read(body, "$.items[2].reportedTransactions[0].hasEvidence")).isFalse();
		assertThat(JsonPath.<String>read(body, "$.items[2].orderCode")).isNotBlank();
		assertThat(JsonPath.<String>read(body, "$.items[2].orderStatus")).isEqualTo("PENDING");
		assertThat(JsonPath.<Integer>read(body, "$.items[2].requiredPrepaymentAmount")).isEqualTo(50_000);
		assertThat(JsonPath.<Integer>read(body, "$.page.totalItems")).isEqualTo(5);

		String onlyReview = queue("REVIEW_REQUIRED", 0, 50).getContentAsString();
		assertThat(JsonPath.<List<String>>read(onlyReview, "$.items[*].orderId")).containsExactly(review);
		String onlyHold = queue("STAFF_HOLD", 0, 50).getContentAsString();
		assertThat(JsonPath.<List<String>>read(onlyHold, "$.items")).isEmpty();
	}

	@Test
	void openRefundsKeepCancelledAndRefundedPaymentsListedUntilTheyComplete() throws Exception {
		String cancelled = placeOrder(this.customer, this.branch, 1);
		set(cancelled, "settlement_status = 'CANCELLED', workflow_state = 'REVIEW_REQUIRED', paid_amount = 30000");
		UUID systemRefund = refund(cancelled, "REQUESTED", null);
		String asked = placeOrder(this.customer, this.branch, 1);
		set(asked, "settlement_status = 'PAID', paid_amount = payable_amount");
		refund(asked, "REQUESTED", UuidV7.generate());
		String refunded = placeOrder(this.customer, this.branch, 1);
		set(refunded, "settlement_status = 'REFUNDED', paid_amount = 30000, refunded_amount = 30000");
		refund(refunded, "PROCESSING", UuidV7.generate());
		String approved = placeOrder(this.customer, this.branch, 1);
		set(approved, "settlement_status = 'PAID', paid_amount = payable_amount");
		refund(approved, "APPROVED", UuidV7.generate());
		String settled = placeOrder(this.customer, this.branch, 1);
		set(settled, "settlement_status = 'CANCELLED', paid_amount = 30000, refunded_amount = 10000");
		refund(settled, "COMPLETED", null);
		refund(settled, "FAILED", UuidV7.generate());

		String body = queue(null, 0, 50).getContentAsString();

		assertThat(JsonPath.<List<String>>read(body, "$.items[*].orderId")).containsExactly(cancelled, asked, refunded,
				approved);
		assertThat(JsonPath.<List<String>>read(body, "$.items[0].labels")).as("no collection label (BK10)")
			.containsExactly("REFUND_REQUESTED");
		assertThat(JsonPath.<List<String>>read(body, "$.items[1].labels")).containsExactly("REFUND_APPROVAL_REQUIRED");
		assertThat(JsonPath.<List<String>>read(body, "$.items[2].labels")).containsExactly("REFUND_PROCESSING");
		assertThat(JsonPath.<List<String>>read(body, "$.items[3].labels")).containsExactly("REFUND_PROCESSING");
		assertThat(JsonPath.<List<String>>read(queue("REFUND_REQUESTED", 0, 50).getContentAsString(),
				"$.items[*].orderId")).containsExactly(cancelled);
		assertThat(JsonPath.<List<String>>read(queue("REFUND_APPROVAL_REQUIRED", 0, 50).getContentAsString(),
				"$.items[*].orderId")).containsExactly(asked);
		assertThat(JsonPath.<List<String>>read(queue("REFUND_PROCESSING", 0, 50).getContentAsString(),
				"$.items[*].orderId")).containsExactly(refunded, approved);
		assertThat(JsonPath.<List<String>>read(queue("REVIEW_REQUIRED", 0, 50).getContentAsString(), "$.items"))
			.as("a cancelled Payment is not back for collection").isEmpty();
		String view = perform(this.manager, get(paymentPath(this.branch, paymentOf(cancelled)))).getContentAsString();
		assertThat(JsonPath.<List<String>>read(view, "$.labels")).containsExactly("REFUND_REQUESTED");

		this.jdbc.sql("UPDATE pay_refund SET status = 'COMPLETED', completed_at = NOW(6) WHERE id = ?")
			.param(UuidBinary.toBytes(systemRefund))
			.update();
		set(cancelled, "settlement_status = 'REFUNDED', refunded_amount = 30000");

		String after = queue(null, 0, 50).getContentAsString();
		assertThat(JsonPath.<List<String>>read(after, "$.items[*].orderId")).containsExactly(asked, refunded, approved);
		assertThat(JsonPath.<Integer>read(after, "$.page.totalItems")).isEqualTo(3);
		String settledView = perform(this.manager, get(paymentPath(this.branch, paymentOf(cancelled))))
			.getContentAsString();
		assertThat(JsonPath.<List<String>>read(settledView, "$.labels")).isEmpty();
	}

	@Test
	void eachRowShowsItsOldestOpenRefundWithWhoCreatedAndApprovedIt() throws Exception {
		Instant t0 = Instant.parse("2026-12-01T03:00:00Z");
		UUID anna = staffNamed("Nguyễn Thị Anna");
		UUID binh = staffNamed("Trần Văn Bình");
		String none = placeOrder(this.customer, this.branch, 1);
		transaction(none, "CUSTOMER_REPORTED", null);
		String system = placeOrder(this.customer, this.branch, 1);
		set(system, "settlement_status = 'CANCELLED', paid_amount = 30000");
		UUID systemRefund = refund(system, "REQUESTED", null, null, t0);
		String approved = placeOrder(this.customer, this.branch, 1);
		set(approved, "settlement_status = 'PAID', paid_amount = payable_amount");
		UUID approvedRefund = refund(approved, "APPROVED", anna, binh, t0.plusSeconds(60));
		String several = placeOrder(this.customer, this.branch, 1);
		set(several, "settlement_status = 'PAID', paid_amount = payable_amount");
		refund(several, "COMPLETED", anna, binh, t0.minusSeconds(600)); // closed: neither shown nor counted
		UUID oldestOpen = refund(several, "REQUESTED", anna, null, t0.plusSeconds(120));
		refund(several, "PROCESSING", binh, anna, t0.plusSeconds(180));

		String body = queue(null, 0, 50).getContentAsString();

		assertThat(JsonPath.<Object>read(body, item(body, none) + ".openRefund")).as("no refund").isNull();

		String s = item(body, system) + ".openRefund";
		assertThat(JsonPath.<String>read(body, s + ".refundId")).isEqualTo(systemRefund.toString());
		assertThat(JsonPath.<Integer>read(body, s + ".amount")).isEqualTo(10000);
		assertThat(JsonPath.<String>read(body, s + ".status")).isEqualTo("REQUESTED");
		assertThat(JsonPath.<String>read(body, s + ".method")).isEqualTo("CASH");
		assertThat(JsonPath.<String>read(body, s + ".createdBy.type")).isEqualTo("SYSTEM");
		assertThat(JsonPath.<Object>read(body, s + ".createdBy.displayName")).as("a SYSTEM refund has no name (G6)")
			.isNull();
		assertThat(JsonPath.<String>read(body, s + ".createdAt")).isEqualTo("2026-12-01T03:00:00Z");
		assertThat(JsonPath.<Object>read(body, s + ".approvedBy")).isNull();
		assertThat(JsonPath.<Object>read(body, s + ".approvedAt")).isNull();
		assertThat(JsonPath.<Integer>read(body, s + ".openRefundCount")).isEqualTo(1);

		String a = item(body, approved) + ".openRefund";
		assertThat(JsonPath.<String>read(body, a + ".refundId")).isEqualTo(approvedRefund.toString());
		assertThat(JsonPath.<String>read(body, a + ".status")).isEqualTo("APPROVED");
		assertThat(JsonPath.<String>read(body, a + ".createdBy.type")).isEqualTo("STAFF");
		assertThat(JsonPath.<String>read(body, a + ".createdBy.displayName")).isEqualTo("Nguyễn Thị Anna");
		assertThat(JsonPath.<String>read(body, a + ".approvedBy.displayName")).isEqualTo("Trần Văn Bình");
		assertThat(JsonPath.<String>read(body, a + ".approvedAt")).isEqualTo("2026-12-01T03:11:00Z");

		String m = item(body, several) + ".openRefund";
		assertThat(JsonPath.<String>read(body, m + ".refundId")).as("the oldest open one").isEqualTo(oldestOpen.toString());
		assertThat(JsonPath.<Integer>read(body, m + ".openRefundCount")).as("REQUESTED + PROCESSING").isEqualTo(2);
		assertThat(JsonPath.<Object>read(body, m + ".approvedBy")).isNull();
	}

	@Test
	void aPageCostsTheSameQueriesWhateverItsSize() throws Exception {
		UUID asker = staffNamed("Lê Thu Hà");
		UUID approver = staffNamed("Phạm Minh");
		for (int i = 0; i < 4; i++) {
			String orderId = placeOrder(this.customer, this.branch, 1);
			transaction(orderId, "CUSTOMER_REPORTED", null);
			// open refunds with Staff names on every row (BE #231): their names come in one lookup per page
			refund(orderId, "APPROVED", asker, approver, Instant.now());
			refund(orderId, "REQUESTED", null, null, Instant.now());
		}

		queriesFor(2); // warms the session caches
		int small = queriesFor(1);
		int large = queriesFor(4);

		// the session checks of the request use JdbcClient too: what matters is that the size changes nothing
		assertThat(large).isEqualTo(small);
		String second = queue(null, 1, 3).getContentAsString();
		assertThat(JsonPath.<List<String>>read(second, "$.items")).hasSize(1);
		assertThat(JsonPath.<Integer>read(second, "$.page.totalPages")).isEqualTo(2);
	}

	@Test
	void reusedEvidenceIsFlagged() throws Exception {
		UUID evidence = evidence("ACTIVE");
		String first = placeOrder(this.customer, this.branch, 1);
		String second = placeOrder(this.customer, this.branch, 1);
		String alone = placeOrder(this.customer, this.branch, 1);
		transaction(first, "CUSTOMER_REPORTED", evidence);
		transaction(second, "CUSTOMER_REPORTED", evidence);
		transaction(alone, "CUSTOMER_REPORTED", evidence("ACTIVE"));

		String body = queue(null, 0, 50).getContentAsString();

		assertThat(JsonPath.<List<Boolean>>read(body, "$.items[*].reportedTransactions[0].evidenceUsedElsewhere"))
			.containsExactly(true, true, false);
	}

	@Test
	void theQueueNeedsPaymentViewAtTheBranch() throws Exception {
		assertProblem(perform(staffAt(this.branch, "BARISTA"), get(queuePath(this.branch))), 403,
				"PERMISSION_DENIED");
		assertProblem(perform(staffAt(branchWithPickup(null), "MANAGER"), get(queuePath(this.branch))), 403,
				"BRANCH_SCOPE_DENIED");
	}

	// --- payment ------------------------------------------------------------------------------------------------

	@Test
	void staffSeeThePaymentWithItsLabelsAndTransactions() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		UUID evidence = evidence("ACTIVE");
		UUID transaction = transaction(orderId, "CUSTOMER_REPORTED", evidence);
		String paymentId = paymentOf(orderId);

		MockHttpServletResponse found = perform(this.manager, get(paymentPath(this.branch, paymentId)));

		assertThat(found.getStatus()).as(found.getContentAsString()).isEqualTo(200);
		String body = found.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.orderId")).isEqualTo(orderId);
		assertThat(JsonPath.<String>read(body, "$.branchId")).isEqualTo(this.branch.toString());
		assertThat(JsonPath.<String>read(body, "$.orderCode")).isNotBlank();
		assertThat(JsonPath.<List<String>>read(body, "$.labels")).containsExactly("PENDING_VERIFICATION");
		assertThat(JsonPath.<String>read(body, "$.transactions[0].transactionId")).isEqualTo(transaction.toString());
		assertThat(JsonPath.<Boolean>read(body, "$.transactions[0].hasEvidence")).isTrue();
		assertThat(JsonPath.<Object>read(body, "$.transactions[0].providerReference")).isNull();
	}

	@Test
	void aPaymentOfAnotherBranchIsNotFound() throws Exception {
		UUID other = branchWithPickup(null);
		String paymentId = paymentOf(placeOrder(this.customer, other, 1));

		assertProblem(perform(this.manager, get(paymentPath(this.branch, paymentId))), 404, "PAYMENT_NOT_FOUND");
		assertProblem(perform(this.manager, get(paymentPath(this.branch, UUID.randomUUID().toString()))), 404,
				"PAYMENT_NOT_FOUND");
	}

	// --- evidence -----------------------------------------------------------------------------------------------

	@Test
	void evidenceIsAFiveMinuteSignedLink() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		UUID evidence = evidence("ACTIVE");
		UUID transaction = transaction(orderId, "CUSTOMER_REPORTED", evidence);
		Instant before = Instant.now();

		MockHttpServletResponse link = perform(this.manager,
				get(paymentPath(this.branch, paymentOf(orderId)) + "/transactions/" + transaction + "/evidence"));

		assertThat(link.getStatus()).as(link.getContentAsString()).isEqualTo(200);
		assertThat(link.getHeader("Cache-Control")).isEqualTo("no-store");
		String body = link.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.url")).contains("hayi-private-test/payment-evidence/" + evidence)
			.contains("X-Amz-Expires=300")
			.contains("X-Amz-Signature");
		assertThat(Instant.parse(JsonPath.read(body, "$.expiresAt")))
			.isBetween(before.plus(Duration.ofMinutes(5)).minusSeconds(1), Instant.now().plus(Duration.ofMinutes(5)));
	}

	@Test
	void evidenceThatIsMissingOrElsewhereIsNotFound() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		String paymentId = paymentOf(orderId);
		UUID none = transaction(orderId, "CUSTOMER_REPORTED", null);
		UUID archived = transaction(orderId, "CUSTOMER_REPORTED", evidence("ARCHIVED"));
		UUID other = branchWithPickup(null);
		String otherOrder = placeOrder(this.customer, other, 1);
		UUID elsewhere = transaction(otherOrder, "CUSTOMER_REPORTED", evidence("ACTIVE"));

		assertProblem(perform(this.manager, get(evidencePath(this.branch, paymentId, none))), 404,
				"PAYMENT_EVIDENCE_NOT_FOUND");
		assertProblem(perform(this.manager, get(evidencePath(this.branch, paymentId, archived))), 404,
				"PAYMENT_EVIDENCE_NOT_FOUND");
		assertProblem(perform(this.manager, get(evidencePath(this.branch, paymentId, UUID.randomUUID()))), 404,
				"PAYMENT_TRANSACTION_NOT_FOUND");
		assertProblem(perform(this.manager, get(evidencePath(this.branch, paymentId, elsewhere))), 404,
				"PAYMENT_TRANSACTION_NOT_FOUND");
		assertProblem(perform(this.manager, get(evidencePath(this.branch, paymentOf(otherOrder), elsewhere))), 404,
				"PAYMENT_NOT_FOUND");
		assertProblem(perform(staffAt(this.branch, "BARISTA"), get(evidencePath(this.branch, paymentId, none))), 403,
				"PERMISSION_DENIED");
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	// --- hardening (BE #175) ------------------------------------------------------------------------------------

	@Test
	void sortAcceptsOnlyTheDocumentedOrder() throws Exception {
		String reported = placeOrder(this.customer, this.branch, 1);
		transaction(reported, "CUSTOMER_REPORTED", null);

		MockHttpServletResponse sorted = perform(this.manager,
				get(queuePath(this.branch)).param("sort", "paymentDueAt,asc"));
		assertThat(sorted.getStatus()).as(sorted.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<List<String>>read(sorted.getContentAsString(), "$.items[*].orderId"))
			.containsExactly(reported);

		assertProblem(perform(this.manager, get(queuePath(this.branch)).param("sort", "createdAt,desc")), 400,
				"VALIDATION_FAILED");
	}

	@Test
	void aPaymentWithoutItsOrderIsADataError() {
		UUID orphanOrder = UuidV7.generate();
		UUID payment = payment(orphanOrder, "UNPAID", "REVIEW_REQUIRED");

		assertThatThrownBy(() -> this.branchReviews.queue(this.branch, null, 0, 50))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageContaining(payment.toString())
			.hasMessageContaining(orphanOrder.toString());
	}

	@Test
	void theQueueReadsOnlyCandidatesOfALongHistory() {
		this.jdbc.sql("""
				INSERT INTO pay_payment (id, order_id, branch_id, payer_customer_id, payment_method,
				  prepayment_requirement, payable_amount, paid_amount, settlement_status, created_at, updated_at)
				WITH RECURSIVE n (i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 1000)
				SELECT UUID_TO_BIN(UUID()), UUID_TO_BIN(UUID()), ?, UUID_TO_BIN(UUID()), 'PAY_AT_STORE', 'NOT_REQUIRED',
				  50000, 50000, 'PAID', NOW(6), NOW(6)
				FROM n CROSS JOIN (SELECT 1 AS k UNION ALL SELECT 2 UNION ALL SELECT 3) three
				""").param(UuidBinary.toBytes(this.branch)).update();
		// QR orders the Review Auto-cancel (BE #165) cancelled with the deposit never paid: out of the queue too
		this.jdbc.sql("""
				INSERT INTO pay_payment (id, order_id, branch_id, payer_customer_id, payment_method,
				  prepayment_requirement, payable_amount, required_prepayment_amount, settlement_status, workflow_state,
				  created_at, updated_at)
				WITH RECURSIVE n (i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM n WHERE i < 1000)
				SELECT UUID_TO_BIN(UUID()), UUID_TO_BIN(UUID()), ?, UUID_TO_BIN(UUID()), 'MANUAL_QR_TRANSFER',
				  'PARTIAL_PREPAYMENT_REQUIRED', 50000, 20000, 'CANCELLED', 'REVIEW_REQUIRED', NOW(6), NOW(6)
				FROM n
				""").param(UuidBinary.toBytes(this.branch)).update();
		// and each of them carries a Refund long completed (BE #188): closed refunds are history too
		this.jdbc.sql("""
				INSERT INTO pay_refund (id, payment_id, refund_code, amount, status, method, reason_code,
				  completed_at, created_at, updated_at)
				SELECT UUID_TO_BIN(UUID()), p.id, CONCAT('HYRF', LEFT(REPLACE(UUID(), '-', ''), 20)), 10000, 'COMPLETED',
				  'CASH', 'ORDER_CANCELLED', NOW(6), NOW(6), NOW(6)
				FROM pay_payment p WHERE p.branch_id = ? AND p.settlement_status = 'CANCELLED'
				""").param(UuidBinary.toBytes(this.branch)).update();
		UUID review = payment(UuidV7.generate(), "UNPAID", "REVIEW_REQUIRED");

		long[] rowsRead = new long[1];
		PaymentReviews.ReviewPage page = this.transactions.execute(tx -> {
			long before = rowsRead();
			PaymentReviews.ReviewPage found = this.paymentReviews.queue(this.branch, null, 0, 50);
			rowsRead[0] = rowsRead() - before;
			return found;
		});

		assertThat(page.items()).extracting(PaymentReviews.ReviewItem::paymentId).containsExactly(review);
		assertThat(rowsRead[0])
			.as("rows read for 4001 Payments of the Branch: 3000 settled, 1000 cancelled unpaid QR with a completed Refund")
			.isLessThan(1000);
	}

	/** Rows this connection read by index range or by scan so far. */
	private long rowsRead() {
		return this.jdbc.sql("""
				SELECT SUM(VARIABLE_VALUE) FROM performance_schema.session_status
				WHERE VARIABLE_NAME IN ('Handler_read_next', 'Handler_read_rnd_next')
				""").query(Long.class).single();
	}

	/** A Payment of this Branch written directly, for states Create Order does not make. */
	private UUID payment(UUID orderId, String settlementStatus, String workflowState) {
		UUID id = UuidV7.generate();
		this.jdbc.sql("""
				INSERT INTO pay_payment (id, order_id, branch_id, payer_customer_id, payment_method,
				  prepayment_requirement, payable_amount, settlement_status, workflow_state, created_at, updated_at)
				VALUES (?, ?, ?, ?, 'PAY_AT_STORE', 'NOT_REQUIRED', 50000, ?, ?, NOW(6), NOW(6))
				""")
			.params(UuidBinary.toBytes(id), UuidBinary.toBytes(orderId), UuidBinary.toBytes(this.branch),
					UuidBinary.toBytes(UuidV7.generate()), settlementStatus, workflowState)
			.update();
		return id;
	}

	private int queriesFor(int size) throws Exception {
		clearInvocations(this.spiedJdbc);
		assertThat(queue(null, 0, size).getStatus()).isEqualTo(200);
		return (int) mockingDetails(this.spiedJdbc).getInvocations()
			.stream()
			.filter(invocation -> invocation.getMethod().getName().equals("sql"))
			.count();
	}

	private MockHttpServletResponse queue(String label, int page, int size) throws Exception {
		var request = get(queuePath(this.branch)).param("page", String.valueOf(page))
			.param("size", String.valueOf(size));
		if (label != null) {
			request = request.param("label", label);
		}
		return perform(this.manager, request);
	}

	private static String queuePath(UUID branchId) {
		return "/api/backoffice/v1/branches/" + branchId + "/payment-review-queue";
	}

	private static String paymentPath(UUID branchId, String paymentId) {
		return "/api/backoffice/v1/branches/" + branchId + "/payments/" + paymentId;
	}

	private static String evidencePath(UUID branchId, String paymentId, UUID transactionId) {
		return paymentPath(branchId, paymentId) + "/transactions/" + transactionId + "/evidence";
	}

	private String paymentOf(String orderId) {
		return this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM pay_payment WHERE order_id = UUID_TO_BIN(?)")
			.param(orderId)
			.query(String.class)
			.single();
	}

	private void set(String orderId, String assignments) {
		this.jdbc.sql("UPDATE pay_payment SET " + assignments + " WHERE order_id = UUID_TO_BIN(?)")
			.param(orderId)
			.update();
	}

	private void deposit(String orderId, long required, Instant dueAt) {
		this.jdbc.sql("UPDATE pay_payment SET payment_method = 'MANUAL_QR_TRANSFER',"
				+ " prepayment_requirement = 'PARTIAL_PREPAYMENT_REQUIRED', required_prepayment_amount = ?,"
				+ " payment_due_at = ? WHERE order_id = UUID_TO_BIN(?)")
			.params(required, dueAt, orderId)
			.update();
	}

	private UUID transaction(String orderId, String status, UUID evidence) {
		UUID id = UuidV7.generate();
		Instant now = Instant.now();
		this.jdbc.sql("""
				INSERT INTO pay_payment_transaction (id, payment_id, transaction_code, method, amount, status,
				  evidence_object_id, customer_reported_at, expires_at, created_at, updated_at)
				SELECT ?, p.id, ?, 'MANUAL_QR_TRANSFER', 50000, ?, ?, ?, ?, ?, ?
				FROM pay_payment p WHERE p.order_id = UUID_TO_BIN(?)
				""").params(UuidBinary.toBytes(id), "HYPAY" + id.toString().substring(28).toUpperCase(), status,
				(evidence != null) ? UuidBinary.toBytes(evidence) : null,
				"CUSTOMER_REPORTED".equals(status) ? now : null, now.plus(Duration.ofMinutes(30)), now, now, orderId)
			.update();
		return id;
	}

	/** A Refund of 10 000 ₫ of the Order's Payment; {@code requestedBy} {@code null} is {@code SYSTEM} (G6). */
	private UUID refund(String orderId, String status, UUID requestedBy) {
		UUID id = UuidV7.generate();
		Instant now = Instant.now();
		this.jdbc.sql("""
				INSERT INTO pay_refund (id, payment_id, refund_code, amount, status, method, reason_code,
				  requested_by_user_id, created_at, updated_at)
				SELECT ?, p.id, ?, 10000, ?, 'CASH', ?, ?, ?, ?
				FROM pay_payment p WHERE p.order_id = UUID_TO_BIN(?)
				""").params(UuidBinary.toBytes(id), "HYRF" + id.toString().substring(24).toUpperCase(), status,
				(requestedBy != null) ? "CUSTOMER_REQUEST" : "ORDER_CANCELLED",
				(requestedBy != null) ? UuidBinary.toBytes(requestedBy) : null, now, now, orderId)
			.update();
		return id;
	}

	/**
	 * A Refund of 10 000 ₫ created at {@code createdAt}; {@code requestedBy} {@code null} is {@code SYSTEM} (G6), an
	 * {@code approvedBy} is approved 10 minutes after creation.
	 */
	private UUID refund(String orderId, String status, UUID requestedBy, UUID approvedBy, Instant createdAt) {
		UUID id = UuidV7.generate();
		this.jdbc.sql("""
				INSERT INTO pay_refund (id, payment_id, refund_code, amount, status, method, reason_code,
				  requested_by_user_id, approved_by_user_id, approved_at, completed_at, created_at, updated_at)
				SELECT ?, p.id, ?, 10000, ?, 'CASH', ?, ?, ?, ?, ?, ?, ?
				FROM pay_payment p WHERE p.order_id = UUID_TO_BIN(?)
				""").params(UuidBinary.toBytes(id), "HYRF" + id.toString().substring(24).toUpperCase(), status,
				(requestedBy != null) ? "CUSTOMER_REQUEST" : "ORDER_CANCELLED",
				(requestedBy != null) ? UuidBinary.toBytes(requestedBy) : null,
				(approvedBy != null) ? UuidBinary.toBytes(approvedBy) : null,
				(approvedBy != null) ? createdAt.plus(Duration.ofMinutes(10)) : null,
				"COMPLETED".equals(status) ? createdAt.plus(Duration.ofMinutes(20)) : null, createdAt, createdAt,
				orderId)
			.update();
		return id;
	}

	/** A Staff profile with this name (only the name matters here); returns its user id. */
	private UUID staffNamed(String fullName) {
		UUID userId = UuidV7.generate();
		Instant now = Instant.now();
		this.jdbc.sql("""
				INSERT INTO stf_staff_profile (id, user_id, employee_code, full_name, status, created_at, updated_at)
				VALUES (?, ?, ?, ?, 'ACTIVE', ?, ?)
				""").params(UuidBinary.toBytes(UuidV7.generate()), UuidBinary.toBytes(userId),
				"E" + UUID.randomUUID().toString().substring(0, 8), fullName, now, now).update();
		return userId;
	}

	/** JSONPath of the queue row of this Order in {@code body}. */
	private static String item(String body, String orderId) {
		int index = JsonPath.<List<String>>read(body, "$.items[*].orderId").indexOf(orderId);
		assertThat(index).as("row of order " + orderId).isNotNegative();
		return "$.items[" + index + "]";
	}

	private UUID evidence(String status) {
		UUID id = UuidV7.generate();
		Instant now = Instant.now();
		this.jdbc.sql("""
				INSERT INTO sto_stored_object (id, provider, bucket, object_key, purpose, status, visibility,
				  created_at, updated_at, version)
				VALUES (?, 'S3', 'hayi-private-test', ?, 'PAYMENT_EVIDENCE', ?, 'PRIVATE', ?, ?, 0)
				""").params(UuidBinary.toBytes(id), "payment-evidence/" + id + ".png", status, now, now).update();
		return id;
	}

}
