package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.storage.api.StoredObjectInfo;
import vn.hayi.shop.storage.api.StoredObjectLinks;

/**
 * Paying a Refund back (BE #186, API 05 §3.4, Payment §9.9, Decisions BK6–BK7): {@code REFUND_PROCESS} starts,
 * completes with private evidence, or fails an approved Refund; only {@code COMPLETED} adds to the refunded amount,
 * moves the settlement and writes {@code RefundCompleted}; every step moves the Payment version.
 */
class RefundProcessingFlowTest extends CustomerOrderTestSupport {

	@Autowired
	List<StoredObjectLinks> links;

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

	// --- complete -----------------------------------------------------------------------------------------------

	@Test
	void aFullRefundPaidBackByBankTransferRefundsThePayment() throws Exception {
		String refundId = processing(100_000, "MANUAL_BANK_TRANSFER");
		UUID evidence = evidence("REFUND_EVIDENCE", "ACTIVE");

		MockHttpServletResponse completed = complete(refundId, "  FT2612210001  ", evidence, UUID.randomUUID());

		assertThat(completed.getStatus()).as(completed.getContentAsString()).isEqualTo(200);
		String body = completed.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.payment.refunds[0].status")).isEqualTo("COMPLETED");
		assertThat(JsonPath.<String>read(body, "$.payment.refunds[0].providerReference")).isEqualTo("FT2612210001");
		assertThat(JsonPath.<String>read(body, "$.payment.refunds[0].completedAt")).isNotNull();
		assertThat(JsonPath.<Integer>read(body, "$.payment.refundedAmount")).isEqualTo(100_000);
		assertThat(JsonPath.<String>read(body, "$.payment.settlementStatus")).isEqualTo("REFUNDED");
		assertThat(JsonPath.<Integer>read(body, "$.payment.refundableAmount")).isZero();
		assertThat(this.jdbc.sql("SELECT BIN_TO_UUID(evidence_object_id) FROM pay_refund WHERE id = UUID_TO_BIN(?)")
			.param(refundId)
			.query(String.class)
			.single()).isEqualTo(evidence.toString());
		assertThat(count("""
				SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?) AND action = 'REFUND_COMPLETE'
				  AND JSON_EXTRACT(old_value, '$.refundedAmount') = 0
				  AND JSON_EXTRACT(new_value, '$.refundedAmount') = 100000
				  AND JSON_UNQUOTE(JSON_EXTRACT(new_value, '$.settlementStatus')) = 'REFUNDED'
				""", this.paymentId)).isEqualTo(1);
		assertThat(refundCompleted()).isEqualTo(1);
		assertThat(count("""
				SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?) AND event_type = 'RefundCompleted'
				  AND JSON_EXTRACT(payload, '$.amount') = 100000
				  AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.refundId')) = ?
				  AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.settlementStatus')) = 'REFUNDED'
				""", this.paymentId, refundId)).isEqualTo(1);
		assertThat(changes("REFUND_COMPLETE")).isEqualTo(1);
	}

	@Test
	void partOfThePriceGivenBackInCashIsPartiallyRefunded() throws Exception {
		// 100 000 was collected for a smaller payable: give back the overpayment and 1 VND of the price.
		long amount = 100_000 - payable() + 1;
		String refundId = processing(amount, "CASH");

		MockHttpServletResponse completed = complete(refundId, null, evidence("REFUND_EVIDENCE", "ACTIVE"),
				UUID.randomUUID());

		assertThat(completed.getStatus()).as(completed.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(completed.getContentAsString(), "$.payment.settlementStatus"))
			.isEqualTo("PARTIALLY_REFUNDED");
		assertThat(JsonPath.<Integer>read(completed.getContentAsString(), "$.payment.refundedAmount"))
			.isEqualTo((int) amount);
		assertThat(JsonPath.<Integer>read(completed.getContentAsString(), "$.payment.refundableAmount"))
			.isEqualTo((int) (100_000 - amount));
	}

