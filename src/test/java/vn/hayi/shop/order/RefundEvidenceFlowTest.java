package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.TestPropertySource;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Staff open the evidence of a completed Refund (BE #203, API 05 §3.4, Decision BH8): a five-minute signed link for
 * {@code PAYMENT_VIEW}, as for transaction evidence; and a new Refund answers the Payment {@code ETag}.
 */
// Signing a link needs credentials, not a reachable store (as PaymentReviewQueueTest).
@TestPropertySource(properties = { "hayi.storage.access-key=signing-only", "hayi.storage.secret-key=signing-only" })
class RefundEvidenceFlowTest extends CustomerOrderTestSupport {

	Session manager;

	Session managerSteppedUp;

	String paymentId;

	@BeforeEach
	void setUpPaidPayment() throws Exception {
		UUID managerId = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(managerId, this.branch, "MANAGER");
		this.manager = this.fixtures.openSession(managerId);
		this.managerSteppedUp = this.fixtures.openSteppedUpSession(managerId);
		this.paymentId = paidPayment(this.branch);
	}

	@Test
	void theEvidenceOfACompletedRefundIsAFiveMinuteSignedLink() throws Exception {
		UUID evidence = evidence();
		String refundId = completed(evidence);
		Instant before = Instant.now();

		MockHttpServletResponse link = perform(this.manager, get(refund(this.paymentId, refundId) + "/evidence"));

		assertThat(link.getStatus()).as(link.getContentAsString()).isEqualTo(200);
		assertThat(link.getHeader("Cache-Control")).isEqualTo("no-store");
		String body = link.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.url")).contains("hayi-private-test/refund-evidence/" + evidence)
			.contains("X-Amz-Expires=300")
			.contains("X-Amz-Signature");
		assertThat(Instant.parse(JsonPath.read(body, "$.expiresAt")))
			.isBetween(before.plus(Duration.ofMinutes(5)).minusSeconds(1), Instant.now().plus(Duration.ofMinutes(5)));
	}

	@Test
	void aRefundWithoutUsableEvidenceHasNone() throws Exception {
		String requested = requested(10_000);
		UUID archived = evidence();
		String completed = completed(archived);
		// Storage archived it after the link (e.g. a later cleanup): no longer usable (BH8).
		this.jdbc.sql("UPDATE sto_stored_object SET status = 'ARCHIVED' WHERE id = ?")
			.param(UuidBinary.toBytes(archived))
			.update();

		assertProblem(perform(this.manager, get(refund(this.paymentId, requested) + "/evidence")), 404,
				"PAYMENT_EVIDENCE_NOT_FOUND");
		assertProblem(perform(this.manager, get(refund(this.paymentId, completed) + "/evidence")), 404,
				"PAYMENT_EVIDENCE_NOT_FOUND");
	}

	@Test
	void aRefundElsewhereIsUnknown() throws Exception {
		String refundId = completed(evidence());
		String otherPayment = paidPayment(this.branch);
		String foreignPayment = paidPayment(branchWithPickup(null));

		assertProblem(perform(this.manager, get(refund(this.paymentId, UUID.randomUUID().toString()) + "/evidence")),
				404, "REFUND_NOT_FOUND");
		assertProblem(perform(this.manager, get(refund(otherPayment, refundId) + "/evidence")), 404,
				"REFUND_NOT_FOUND");
		// A Payment of another Branch is unknown here, whatever the Refund.
		assertProblem(perform(this.manager, get(refund(foreignPayment, refundId) + "/evidence")), 404,
				"PAYMENT_NOT_FOUND");
	}

	@Test
	void openingTheEvidenceNeedsPaymentView() throws Exception {
		String refundId = completed(evidence());

		assertProblem(perform(staffAt(this.branch, "BARISTA"), get(refund(this.paymentId, refundId) + "/evidence")),
				403, "PERMISSION_DENIED");
	}

	@Test
	void aReloadedPaymentKeepsEvidenceProcessingStartAndFailReason() throws Exception {
		String completed = completed(evidence());
		String failed = requested(10_000);
		assertThat(perform(this.managerSteppedUp, post(refund(this.paymentId, failed) + "/approve")).getStatus())
			.isEqualTo(200);
		assertThat(perform(this.manager, post(refund(this.paymentId, failed) + "/start-processing")).getStatus())
			.isEqualTo(200);
		MockHttpServletResponse failing = perform(this.manager, post(refund(this.paymentId, failed) + "/fail")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"reason\": \"  Sai số tài khoản  \"}"));
		assertThat(failing.getStatus()).as(failing.getContentAsString()).isEqualTo(200);
		String waiting = requested(5_000);

		// A fresh read, as the screen after a reload (FE #146).
		MockHttpServletResponse reloaded = perform(this.manager, get(path(this.paymentId)));

		assertThat(reloaded.getStatus()).as(reloaded.getContentAsString()).isEqualTo(200);
		String body = reloaded.getContentAsString();
		String done = "$.refunds[?(@.refundId == '" + completed + "')]";
		String bad = "$.refunds[?(@.refundId == '" + failed + "')]";
		String open = "$.refunds[?(@.refundId == '" + waiting + "')]";
		assertThat(JsonPath.<java.util.List<Boolean>>read(body, done + ".hasEvidence")).containsExactly(true);
		assertThat(JsonPath.<java.util.List<String>>read(body, done + ".processingStartedAt")).doesNotContainNull();
		assertThat(JsonPath.<java.util.List<String>>read(body, done + ".failReason")).containsExactly((String) null);
		assertThat(JsonPath.<java.util.List<String>>read(body, bad + ".failReason")).containsExactly("Sai số tài khoản");
		assertThat(JsonPath.<java.util.List<Boolean>>read(body, bad + ".hasEvidence")).containsExactly(false);
		assertThat(JsonPath.<java.util.List<String>>read(body, bad + ".processingStartedAt")).doesNotContainNull();
		assertThat(JsonPath.<java.util.List<String>>read(body, open + ".processingStartedAt"))
			.containsExactly((String) null);
		assertThat(JsonPath.<java.util.List<Boolean>>read(body, open + ".hasEvidence")).containsExactly(false);
	}

	@Test
	void aNewRefundAnswersThePaymentVersionAsETag() throws Exception {
		MockHttpServletResponse requested = request(10_000);

		assertThat(requested.getStatus()).as(requested.getContentAsString()).isEqualTo(201);
		long version = count("SELECT version FROM pay_payment WHERE id = UUID_TO_BIN(?)", this.paymentId);
		assertThat(requested.getHeader("ETag")).isEqualTo("\"v" + version + "\"");
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	private String paidPayment(UUID branchId) throws Exception {
		String orderId = placeOrder(this.customer, branchId, 1);
		String payment = this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM pay_payment WHERE order_id = UUID_TO_BIN(?)")
			.param(orderId)
			.query(String.class)
			.single();
		if (branchId.equals(this.branch)) {
			MockHttpServletResponse collected = perform(this.manager, post(path(payment) + "/collect")
				.header("Idempotency-Key", UUID.randomUUID().toString())
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"method\": \"PAY_AT_STORE\", \"amount\": 100000}"));
			assertThat(collected.getStatus()).as(collected.getContentAsString()).isEqualTo(200);
		}
		return payment;
	}

	private MockHttpServletResponse request(long amount) throws Exception {
		return perform(this.manager, post(path(this.paymentId) + "/refunds")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"amount\": %d, \"method\": \"CASH\", \"reasonCode\": \"CUSTOMER_REQUEST\"}".formatted(amount)));
	}

	private String requested(long amount) throws Exception {
		MockHttpServletResponse requested = request(amount);
		assertThat(requested.getStatus()).as(requested.getContentAsString()).isEqualTo(201);
		return JsonPath.read(requested.getContentAsString(), "$.refundId");
	}

	/** A Refund taken through approve, start-processing and complete with this evidence (BK7). */
	private String completed(UUID evidence) throws Exception {
		String refundId = requested(20_000);
		String refund = refund(this.paymentId, refundId);
		assertThat(perform(this.managerSteppedUp, post(refund + "/approve")).getStatus()).isEqualTo(200);
		assertThat(perform(this.manager, post(refund + "/start-processing")).getStatus()).isEqualTo(200);
		MockHttpServletResponse completed = perform(this.manager, post(refund + "/complete")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"providerReference\": null, \"evidenceObjectId\": \"%s\"}".formatted(evidence)));
		assertThat(completed.getStatus()).as(completed.getContentAsString()).isEqualTo(200);
		return refundId;
	}

	/** A finalized private refund evidence upload, as Storage leaves it. */
	private UUID evidence() {
		UUID id = UuidV7.generate();
		Instant now = Instant.now();
		this.jdbc.sql("""
				INSERT INTO sto_stored_object (id, provider, bucket, object_key, purpose, status, visibility,
				  created_at, updated_at, version)
				VALUES (?, 'S3', 'hayi-private-test', ?, 'REFUND_EVIDENCE', 'ACTIVE', 'PRIVATE', ?, ?, 0)
				""").params(UuidBinary.toBytes(id), "refund-evidence/" + id + ".pdf", now, now).update();
		return id;
	}

	private String refund(String paymentId, String refundId) {
		return path(paymentId) + "/refunds/" + refundId;
	}

	private String path(String paymentId) {
		return "/api/backoffice/v1/branches/" + this.branch + "/payments/" + paymentId;
	}

}
