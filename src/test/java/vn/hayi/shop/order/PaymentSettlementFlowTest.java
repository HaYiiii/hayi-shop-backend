package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Staff verify, reject and collect (BE #162, API 05 §3.2, Payment §9.7, §9.11, Decision BD1, BI). Orders are placed
 * through Create Order; the QR deposit and reported transfers are set with SQL.
 */
class PaymentSettlementFlowTest extends CustomerOrderTestSupport {

	Session manager;

	String orderId;

	String paymentId;

	long payable;

	@BeforeEach
	void setUpPayment() throws Exception {
		this.manager = staffAt(this.branch, "MANAGER");
		this.orderId = placeOrder(this.customer, this.branch, 1);
		this.jdbc.sql("UPDATE pay_payment SET payment_method = 'MANUAL_QR_TRANSFER',"
				+ " prepayment_requirement = 'PARTIAL_PREPAYMENT_REQUIRED', required_prepayment_amount = 20000,"
				+ " payment_due_at = ? WHERE order_id = UUID_TO_BIN(?)")
			.params(Instant.now().plus(Duration.ofMinutes(20)), this.orderId)
			.update();
		this.paymentId = this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM pay_payment WHERE order_id = UUID_TO_BIN(?)")
			.param(this.orderId)
			.query(String.class)
			.single();
		this.payable = count("SELECT payable_amount FROM pay_payment WHERE id = UUID_TO_BIN(?)", this.paymentId);
	}

	// --- verify -------------------------------------------------------------------------------------------------

	@Test
	void verifyingLessThanAskedLeavesThePaymentPartiallyPaidAndUnderpaid() throws Exception {
		UUID reported = transaction("CUSTOMER_REPORTED", 20_000);
		reportedWorkflow();

		MockHttpServletResponse verified = verify(reported, 15_000, "FT-UNDER-" + reported, UUID.randomUUID());

		assertThat(verified.getStatus()).as(verified.getContentAsString()).isEqualTo(200);
		String body = verified.getContentAsString();
		assertThat(JsonPath.<Integer>read(body, "$.payment.paidAmount")).isEqualTo(15_000);
		assertThat(JsonPath.<String>read(body, "$.payment.settlementStatus")).isEqualTo("PARTIALLY_PAID");
		assertThat(JsonPath.<String>read(body, "$.payment.workflowState")).isEqualTo("NONE");
		assertThat(JsonPath.<List<String>>read(body, "$.payment.labels")).contains("PARTIALLY_PAID", "UNDERPAYMENT");
		assertThat(JsonPath.<String>read(body, "$.payment.transactions[0].status")).isEqualTo("SUCCEEDED");
		assertThat(JsonPath.<Integer>read(body, "$.payment.transactions[0].amount")).isEqualTo(20_000);
		assertThat(JsonPath.<Integer>read(body, "$.payment.transactions[0].receivedAmount")).isEqualTo(15_000);
		assertThat(JsonPath.<Boolean>read(body, "$.orderEligibleForConfirmation")).isFalse();
		assertThat(orderStatus()).as("verify never confirms the Order").isEqualTo("PENDING");
		assertThat(count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?) AND action = ?",
				this.paymentId, "PAYMENT_VERIFY"))
			.isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'PaymentChanged'", this.paymentId))
			.isEqualTo(1);
	}

	@Test
	void verifyingMoreThanPayableIsPaidAndOverpaid() throws Exception {
		UUID late = transaction("EXPIRED", 20_000);

		String body = verify(late, this.payable + 5_000, "FT-OVER-" + late, UUID.randomUUID()).getContentAsString();

		assertThat(JsonPath.<String>read(body, "$.payment.settlementStatus")).isEqualTo("PAID");
		assertThat(JsonPath.<List<String>>read(body, "$.payment.labels")).contains("OVERPAYMENT");
		assertThat(JsonPath.<Boolean>read(body, "$.orderEligibleForConfirmation")).isTrue();
	}

	@Test
	void theOrderCanBeConfirmedExactlyWhenTheAnswerSaysSo() throws Exception {
		UUID reported = transaction("CUSTOMER_REPORTED", 20_000);
		String partial = verify(reported, 15_000, "FT-CONF1-" + reported, UUID.randomUUID()).getContentAsString();
		assertThat(JsonPath.<Boolean>read(partial, "$.orderEligibleForConfirmation")).isFalse();
		assertThat(confirm().getStatus()).isEqualTo(422);

		String met = collect("PAY_AT_STORE", 5_000, null, UUID.randomUUID()).getContentAsString();

		assertThat(JsonPath.<Boolean>read(met, "$.orderEligibleForConfirmation")).isTrue();
		MockHttpServletResponse confirmed = confirm();
		assertThat(confirmed.getStatus()).as(confirmed.getContentAsString()).isEqualTo(200);
		assertThat(orderStatus()).isEqualTo("CONFIRMED");
	}

	@Test
	void anotherReportedTransferKeepsThePaymentPending() throws Exception {
		UUID first = transaction("CUSTOMER_REPORTED", 20_000);
		transaction("CUSTOMER_REPORTED", 20_000);
		reportedWorkflow();

		String body = verify(first, 20_000, "FT-KEEP-" + first, UUID.randomUUID()).getContentAsString();

		assertThat(JsonPath.<String>read(body, "$.payment.workflowState")).isEqualTo("PENDING_VERIFICATION");
		assertThat(JsonPath.<Boolean>read(body, "$.orderEligibleForConfirmation")).isTrue();
	}

	@Test
	void aReviewEndsOnceTheDepositIsVerified() throws Exception {
		UUID late = transaction("EXPIRED", 20_000);
		this.jdbc.sql("UPDATE pay_payment SET workflow_state = 'REVIEW_REQUIRED', review_required_at = ?,"
				+ " review_expires_at = ? WHERE id = UUID_TO_BIN(?)")
			.params(Instant.now(), Instant.now().plus(Duration.ofMinutes(30)), this.paymentId)
			.update();

		String body = verify(late, 20_000, "FT-REVIEW-" + late, UUID.randomUUID()).getContentAsString();

		assertThat(JsonPath.<String>read(body, "$.payment.workflowState")).isEqualTo("NONE");
		assertThat(count("SELECT COUNT(*) FROM pay_payment WHERE id = UUID_TO_BIN(?) AND review_expires_at IS NULL",
				this.paymentId))
			.isEqualTo(1);
	}

	@Test
	void aBankReferenceCountsOnce() throws Exception {
		UUID first = transaction("CUSTOMER_REPORTED", 20_000);
		UUID second = transaction("CUSTOMER_REPORTED", 20_000);
		String reference = "FT-DUP-" + first;
		assertThat(verify(first, 20_000, reference, UUID.randomUUID()).getStatus()).isEqualTo(200);

		assertProblem(verify(second, 20_000, "  " + reference + " ", UUID.randomUUID()), 409,
				"PAYMENT_REFERENCE_DUPLICATE");
		assertProblem(collect("MANUAL_QR_TRANSFER", 20_000, reference, UUID.randomUUID()), 409,
				"PAYMENT_REFERENCE_DUPLICATE");
		assertThat(paid()).isEqualTo(20_000);
	}

	@Test
	void aSettledTransactionIsNotVerifiedAgain() throws Exception {
		UUID reported = transaction("CUSTOMER_REPORTED", 20_000);
		verify(reported, 20_000, "FT-ONCE-" + reported, UUID.randomUUID());

		assertProblem(verify(reported, 20_000, "FT-AGAIN-" + reported, UUID.randomUUID()), 409,
				"PAYMENT_TRANSACTION_INVALID_STATE");
		assertProblem(reject(transaction("FAILED", 20_000), "x", null), 409, "PAYMENT_TRANSACTION_INVALID_STATE");
		assertThat(paid()).isEqualTo(20_000);
	}

	@Test
	void aReplayedVerifyHasNoSecondEffect() throws Exception {
		UUID reported = transaction("CUSTOMER_REPORTED", 20_000);
		UUID key = UUID.randomUUID();

		MockHttpServletResponse first = verify(reported, 20_000, "FT-REPLAY-" + reported, key);
		MockHttpServletResponse replay = verify(reported, 20_000, "FT-REPLAY-" + reported, key);

		assertThat(replay.getStatus()).isEqualTo(200);
		assertThat(replay.getHeader("Idempotent-Replayed")).isEqualTo("true");
		assertThat(replay.getContentAsString()).isEqualTo(first.getContentAsString());
		assertThat(paid()).isEqualTo(20_000);
		assertProblem(verify(reported, 20_000, "FT-REPLAY-" + reported, null), 428, "IDEMPOTENCY_KEY_REQUIRED");
	}

	@Test
	void concurrentCollectionsAddUpExactly() throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			List<Callable<MockHttpServletResponse>> calls = List.of(
					() -> collect("PAY_AT_STORE", 10_000, null, UUID.randomUUID()),
					() -> collect("PAY_AT_STORE", 10_000, null, UUID.randomUUID()),
					() -> collect("PAY_AT_STORE", 10_000, null, UUID.randomUUID()),
					() -> collect("PAY_AT_STORE", 10_000, null, UUID.randomUUID()));
			for (Future<MockHttpServletResponse> done : pool.invokeAll(calls)) {
				assertThat(done.get().getStatus()).as(done.get().getContentAsString()).isEqualTo(200);
			}
		}
		finally {
			pool.shutdownNow();
		}
		assertThat(paid()).isEqualTo(40_000);
		assertThat(count("SELECT COALESCE(SUM(received_amount), 0) FROM pay_payment_transaction"
				+ " WHERE payment_id = UUID_TO_BIN(?) AND status = 'SUCCEEDED'", this.paymentId))
			.isEqualTo(40_000);
	}

	// --- cancel while money is held (Decision BI13) -------------------------------------------------------------

	@Test
	void anOrderHoldingVerifiedMoneyIsNotCancelledOnAnyPath() throws Exception {
		assertThat(collect("PAY_AT_STORE", 10_000, null, UUID.randomUUID()).getStatus()).isEqualTo(200);

		assertProblem(perform(this.customer, post("/api/customer/v1/orders/" + this.orderId + "/cancel")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"reasonCode\": \"CHANGED_MIND\"}")), 409, "ORDER_CANCEL_REFUND_REQUIRED");
		assertProblem(perform(this.manager, post(
				"/api/backoffice/v1/branches/" + this.branch + "/orders/" + this.orderId + "/cancel")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"reasonCode\": \"CUSTOMER_REQUEST\"}")), 409, "ORDER_CANCEL_REFUND_REQUIRED");
		String unpaid = placeOrder(this.customer, this.branch, 1);
		MockHttpServletResponse bulk = perform(this.manager,
				post("/api/backoffice/v1/branches/" + this.branch + "/orders/bulk/cancel")
					.header("Idempotency-Key", UUID.randomUUID().toString())
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"orderIds\": [\"" + this.orderId + "\", \"" + unpaid
							+ "\"], \"reasonCode\": \"CUSTOMER_REQUEST\"}"));

		assertThat(bulk.getStatus()).as(bulk.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<List<String>>read(bulk.getContentAsString(), "$.results[*].status"))
			.containsExactly("FAILED", "SUCCEEDED");
		assertThat(JsonPath.<String>read(bulk.getContentAsString(), "$.results[0].code"))
			.isEqualTo("ORDER_CANCEL_REFUND_REQUIRED");
		assertThat(orderStatus()).isEqualTo("PENDING");
		assertThat(paid()).isEqualTo(10_000);
		assertThat(count("SELECT COUNT(*) FROM pay_payment WHERE id = UUID_TO_BIN(?)"
				+ " AND settlement_status = 'PARTIALLY_PAID'", this.paymentId))
			.isEqualTo(1);
	}

	@Test
	void anOrderWhoseOnlyTransferWasRejectedIsStillCancelled() throws Exception {
		UUID reported = transaction("CUSTOMER_REPORTED", 20_000);
		reject(reported, "Không thấy tiền về", null);

		MockHttpServletResponse cancelled = perform(this.customer,
				post("/api/customer/v1/orders/" + this.orderId + "/cancel").contentType(MediaType.APPLICATION_JSON)
					.content("{\"reasonCode\": \"CHANGED_MIND\"}"));

		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);
		assertThat(count("SELECT COUNT(*) FROM pay_payment WHERE id = UUID_TO_BIN(?)"
				+ " AND settlement_status = 'CANCELLED'", this.paymentId))
			.isEqualTo(1);
	}

	// --- reject -------------------------------------------------------------------------------------------------

	@Test
	void rejectingTheOnlyReportedTransferLeavesNothingWaiting() throws Exception {
		UUID reported = transaction("CUSTOMER_REPORTED", 20_000);
		reportedWorkflow();

		MockHttpServletResponse rejected = reject(reported, "Không thấy tiền về", null);

		assertThat(rejected.getStatus()).as(rejected.getContentAsString()).isEqualTo(200);
		String body = rejected.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.payment.workflowState")).isEqualTo("NONE");
		assertThat(JsonPath.<String>read(body, "$.payment.settlementStatus")).isEqualTo("UNPAID");
		assertThat(JsonPath.<String>read(body, "$.payment.transactions[0].status")).isEqualTo("FAILED");
		assertThat(JsonPath.<String>read(body, "$.payment.transactions[0].failureReason"))
			.isEqualTo("Không thấy tiền về");
		assertThat(count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?) AND action = ?",
				this.paymentId, "PAYMENT_REJECT"))
			.isEqualTo(1);
	}

	// --- collect ------------------------------------------------------------------------------------------------

	@Test
	void collectingAtTheCounterPaysTheOrder() throws Exception {
		MockHttpServletResponse collected = collect("PAY_AT_STORE", this.payable, null, UUID.randomUUID());

		assertThat(collected.getStatus()).as(collected.getContentAsString()).isEqualTo(200);
		String body = collected.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.payment.settlementStatus")).isEqualTo("PAID");
		assertThat(JsonPath.<String>read(body, "$.payment.transactions[0].method")).isEqualTo("PAY_AT_STORE");
		assertThat(JsonPath.<String>read(body, "$.payment.transactions[0].transactionCode")).startsWith("HYCOL");
		assertThat(JsonPath.<Boolean>read(body, "$.orderEligibleForConfirmation")).isTrue();
		assertThat(count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?) AND action = ?",
				this.paymentId, "PAYMENT_COLLECT"))
			.isEqualTo(1);
	}

	@Test
	void anOffAppTransferNeedsItsBankReference() throws Exception {
		assertProblem(collect("MANUAL_QR_TRANSFER", 20_000, null, UUID.randomUUID()), 400, "VALIDATION_FAILED");
		assertThat(paid()).isZero();
	}

	@Test
	void aCancelledPaymentTakesNoMoney() throws Exception {
		this.jdbc.sql("UPDATE pay_payment SET settlement_status = 'CANCELLED' WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();

		assertProblem(collect("PAY_AT_STORE", 10_000, null, UUID.randomUUID()), 409,
				"PAYMENT_TRANSACTION_INVALID_STATE");
		assertThat(count("SELECT COUNT(*) FROM pay_payment_transaction WHERE payment_id = UUID_TO_BIN(?)",
				this.paymentId))
			.isZero();
	}

	@Test
	void settlingNeedsPaymentVerifyAtTheBranch() throws Exception {
		UUID reported = transaction("CUSTOMER_REPORTED", 20_000);
		Session barista = staffAt(this.branch, "BARISTA");
		Session elsewhere = staffAt(branchWithPickup(null), "MANAGER");

		assertProblem(perform(barista, collectRequest("PAY_AT_STORE", 10_000, null, UUID.randomUUID())), 403,
				"PERMISSION_DENIED");
		assertProblem(perform(elsewhere, verifyRequest(reported, 20_000, "FT-SCOPE", UUID.randomUUID())), 403,
				"BRANCH_SCOPE_DENIED");
		assertProblem(verifyOther(UUID.randomUUID()), 404, "PAYMENT_TRANSACTION_NOT_FOUND");
		assertThat(paid()).isZero();
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	private MockHttpServletResponse verify(UUID transactionId, long received, String reference, UUID key)
			throws Exception {
		return perform(this.manager, verifyRequest(transactionId, received, reference, key));
	}

	private MockHttpServletResponse verifyOther(UUID transactionId) throws Exception {
		return verify(transactionId, 20_000, "FT-NONE-" + transactionId, UUID.randomUUID());
	}

	private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder verifyRequest(
			UUID transactionId, long received, String reference, UUID key) {
		var request = post(path() + "/transactions/" + transactionId + "/verify")
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"receivedAmount": %d, "providerReference": "%s", "note": "Đã thấy trong sao kê"}
					""".formatted(received, reference));
		return (key != null) ? request.header("Idempotency-Key", key.toString()) : request;
	}

	private MockHttpServletResponse reject(UUID transactionId, String reason, UUID key) throws Exception {
		var request = post(path() + "/transactions/" + transactionId + "/reject")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"reason\": \"%s\"}".formatted(reason));
		return perform(this.manager, (key != null) ? request.header("Idempotency-Key", key.toString()) : request);
	}

	private MockHttpServletResponse collect(String method, long amount, String reference, UUID key)
			throws Exception {
		return perform(this.manager, collectRequest(method, amount, reference, key));
	}

	private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder collectRequest(String method,
			long amount, String reference, UUID key) {
		String ref = (reference != null) ? "\"" + reference + "\"" : "null";
		var request = post(path() + "/collect").contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"method": "%s", "amount": %d, "providerReference": %s}
					""".formatted(method, amount, ref));
		return (key != null) ? request.header("Idempotency-Key", key.toString()) : request;
	}

	private MockHttpServletResponse confirm() throws Exception {
		return perform(this.manager,
				post("/api/backoffice/v1/branches/" + this.branch + "/orders/" + this.orderId + "/confirm")
					.contentType(MediaType.APPLICATION_JSON)
					.content("{}"));
	}

	private String path() {
		return "/api/backoffice/v1/branches/" + this.branch + "/payments/" + this.paymentId;
	}

	private long paid() {
		return count("SELECT paid_amount FROM pay_payment WHERE id = UUID_TO_BIN(?)", this.paymentId);
	}

	private String orderStatus() {
		return this.jdbc.sql("SELECT status FROM ord_order WHERE id = UUID_TO_BIN(?)")
			.param(this.orderId)
			.query(String.class)
			.single();
	}

	private void reportedWorkflow() {
		this.jdbc.sql("UPDATE pay_payment SET workflow_state = 'PENDING_VERIFICATION' WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();
	}

	private UUID transaction(String status, long amount) {
		UUID id = UuidV7.generate();
		Instant now = Instant.now();
		this.jdbc.sql("""
				INSERT INTO pay_payment_transaction (id, payment_id, transaction_code, method, amount, status,
				  customer_reported_at, expires_at, created_at, updated_at)
				VALUES (?, UUID_TO_BIN(?), ?, 'MANUAL_QR_TRANSFER', ?, ?, ?, ?, ?, ?)
				""").params(UuidBinary.toBytes(id), this.paymentId, "HYPAY" + id.toString().substring(28).toUpperCase(),
				amount, status, "CUSTOMER_REPORTED".equals(status) ? now : null, now.plus(Duration.ofMinutes(30)),
				now, now)
			.update();
		return id;
	}

}