	@Test
	void givingBackOnlyTheOverpaymentKeepsThePaymentPaid() throws Exception {
		long overpaid = 100_000 - payable();
		assertThat(overpaid).as("the fixture order costs less than what was collected").isPositive();
		String refundId = processing(overpaid, "CASH");

		MockHttpServletResponse completed = complete(refundId, null, evidence("REFUND_EVIDENCE", "ACTIVE"),
				UUID.randomUUID());

		assertThat(completed.getStatus()).as(completed.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(completed.getContentAsString(), "$.payment.settlementStatus"))
			.as("Decision BK6").isEqualTo("PAID");
		assertThat(refunded()).isEqualTo(overpaid);
	}

	@Test
	void aRetriedCompletePaysBackOnce() throws Exception {
		String refundId = processing(30_000, "CASH");
		UUID evidence = evidence("REFUND_EVIDENCE", "ACTIVE");
		UUID key = UUID.randomUUID();

		MockHttpServletResponse first = complete(refundId, null, evidence, key);
		MockHttpServletResponse retried = complete(refundId, null, evidence, key);

		assertThat(first.getStatus()).as(first.getContentAsString()).isEqualTo(200);
		assertThat(retried.getStatus()).as(retried.getContentAsString()).isEqualTo(200);
		assertThat(retried.getContentAsString()).isEqualTo(first.getContentAsString());
		assertThat(refunded()).isEqualTo(30_000);
		assertThat(refundCompleted()).isEqualTo(1);
		// A new key is a new command: the Refund is past PROCESSING.
		assertProblem(complete(refundId, null, evidence, UUID.randomUUID()), 409, "REFUND_INVALID_TRANSITION");
		assertThat(refunded()).isEqualTo(30_000);
	}

	@Test
	void completeNeedsAnIdempotencyKey() throws Exception {
		String refundId = processing(30_000, "CASH");

		assertProblem(complete(refundId, null, evidence("REFUND_EVIDENCE", "ACTIVE"), null), 428,
				"IDEMPOTENCY_KEY_REQUIRED");
		assertThat(status(refundId)).isEqualTo("PROCESSING");
	}

	@Test
	void theEvidenceMustBeActiveRefundEvidenceOnNoOtherRefund() throws Exception {
		String refundId = processing(30_000, "CASH");
		String other = processing(20_000, "CASH");
		UUID used = evidence("REFUND_EVIDENCE", "ACTIVE");
		assertThat(complete(other, null, used, UUID.randomUUID()).getStatus()).isEqualTo(200);

		assertInvalid(complete(refundId, null, evidence("PAYMENT_EVIDENCE", "ACTIVE"), UUID.randomUUID()),
				"evidenceObjectId", "NOT_USABLE");
		assertInvalid(complete(refundId, null, evidence("REFUND_EVIDENCE", "ARCHIVED"), UUID.randomUUID()),
				"evidenceObjectId", "NOT_USABLE");
		assertInvalid(complete(refundId, null, UUID.randomUUID(), UUID.randomUUID()), "evidenceObjectId",
				"NOT_USABLE");
		assertInvalid(complete(refundId, null, used, UUID.randomUUID()), "evidenceObjectId", "NOT_USABLE");
		assertThat(status(refundId)).isEqualTo("PROCESSING");
		assertThat(refunded()).isEqualTo(20_000);
	}

	@Test
	void aBankTransferBackNeedsTheBankReference() throws Exception {
		String refundId = processing(30_000, "MANUAL_BANK_TRANSFER");
		UUID evidence = evidence("REFUND_EVIDENCE", "ACTIVE");

		assertInvalid(complete(refundId, "   ", evidence, UUID.randomUUID()), "providerReference", "REQUIRED");
		assertThat(status(refundId)).isEqualTo("PROCESSING");
		assertThat(refunded()).isZero();
	}

