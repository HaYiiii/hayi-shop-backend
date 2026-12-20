package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;

/**
 * Staff request a Refund (BE #184, API 05 §3.4, Payment §9.9): it is {@code REQUESTED}, audited, idempotent, bounded by
 * the verified net paid less the open Refunds, and shown on the Payment to Staff and to the Customer. Money is put on
 * the Payment by Staff collecting at the counter.
 */
class RefundRequestFlowTest extends CustomerOrderTestSupport {

	Session manager;

	String orderId;

	String paymentId;

	@BeforeEach
	void setUpPaidPayment() throws Exception {
		this.manager = staffAt(this.branch, "MANAGER");
		this.orderId = placeOrder(this.customer, this.branch, 1);
		this.paymentId = this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM pay_payment WHERE order_id = UUID_TO_BIN(?)")
			.param(this.orderId)
			.query(String.class)
			.single();
		MockHttpServletResponse collected = perform(this.manager, post(path() + "/collect")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"method\": \"PAY_AT_STORE\", \"amount\": 100000}"));
		assertThat(collected.getStatus()).as(collected.getContentAsString()).isEqualTo(200);
	}

	@Test
	void aRequestedRefundIsShownOnThePaymentAndPaysNothingBackYet() throws Exception {
		MockHttpServletResponse requested = request(40_000, "MANUAL_BANK_TRANSFER", "CUSTOMER_REQUEST",
				"  Khách đổi ý  ", UUID.randomUUID());

		assertThat(requested.getStatus()).as(requested.getContentAsString()).isEqualTo(201);
		String body = requested.getContentAsString();
		String refundId = JsonPath.read(body, "$.refundId");
		assertThat(JsonPath.<String>read(body, "$.payment.refunds[0].refundId")).isEqualTo(refundId);
		assertThat(JsonPath.<String>read(body, "$.payment.refunds[0].status")).isEqualTo("REQUESTED");
		assertThat(JsonPath.<Integer>read(body, "$.payment.refunds[0].amount")).isEqualTo(40_000);
		assertThat(JsonPath.<String>read(body, "$.payment.refunds[0].method")).isEqualTo("MANUAL_BANK_TRANSFER");
		assertThat(JsonPath.<String>read(body, "$.payment.refunds[0].reasonCode")).isEqualTo("CUSTOMER_REQUEST");
		assertThat(JsonPath.<String>read(body, "$.payment.refunds[0].reasonText")).isEqualTo("Khách đổi ý");
		assertThat(JsonPath.<String>read(body, "$.payment.refunds[0].refundCode")).matches("HYRF[0-9A-Z]{8}");
		assertThat(JsonPath.<String>read(body, "$.payment.refunds[0].requestedByUserId")).isNotNull();
		assertThat(JsonPath.<Integer>read(body, "$.payment.refundedAmount")).isZero();
		assertThat(JsonPath.<Integer>read(body, "$.payment.verifiedNetPaidAmount")).isEqualTo(100_000);
		assertThat(count("SELECT COUNT(*) FROM pay_refund WHERE payment_id = UUID_TO_BIN(?)", this.paymentId))
			.isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?) AND action = ?",
				this.paymentId, "REFUND_REQUEST"))
			.isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'PaymentChanged' AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.change')) = ?",
				this.paymentId, "REFUND_REQUEST"))
			.isEqualTo(1);

		String staffView = perform(this.manager, get(path())).getContentAsString();
		assertThat(JsonPath.<String>read(staffView, "$.refunds[0].refundId")).isEqualTo(refundId);

		MockHttpServletResponse mine = perform(this.customer,
				get("/api/customer/v1/orders/" + this.orderId + "/payment"));
		assertThat(mine.getStatus()).as(mine.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(mine.getContentAsString(), "$.refunds[0].refundId")).isEqualTo(refundId);
		assertThat(JsonPath.<String>read(mine.getContentAsString(), "$.refunds[0].status")).isEqualTo("REQUESTED");
		assertThat(mine.getContentAsString()).doesNotContain("reasonText", "requestedByUserId");
	}

	@Test
	void aReplayedRequestCreatesOneRefund() throws Exception {
		UUID key = UUID.randomUUID();

		MockHttpServletResponse first = request(30_000, "CASH", "CUSTOMER_REQUEST", null, key);
		MockHttpServletResponse replay = request(30_000, "CASH", "CUSTOMER_REQUEST", null, key);

		assertThat(first.getStatus()).as(first.getContentAsString()).isEqualTo(201);
		assertThat(replay.getStatus()).isEqualTo(201);
		assertThat(replay.getHeader("Idempotent-Replayed")).isEqualTo("true");
		assertThat(replay.getContentAsString()).isEqualTo(first.getContentAsString());
		assertThat(refunds()).isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?) AND action = ?",
				this.paymentId, "REFUND_REQUEST"))
			.isEqualTo(1);
		assertProblem(request(30_000, "CASH", "CUSTOMER_REQUEST", null, null), 428, "IDEMPOTENCY_KEY_REQUIRED");
	}

	@Test
	void theWholeVerifiedNetPaidCanBeRequestedButNotOneDongMore() throws Exception {
		MockHttpServletResponse exceeded = request(100_001, "CASH", "CUSTOMER_REQUEST", null, UUID.randomUUID());
		assertProblem(exceeded, 422, "REFUND_AMOUNT_EXCEEDS_REFUNDABLE");
		// BE #200: the limit and what was asked, so the screen does not compute them.
		assertThat(JsonPath.<Integer>read(exceeded.getContentAsString(), "$.refundableAmount")).isEqualTo(100_000);
		assertThat(JsonPath.<Integer>read(exceeded.getContentAsString(), "$.requestedAmount")).isEqualTo(100_001);

		assertThat(request(100_000, "CASH", "CUSTOMER_REQUEST", null, UUID.randomUUID()).getStatus())
			.isEqualTo(201);
		assertThat(refunds()).isEqualTo(1);
	}

	@Test
	void openRefundsAreNotRefundableAgain() throws Exception {
		assertThat(request(70_000, "CASH", "CUSTOMER_REQUEST", null, UUID.randomUUID()).getStatus()).isEqualTo(201);

		assertProblem(request(30_001, "CASH", "CUSTOMER_REQUEST", null, UUID.randomUUID()), 422,
				"REFUND_AMOUNT_EXCEEDS_REFUNDABLE");
		assertThat(request(30_000, "CASH", "CUSTOMER_REQUEST", null, UUID.randomUUID()).getStatus()).isEqualTo(201);
		assertProblem(request(1, "CASH", "CUSTOMER_REQUEST", null, UUID.randomUUID()), 422,
				"REFUND_AMOUNT_EXCEEDS_REFUNDABLE");
	}

	@Test
	void closedRefundsFreeTheirAmount() throws Exception {
		request(100_000, "CASH", "CUSTOMER_REQUEST", null, UUID.randomUUID());
		this.jdbc.sql("UPDATE pay_refund SET status = 'CANCELLED' WHERE payment_id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();

		assertThat(request(100_000, "CASH", "CUSTOMER_REQUEST", null, UUID.randomUUID()).getStatus())
			.isEqualTo(201);
	}

	@Test
	void concurrentRequestsNeverPromiseMoreThanWasPaid() throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(3);
		List<Integer> statuses;
		try {
			List<Callable<MockHttpServletResponse>> calls = List.of(
					() -> request(60_000, "CASH", "CUSTOMER_REQUEST", null, UUID.randomUUID()),
					() -> request(60_000, "CASH", "CUSTOMER_REQUEST", null, UUID.randomUUID()),
					() -> request(60_000, "CASH", "CUSTOMER_REQUEST", null, UUID.randomUUID()));
			statuses = new java.util.ArrayList<>();
			for (Future<MockHttpServletResponse> done : pool.invokeAll(calls)) {
				statuses.add(done.get().getStatus());
			}
		}
		finally {
			pool.shutdownNow();
		}
		assertThat(statuses).containsExactlyInAnyOrder(201, 422, 422);
		assertThat(count("SELECT COALESCE(SUM(amount), 0) FROM pay_refund WHERE payment_id = UUID_TO_BIN(?)",
				this.paymentId))
			.isEqualTo(60_000);
	}

	@Test
	void theRequestIsValidated() throws Exception {
		// Decision BK1: a fixed list; ORDER_CANCELLED is the system's (G6); OTHER needs words.
		assertProblem(request(10_000, "CASH", "ORDER_CANCELLED", null, UUID.randomUUID()), 400, "VALIDATION_FAILED");
		assertProblem(request(10_000, "CASH", "PRICE_MATCH", null, UUID.randomUUID()), 400, "VALIDATION_FAILED");
		assertProblem(request(10_000, "CASH", "OTHER", null, UUID.randomUUID()), 400, "VALIDATION_FAILED");
		assertProblem(request(10_000, "CASH", "OTHER", "   ", UUID.randomUUID()), 400, "VALIDATION_FAILED");
		assertProblem(request(0, "CASH", "CUSTOMER_REQUEST", null, UUID.randomUUID()), 400, "VALIDATION_FAILED");
		assertProblem(request(10_000, "CHEQUE", "CUSTOMER_REQUEST", null, UUID.randomUUID()), 400,
				"VALIDATION_FAILED");
		assertProblem(request(10_000, "CASH", "CUSTOMER_REQUEST", "x".repeat(501), UUID.randomUUID()), 400,
				"VALIDATION_FAILED");
		assertThat(refunds()).isZero();
	}

	@Test
	void everyStaffReasonOfTheListIsTaken() throws Exception {
		for (String code : List.of("CUSTOMER_REQUEST", "OVERPAYMENT", "OUT_OF_STOCK", "STORE_ISSUE")) {
			assertThat(request(1_000, "CASH", code, null, UUID.randomUUID()).getStatus()).as(code).isEqualTo(201);
		}
		MockHttpServletResponse other = request(1_000, "CASH", "OTHER", "Khách chuyển nhầm", UUID.randomUUID());

		assertThat(other.getStatus()).as(other.getContentAsString()).isEqualTo(201);
		assertThat(JsonPath.<String>read(other.getContentAsString(), "$.payment.refunds[4].reasonText"))
			.isEqualTo("Khách chuyển nhầm");
		assertThat(refunds()).isEqualTo(5);
	}

	@Test
	void requestingNeedsRefundRequestAtTheBranchOfThePayment() throws Exception {
		Session barista = staffAt(this.branch, "BARISTA");
		UUID otherBranch = branchWithPickup(null);
		Session elsewhere = staffAt(otherBranch, "MANAGER");

		assertProblem(perform(barista, requestOf(path(), 10_000, UUID.randomUUID())), 403, "PERMISSION_DENIED");
		assertProblem(perform(elsewhere, requestOf(path(), 10_000, UUID.randomUUID())), 403, "BRANCH_SCOPE_DENIED");
		assertProblem(perform(elsewhere, requestOf("/api/backoffice/v1/branches/" + otherBranch + "/payments/"
				+ this.paymentId, 10_000, UUID.randomUUID())), 404, "PAYMENT_NOT_FOUND");
		assertThat(refunds()).isZero();
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	private MockHttpServletResponse request(long amount, String method, String reasonCode, String reasonText,
			UUID key) throws Exception {
		String text = (reasonText != null) ? "\"" + reasonText + "\"" : "null";
		MockHttpServletRequestBuilder request = post(path() + "/refunds").contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"amount": %d, "method": "%s", "reasonCode": "%s", "reasonText": %s}
					""".formatted(amount, method, reasonCode, text));
		return perform(this.manager, (key != null) ? request.header("Idempotency-Key", key.toString()) : request);
	}

	private static MockHttpServletRequestBuilder requestOf(String paymentPath, long amount, UUID key) {
		return post(paymentPath + "/refunds").header("Idempotency-Key", key.toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"amount\": %d, \"method\": \"CASH\", \"reasonCode\": \"CUSTOMER_REQUEST\"}".formatted(amount));
	}

	private String path() {
		return "/api/backoffice/v1/branches/" + this.branch + "/payments/" + this.paymentId;
	}

	private long refunds() {
		return count("SELECT COUNT(*) FROM pay_refund WHERE payment_id = UUID_TO_BIN(?)", this.paymentId);
	}

}
