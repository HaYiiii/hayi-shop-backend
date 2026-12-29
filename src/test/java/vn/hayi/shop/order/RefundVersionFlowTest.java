package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Refund commands on the Payment version (BE #205, API README §8, Decision O5): {@code If-Match} is optional, a stale
 * one answers {@code 412} before anything changes, and every answer carries the Payment {@code ETag} — so an approver
 * never approves an amount adjusted after they last looked.
 */
class RefundVersionFlowTest extends CustomerOrderTestSupport {

	Session manager;

	Session managerSteppedUp;

	String paymentId;

	@BeforeEach
	void setUpPaidPayment() throws Exception {
		UUID managerId = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(managerId, this.branch, "MANAGER");
		this.manager = this.fixtures.openSession(managerId);
		this.managerSteppedUp = this.fixtures.openSteppedUpSession(managerId);
		String orderId = placeOrder(this.customer, this.branch, 1);
		this.paymentId = this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM pay_payment WHERE order_id = UUID_TO_BIN(?)")
			.param(orderId)
			.query(String.class)
			.single();
		MockHttpServletResponse collected = perform(this.manager, post(path() + "/collect")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"method\": \"PAY_AT_STORE\", \"amount\": 100000}"));
		assertThat(collected.getStatus()).as(collected.getContentAsString()).isEqualTo(200);
	}

	@Test
	void approvingWithTheVersionSeenBeforeAnAdjustIsRefused() throws Exception {
		String refundId = requested(100_000);
		String seen = tag(version());
		// Another manager lowers the amount meanwhile.
		MockHttpServletResponse adjusted = perform(this.managerSteppedUp, adjust(refundId, 60_000).header("If-Match", seen));
		assertThat(adjusted.getStatus()).as(adjusted.getContentAsString()).isEqualTo(200);

		MockHttpServletResponse approved = perform(this.managerSteppedUp,
				post(refund(refundId) + "/approve").header("If-Match", seen));

		assertProblem(approved, 412, "VERSION_CONFLICT");
		assertThat(status(refundId)).isEqualTo("REQUESTED");
		assertThat(amount(refundId)).isEqualTo(60_000);
		assertThat(audits("REFUND_APPROVE")).isZero();
		// Reloaded, the approver sees 60 000 and approves that.
		MockHttpServletResponse fresh = perform(this.managerSteppedUp,
				post(refund(refundId) + "/approve").header("If-Match", adjusted.getHeader("ETag")));
		assertThat(fresh.getStatus()).as(fresh.getContentAsString()).isEqualTo(200);
		assertThat(status(refundId)).isEqualTo("APPROVED");
	}

	@Test
	void everyRefundCommandAnswersThePaymentVersionAsETag() throws Exception {
		String paid = requested(40_000);
		assertCurrentTag(perform(this.managerSteppedUp, adjust(paid, 30_000).header("If-Match", tag(version()))));
		assertCurrentTag(perform(this.managerSteppedUp, post(refund(paid) + "/approve")));
		assertCurrentTag(perform(this.manager, post(refund(paid) + "/start-processing")));
		assertCurrentTag(perform(this.manager, complete(paid).header("If-Match", tag(version()))));

		String rejected = requested(10_000);
		assertCurrentTag(perform(this.managerSteppedUp, reject(rejected)));

		String failed = requested(10_000);
		perform(this.managerSteppedUp, post(refund(failed) + "/approve"));
		perform(this.manager, post(refund(failed) + "/start-processing"));
		assertCurrentTag(perform(this.manager, fail(failed).header("If-Match", tag(version()))));
	}

	@Test
	void aStaleVersionStopsEveryRefundCommandBeforeItChanges() throws Exception {
		String stale = tag(version());
		String rejectable = requested(10_000);
		String startable = requested(10_000);
		assertThat(perform(this.managerSteppedUp, post(refund(startable) + "/approve")).getStatus()).isEqualTo(200);
		String processing = requested(10_000);
		perform(this.managerSteppedUp, post(refund(processing) + "/approve"));
		perform(this.manager, post(refund(processing) + "/start-processing"));
		long before = version();

		assertProblem(perform(this.managerSteppedUp, adjust(rejectable, 5_000).header("If-Match", stale)), 412,
				"VERSION_CONFLICT");
		assertProblem(perform(this.managerSteppedUp, reject(rejectable).header("If-Match", stale)), 412,
				"VERSION_CONFLICT");
		assertProblem(perform(this.manager, post(refund(startable) + "/start-processing").header("If-Match", stale)),
				412, "VERSION_CONFLICT");
		assertProblem(perform(this.manager, complete(processing).header("If-Match", stale)), 412, "VERSION_CONFLICT");
		assertProblem(perform(this.manager, fail(processing).header("If-Match", stale)), 412, "VERSION_CONFLICT");

		assertThat(version()).isEqualTo(before);
		assertThat(status(rejectable)).isEqualTo("REQUESTED");
		assertThat(amount(rejectable)).isEqualTo(10_000);
		assertThat(status(startable)).isEqualTo("APPROVED");
		assertThat(status(processing)).isEqualTo("PROCESSING");
		assertThat(count("SELECT refunded_amount FROM pay_payment WHERE id = UUID_TO_BIN(?)", this.paymentId)).isZero();
	}

	@Test
	void anIfMatchThatIsNoVersionTagCannotMatch() throws Exception {
		String refundId = requested(10_000);

		assertProblem(perform(this.managerSteppedUp,
				post(refund(refundId) + "/approve").header("If-Match", "W/" + tag(version()))), 412, "VERSION_CONFLICT");
		assertProblem(perform(this.managerSteppedUp, post(refund(refundId) + "/approve").header("If-Match", "*")), 412,
				"VERSION_CONFLICT");
		assertThat(status(refundId)).isEqualTo("REQUESTED");
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	private void assertCurrentTag(MockHttpServletResponse response) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
		assertThat(response.getHeader("ETag")).isEqualTo(tag(version()));
	}

	private String requested(long amount) throws Exception {
		MockHttpServletResponse requested = perform(this.manager, post(path() + "/refunds")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"amount\": %d, \"method\": \"CASH\", \"reasonCode\": \"CUSTOMER_REQUEST\"}".formatted(amount)));
		assertThat(requested.getStatus()).as(requested.getContentAsString()).isEqualTo(201);
		return JsonPath.read(requested.getContentAsString(), "$.refundId");
	}

	private MockHttpServletRequestBuilder adjust(String refundId, long amount) {
		return patch(refund(refundId)).contentType(MediaType.APPLICATION_JSON)
			.content("{\"amount\": %d, \"adjustReason\": \"Giữ phí\"}".formatted(amount));
	}

	private MockHttpServletRequestBuilder reject(String refundId) {
		return post(refund(refundId) + "/reject").contentType(MediaType.APPLICATION_JSON)
			.content("{\"reason\": \"Không hoàn\"}");
	}

	private MockHttpServletRequestBuilder complete(String refundId) {
		return post(refund(refundId) + "/complete").header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"providerReference\": null, \"evidenceObjectId\": \"%s\"}".formatted(evidence()));
	}

	private MockHttpServletRequestBuilder fail(String refundId) {
		return post(refund(refundId) + "/fail").contentType(MediaType.APPLICATION_JSON)
			.content("{\"reason\": \"Khách không nhận\"}");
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

	private long version() {
		return count("SELECT version FROM pay_payment WHERE id = UUID_TO_BIN(?)", this.paymentId);
	}

	private static String tag(long version) {
		return "\"v" + version + "\"";
	}

	private String status(String refundId) {
		return this.jdbc.sql("SELECT status FROM pay_refund WHERE id = UUID_TO_BIN(?)")
			.param(refundId)
			.query(String.class)
			.single();
	}

	private long amount(String refundId) {
		return count("SELECT amount FROM pay_refund WHERE id = UUID_TO_BIN(?)", refundId);
	}

	private long audits(String action) {
		return count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?) AND action = ?",
				this.paymentId, action);
	}

	private String refund(String refundId) {
		return path() + "/refunds/" + refundId;
	}

	private String path() {
		return "/api/backoffice/v1/branches/" + this.branch + "/payments/" + this.paymentId;
	}

}