	@Test
	void linkedRefundEvidenceIsInUseForTheCleanup() throws Exception {
		String refundId = processing(30_000, "CASH");
		UUID linked = evidence("REFUND_EVIDENCE", "ACTIVE");
		UUID unlinked = evidence("REFUND_EVIDENCE", "ACTIVE");
		assertThat(complete(refundId, null, linked, UUID.randomUUID()).getStatus()).isEqualTo(200);

		StoredObjectLinks refundLinks = this.links.stream()
			.filter(candidate -> candidate.purpose() == StoredObjectInfo.Purpose.REFUND_EVIDENCE)
			.findFirst()
			.orElseThrow();

		assertThat(refundLinks.linked(Set.of(linked, unlinked))).containsExactly(linked);
	}

	// --- start-processing and fail ------------------------------------------------------------------------------

	@Test
	void anApprovedRefundStartsProcessingAndStaysOpen() throws Exception {
		String refundId = approved(40_000, "CASH");
		long version = version();

		MockHttpServletResponse started = perform(this.manager, post(refund(refundId) + "/start-processing"));

		assertThat(started.getStatus()).as(started.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(started.getContentAsString(), "$.payment.refunds[0].status"))
			.isEqualTo("PROCESSING");
		assertThat(JsonPath.<Integer>read(started.getContentAsString(), "$.payment.refundableAmount"))
			.isEqualTo(60_000);
		assertThat(version()).as("Decision BK7: every Refund step moves the Payment version").isGreaterThan(version);
		assertThat(changes("REFUND_START_PROCESSING")).isEqualTo(1);
	}

	@Test
	void aFailedRefundIsFinalAndItsAmountIsRefundableAgain() throws Exception {
		String refundId = processing(40_000, "CASH");

		MockHttpServletResponse failed = fail(refundId, "  Tài khoản khách bị khoá  ");

		assertThat(failed.getStatus()).as(failed.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(failed.getContentAsString(), "$.payment.refunds[0].status"))
			.isEqualTo("FAILED");
		assertThat(JsonPath.<Integer>read(failed.getContentAsString(), "$.payment.refundableAmount"))
			.isEqualTo(100_000);
		assertThat(JsonPath.<Integer>read(failed.getContentAsString(), "$.payment.refundedAmount")).isZero();
		assertThat(this.jdbc.sql("SELECT reason FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?) AND action = ?")
			.params(this.paymentId, "REFUND_FAIL")
			.query(String.class)
			.single()).isEqualTo("Tài khoản khách bị khoá");
		assertThat(refundCompleted()).isZero();
		assertProblem(fail(refundId, "Lần nữa"), 409, "REFUND_INVALID_TRANSITION");
		assertProblem(complete(refundId, null, evidence("REFUND_EVIDENCE", "ACTIVE"), UUID.randomUUID()), 409,
				"REFUND_INVALID_TRANSITION");
	}

	@Test
	void failingNeedsAReason() throws Exception {
		String refundId = processing(40_000, "CASH");

		assertInvalid(fail(refundId, "  "), "reason", "REQUIRED");
		assertThat(status(refundId)).isEqualTo("PROCESSING");
	}

	@Test
	void eachStepTakesOnlyItsOwnStatus() throws Exception {
		String requested = requested(40_000, "CASH");
		String approved = approved(20_000, "CASH");

		assertProblem(perform(this.manager, post(refund(requested) + "/start-processing")), 409,
				"REFUND_INVALID_TRANSITION");
		assertProblem(complete(approved, null, evidence("REFUND_EVIDENCE", "ACTIVE"), UUID.randomUUID()), 409,
				"REFUND_INVALID_TRANSITION");
		assertProblem(fail(approved, "Sớm quá"), 409, "REFUND_INVALID_TRANSITION");
		assertThat(status(requested)).isEqualTo("REQUESTED");
		assertThat(status(approved)).isEqualTo("APPROVED");
	}

