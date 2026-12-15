package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.payment.PaymentConfigFixtures;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * "Đã chuyển" (BE #160, API 05 §2, Payment §9.7): the Customer reports a QR transfer, optionally with their own
 * private evidence; the Payment waits for Staff and nothing is paid.
 */
class CustomerReportTransferredTest extends CustomerOrderTestSupport {

	@Test
	void reportingMakesThePaymentWaitForStaffWithoutPayingIt() throws Exception {
		Qr qr = openQr();
		UUID evidence = evidence(userOf(this.customer), "PAYMENT_EVIDENCE", "ACTIVE");

		MockHttpServletResponse reported = report(this.customer, qr, "{\"evidenceObjectId\": \"" + evidence + "\"}",
				null);

		assertThat(reported.getStatus()).as(reported.getContentAsString()).isEqualTo(200);
		String body = reported.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.workflowState")).isEqualTo("PENDING_VERIFICATION");
		assertThat(JsonPath.<String>read(body, "$.settlementStatus")).isEqualTo("UNPAID");
		assertThat(JsonPath.<Integer>read(body, "$.paidAmount")).isZero();
		assertThat(JsonPath.<String>read(body, "$.transactions[0].status")).isEqualTo("CUSTOMER_REPORTED");
		assertThat(JsonPath.<String>read(body, "$.transactions[0].customerReportedAt")).isNotNull();
		assertThat(row("SELECT status, BIN_TO_UUID(evidence_object_id) AS evidence FROM pay_payment_transaction"
				+ " WHERE id = UUID_TO_BIN(?)", qr.transactionId()))
			.containsEntry("status", "CUSTOMER_REPORTED").containsEntry("evidence", evidence.toString());
	}

	@Test
	void evidenceIsOptional() throws Exception {
		Qr qr = openQr();

		MockHttpServletResponse reported = report(this.customer, qr, null, null);

		assertThat(reported.getStatus()).as(reported.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(reported.getContentAsString(), "$.workflowState"))
			.isEqualTo("PENDING_VERIFICATION");
	}

	@Test
	void reportingAgainChangesNothingButEvidenceSentLater() throws Exception {
		Qr qr = openQr();
		report(this.customer, qr, null, null);
		String reportedAt = reportedAt(qr);
		UUID evidence = evidence(userOf(this.customer), "PAYMENT_EVIDENCE", "ACTIVE");

		MockHttpServletResponse again = report(this.customer, qr, "{\"evidenceObjectId\": \"" + evidence + "\"}",
				null);

		assertThat(again.getStatus()).as(again.getContentAsString()).isEqualTo(200);
		assertThat(reportedAt(qr)).isEqualTo(reportedAt);
		assertThat(row("SELECT BIN_TO_UUID(evidence_object_id) AS evidence FROM pay_payment_transaction"
				+ " WHERE id = UUID_TO_BIN(?)", qr.transactionId())).containsEntry("evidence", evidence.toString());
		assertThat(report(this.customer, qr, null, null).getStatus()).isEqualTo(200);
	}

	@Test
	void evidenceMustBeTheCallersOwnActivePaymentEvidence() throws Exception {
		Qr qr = openQr();
		UUID me = userOf(this.customer);
		UUID someoneElse = userOf(signIn("Người khác"));

		for (UUID unusable : List.of(UUID.randomUUID(), evidence(someoneElse, "PAYMENT_EVIDENCE", "ACTIVE"),
				evidence(me, "PRODUCT_IMAGE", "ACTIVE"), evidence(me, "PAYMENT_EVIDENCE", "PENDING_UPLOAD"),
				evidence(me, "PAYMENT_EVIDENCE", "QUARANTINED"))) {
			MockHttpServletResponse refused = report(this.customer, qr,
					"{\"evidenceObjectId\": \"" + unusable + "\"}", null);
			assertProblem(refused, 400, "VALIDATION_FAILED");
			assertThat(JsonPath.<List<String>>read(refused.getContentAsString(), "$.errors[*].field"))
				.containsExactly("evidenceObjectId");
		}
		assertThat(row("SELECT status FROM pay_payment_transaction WHERE id = UUID_TO_BIN(?)", qr.transactionId()))
			.containsEntry("status", "CREATED");
	}

	@Test
	void aPaymentInReviewStaysInReviewWhenReported() throws Exception {
		Qr qr = openQr();
		this.jdbc.sql("UPDATE pay_payment SET workflow_state = 'REVIEW_REQUIRED' WHERE order_id = UUID_TO_BIN(?)")
			.param(qr.orderId())
			.update();

		MockHttpServletResponse reported = report(this.customer, qr, null, null);

		assertThat(reported.getStatus()).as(reported.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(reported.getContentAsString(), "$.workflowState")).isEqualTo("REVIEW_REQUIRED");
		assertThat(row("SELECT status FROM pay_payment_transaction WHERE id = UUID_TO_BIN(?)", qr.transactionId()))
			.containsEntry("status", "CUSTOMER_REPORTED");
	}

	@Test
	void anExpiredQrCannotBeReported() throws Exception {
		Qr qr = openQr();
		this.jdbc.sql("UPDATE pay_payment_transaction SET expires_at = ? WHERE id = UUID_TO_BIN(?)")
			.params(Instant.now().minusSeconds(60), qr.transactionId())
			.update();

		assertProblem(report(this.customer, qr, null, null), 409, "PAYMENT_TRANSACTION_INVALID_STATE");
		assertThat(row("SELECT workflow_state FROM pay_payment WHERE order_id = UUID_TO_BIN(?)", qr.orderId()))
			.containsEntry("workflow_state", "NONE");
	}

	@Test
	void aReportedTransferBlocksANewQrUntilStaffVerify() throws Exception {
		Qr qr = openQr();
		report(this.customer, qr, null, null);

		assertProblem(requestQr(qr.orderId()), 409, "PAYMENT_TRANSACTION_INVALID_STATE");
	}

	@Test
	void onlyTheOrdersCustomerReportsItsOwnTransactions() throws Exception {
		Qr qr = openQr();
		Customer other = signIn("Người khác");

		assertProblem(report(other, qr, null, null), 404, "ORDER_NOT_FOUND");
		assertProblem(report(this.customer, new Qr(qr.orderId(), UUID.randomUUID().toString()), null, null), 404,
				"PAYMENT_TRANSACTION_NOT_FOUND");
	}

	@Test
	void theSameKeyReplaysTheFirstAnswer() throws Exception {
		Qr qr = openQr();
		UUID key = UUID.randomUUID();
		MockHttpServletResponse first = report(this.customer, qr, null, key);

		MockHttpServletResponse replay = report(this.customer, qr, null, key);

		assertThat(replay.getStatus()).isEqualTo(200);
		assertThat(replay.getHeader("Idempotent-Replayed")).isEqualTo("true");
		assertThat(replay.getContentAsString()).isEqualTo(first.getContentAsString());
	}

	@Test
	void concurrentReportsReportOnce() throws Exception {
		Qr qr = openQr();
		ExecutorService pool = Executors.newFixedThreadPool(4);
		try {
			List<Callable<MockHttpServletResponse>> calls = List.of(() -> report(this.customer, qr, null, null),
					() -> report(this.customer, qr, null, null), () -> report(this.customer, qr, null, null),
					() -> report(this.customer, qr, null, null));
			for (Future<MockHttpServletResponse> done : pool.invokeAll(calls)) {
				assertThat(done.get().getStatus()).as(done.get().getContentAsString()).isEqualTo(200);
			}
		}
		finally {
			pool.shutdown();
		}
		assertThat(row("SELECT settlement_status, workflow_state FROM pay_payment WHERE order_id = UUID_TO_BIN(?)",
				qr.orderId()))
			.containsEntry("settlement_status", "UNPAID").containsEntry("workflow_state", "PENDING_VERIFICATION");
		assertThat(row("SELECT status FROM pay_payment_transaction WHERE id = UUID_TO_BIN(?)", qr.transactionId()))
			.containsEntry("status", "CUSTOMER_REPORTED");
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	record Qr(String orderId, String transactionId) {
	}

	/** Two lattes paid by QR, full prepayment, with an open QR transaction. */
	private Qr openQr() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "FULL_PREPAYMENT_REQUIRED", null, null);
		add(this.customer, this.branch, 2);
		String preview = preview(this.customer, this.branch);
		MockHttpServletResponse created = create(this.customer,
				order(this.branch, preview, null).replace("}}", "}, \"paymentMethod\": \"MANUAL_QR_TRANSFER\"}"),
				UUID.randomUUID());
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		String orderId = JsonPath.read(created.getContentAsString(), "$.orderId");
		convertCart(orderId);
		MockHttpServletResponse qr = requestQr(orderId);
		assertThat(qr.getStatus()).as(qr.getContentAsString()).isEqualTo(201);
		return new Qr(orderId, JsonPath.read(qr.getContentAsString(), "$.transactionId"));
	}

	private MockHttpServletResponse requestQr(String orderId) throws Exception {
		return perform(this.customer, post(payment(orderId) + "/qr-transactions")
			.header("Idempotency-Key", UUID.randomUUID().toString()));
	}

	private MockHttpServletResponse report(Customer customer, Qr qr, String json, UUID key) throws Exception {
		MockHttpServletRequestBuilder request = post(
				payment(qr.orderId()) + "/qr-transactions/" + qr.transactionId() + "/report-transferred");
		if (json != null) {
			request = request.contentType(MediaType.APPLICATION_JSON).content(json);
		}
		if (key != null) {
			request = request.header("Idempotency-Key", key.toString());
		}
		return perform(customer, request);
	}

	private String reportedAt(Qr qr) {
		return String.valueOf(row("SELECT customer_reported_at FROM pay_payment_transaction WHERE id = UUID_TO_BIN(?)",
				qr.transactionId()).get("customer_reported_at"));
	}

	private UUID userOf(Customer customer) {
		return UuidBinary.fromBytes(this.jdbc.sql("SELECT user_id FROM cus_customer_profile WHERE id = ?")
			.param(UuidBinary.toBytes(customer.customerId()))
			.query(byte[].class)
			.single());
	}

	/** A stored object row as Storage would leave it: no bytes needed, Payment only reads the metadata. */
	private UUID evidence(UUID userId, String purpose, String status) {
		UUID id = UuidV7.generate();
		Instant now = Instant.now();
		this.jdbc.sql("""
				INSERT INTO sto_stored_object (id, provider, bucket, object_key, purpose, status, visibility,
				  uploaded_by_user_id, created_at, updated_at, version)
				VALUES (?, 'S3', 'hayi-private-test', ?, ?, ?, 'PRIVATE', ?, ?, ?, 0)
				""").params(UuidBinary.toBytes(id), "payment-evidence/" + id + ".png", purpose, status,
				UuidBinary.toBytes(userId), now, now).update();
		return id;
	}

	private static String payment(String orderId) {
		return "/api/customer/v1/orders/" + orderId + "/payment";
	}

}