	@Test
	void processingNeedsRefundProcess() throws Exception {
		String refundId = approved(40_000, "CASH");
		Session staff = staffAt(this.branch, "STAFF");

		assertProblem(perform(staff, post(refund(refundId) + "/start-processing")), 403, "PERMISSION_DENIED");
		assertThat(status(refundId)).isEqualTo("APPROVED");
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	private String requested(long amount, String method) throws Exception {
		MockHttpServletResponse requested = perform(this.manager, post(path() + "/refunds")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"amount\": %d, \"method\": \"%s\", \"reasonCode\": \"CUSTOMER_REQUEST\"}".formatted(amount,
					method)));
		assertThat(requested.getStatus()).as(requested.getContentAsString()).isEqualTo(201);
		return JsonPath.read(requested.getContentAsString(), "$.refundId");
	}

	private String approved(long amount, String method) throws Exception {
		String refundId = requested(amount, method);
		MockHttpServletResponse approved = perform(this.managerSteppedUp, post(refund(refundId) + "/approve"));
		assertThat(approved.getStatus()).as(approved.getContentAsString()).isEqualTo(200);
		return refundId;
	}

	private String processing(long amount, String method) throws Exception {
		String refundId = approved(amount, method);
		MockHttpServletResponse started = perform(this.manager, post(refund(refundId) + "/start-processing"));
		assertThat(started.getStatus()).as(started.getContentAsString()).isEqualTo(200);
		return refundId;
	}

	private MockHttpServletResponse complete(String refundId, String providerReference, UUID evidence, UUID key)
			throws Exception {
		var request = post(refund(refundId) + "/complete").contentType(MediaType.APPLICATION_JSON)
			.content("{\"providerReference\": %s, \"evidenceObjectId\": \"%s\"}".formatted(
					(providerReference == null) ? "null" : "\"" + providerReference + "\"", evidence));
		if (key != null) {
			request.header("Idempotency-Key", key.toString());
		}
		return perform(this.manager, request);
	}

	private MockHttpServletResponse fail(String refundId, String reason) throws Exception {
		return perform(this.manager, post(refund(refundId) + "/fail").contentType(MediaType.APPLICATION_JSON)
			.content("{\"reason\": \"%s\"}".formatted(reason)));
	}

	/** A stored object as Storage leaves it after a finalize. */
	private UUID evidence(String purpose, String status) {
		UUID id = UuidV7.generate();
		Instant now = Instant.now();
		this.jdbc.sql("""
				INSERT INTO sto_stored_object (id, provider, bucket, object_key, purpose, status, visibility,
				  created_at, updated_at, version)
				VALUES (?, 'S3', 'hayi-private-test', ?, ?, ?, 'PRIVATE', ?, ?, 0)
				""").params(UuidBinary.toBytes(id), "refund-evidence/" + id + ".pdf", purpose, status, now, now)
			.update();
		return id;
	}

	private static void assertInvalid(MockHttpServletResponse response, String field, String reason)
			throws Exception {
		assertProblem(response, 400, "VALIDATION_FAILED");
		assertThat(JsonPath.<List<String>>read(response.getContentAsString(), "$.errors[*].field")).contains(field);
		assertThat(JsonPath.<List<String>>read(response.getContentAsString(), "$.errors[*].code")).contains(reason);
	}

	private String status(String refundId) {
		return this.jdbc.sql("SELECT status FROM pay_refund WHERE id = UUID_TO_BIN(?)")
			.param(refundId)
			.query(String.class)
			.single();
	}

	private long refunded() {
		return count("SELECT refunded_amount FROM pay_payment WHERE id = UUID_TO_BIN(?)", this.paymentId);
	}

	private long payable() {
		return count("SELECT payable_amount FROM pay_payment WHERE id = UUID_TO_BIN(?)", this.paymentId);
	}

	private long version() {
		return count("SELECT version FROM pay_payment WHERE id = UUID_TO_BIN(?)", this.paymentId);
	}

	private long refundCompleted() {
		return count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'RefundCompleted'", this.paymentId);
	}

	private long changes(String change) {
		return count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'PaymentChanged' AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.change')) = ?",
				this.paymentId, change);
	}

	private String refund(String refundId) {
		return path() + "/refunds/" + refundId;
	}

	private String path() {
		return "/api/backoffice/v1/branches/" + this.branch + "/payments/" + this.paymentId;
	}

}
