package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;

/**
 * The approval step of a Refund (BE #185, API 05 §3.4, Decision G7): approve needs {@code REFUND_APPROVE} and a fresh
 * step-up, the requester included, and a self-approval is audited as such; adjust and reject need a reason; only a
 * {@code REQUESTED} Refund takes these commands.
 */
class RefundApprovalFlowTest extends CustomerOrderTestSupport {

	UUID managerId;

	/** The manager's session without step-up. */
	Session manager;

	/** The same manager, step-up just verified. */
	Session managerSteppedUp;

	String orderId;

	String paymentId;

	@BeforeEach
	void setUpPaidPayment() throws Exception {
		this.managerId = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(this.managerId, this.branch, "MANAGER");
		this.manager = this.fixtures.openSession(this.managerId);
		this.managerSteppedUp = this.fixtures.openSteppedUpSession(this.managerId);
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

	// --- approve ------------------------------------------------------------------------------------------------

	@Test
	void approvingWithoutAFreshStepUpIsRefused() throws Exception {
		String refundId = requestBy(this.manager, 40_000);

		assertProblem(approve(this.manager, refundId), 403, "STEP_UP_REQUIRED");

		assertThat(status(refundId)).isEqualTo("REQUESTED");
	}

	@Test
	void theRequesterMayApproveTheirOwnRefundWithStepUpAndItIsMarked() throws Exception {
		String refundId = requestBy(this.manager, 40_000);

		MockHttpServletResponse approved = approve(this.managerSteppedUp, refundId);

		assertThat(approved.getStatus()).as(approved.getContentAsString()).isEqualTo(200);
		String body = approved.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.refundId")).isEqualTo(refundId);
		assertThat(JsonPath.<String>read(body, "$.payment.refunds[0].status")).isEqualTo("APPROVED");
		assertThat(JsonPath.<String>read(body, "$.payment.refunds[0].approvedByUserId"))
			.isEqualTo(this.managerId.toString());
		assertThat(JsonPath.<String>read(body, "$.payment.refunds[0].approvedAt")).isNotNull();
		assertThat(JsonPath.<Integer>read(body, "$.payment.refundedAmount")).as("nothing paid back yet").isZero();
		assertThat(selfApproved()).isEqualTo("true");
		assertThat(changes("REFUND_APPROVE")).isEqualTo(1);
	}

	@Test
	void anotherManagerApprovingIsNotASelfApproval() throws Exception {
		String refundId = requestBy(staffAt(this.branch, "STAFF"), 40_000);

		assertThat(approve(this.managerSteppedUp, refundId).getStatus()).isEqualTo(200);

		assertThat(selfApproved()).isEqualTo("false");
	}

	@Test
	void approvingNeedsRefundApprove() throws Exception {
		String refundId = requestBy(this.manager, 40_000);
		UUID staffId = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(staffId, this.branch, "STAFF");

		Session staff = this.fixtures.openSteppedUpSession(staffId);

		assertProblem(approve(staff, refundId), 403, "PERMISSION_DENIED");
		assertProblem(perform(staff, rejectRequest(refundId, "Không hợp lệ")), 403, "PERMISSION_DENIED");
		assertThat(status(refundId)).isEqualTo("REQUESTED");
	}

	@Test
	void adjustingAndRejectingAlsoNeedAFreshStepUp() throws Exception {
		// API 01-security §7.3: REFUND_APPROVE is S, whatever the command.
		String refundId = requestBy(this.manager, 40_000);

		assertProblem(perform(this.manager, patch(path() + "/refunds/" + refundId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"amount\": 30000, \"adjustReason\": \"Bớt\"}")), 403, "STEP_UP_REQUIRED");
		assertProblem(perform(this.manager, rejectRequest(refundId, "Sai")), 403, "STEP_UP_REQUIRED");
		assertThat(status(refundId)).isEqualTo("REQUESTED");
		assertThat(amount(refundId)).isEqualTo(40_000);
	}

	// --- adjust -------------------------------------------------------------------------------------------------

	@Test
	void anAdjustedAmountIsAuditedWithItsReason() throws Exception {
		String refundId = requestBy(this.manager, 100_000);

		MockHttpServletResponse adjusted = adjust(refundId, 80_000, "  Giữ phí đã pha chế  ");

		assertThat(adjusted.getStatus()).as(adjusted.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<Integer>read(adjusted.getContentAsString(), "$.payment.refunds[0].amount"))
			.isEqualTo(80_000);
		assertThat(JsonPath.<String>read(adjusted.getContentAsString(), "$.payment.refunds[0].status"))
			.isEqualTo("REQUESTED");
		assertThat(this.jdbc.sql("SELECT reason FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?) AND action = ?")
			.params(this.paymentId, "REFUND_ADJUST")
			.query(String.class)
			.single()).isEqualTo("Giữ phí đã pha chế");
		assertThat(count("""
				SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?) AND action = 'REFUND_ADJUST'
				  AND JSON_EXTRACT(old_value, '$.amount') = 100000 AND JSON_EXTRACT(new_value, '$.amount') = 80000
				""", this.paymentId)).isEqualTo(1);
		assertThat(changes("REFUND_ADJUST")).isEqualTo(1);
	}

	@Test
	void anAdjustedAmountMayTakeItsOwnShareButNotTheOthers() throws Exception {
		String refundId = requestBy(this.manager, 40_000);
		requestBy(this.manager, 50_000);

		MockHttpServletResponse exceeded = adjust(refundId, 50_001, "Thêm");
		assertProblem(exceeded, 422, "REFUND_AMOUNT_EXCEEDS_REFUNDABLE");
		// BE #200: the limit counts the Refund's own share, not the other open one.
		assertThat(JsonPath.<Integer>read(exceeded.getContentAsString(), "$.refundableAmount")).isEqualTo(50_000);
		assertThat(JsonPath.<Integer>read(exceeded.getContentAsString(), "$.requestedAmount")).isEqualTo(50_001);
		assertThat(adjust(refundId, 50_000, "Thêm").getStatus()).isEqualTo(200);
		assertThat(amount(refundId)).isEqualTo(50_000);
	}

	@Test
	void adjustingAndRejectingNeedAReason() throws Exception {
		String refundId = requestBy(this.manager, 40_000);

		assertProblem(adjust(refundId, 30_000, "   "), 400, "VALIDATION_FAILED");
		assertProblem(perform(this.managerSteppedUp, patch(path() + "/refunds/" + refundId)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"amount\": 30000}")), 400, "VALIDATION_FAILED");
		assertProblem(perform(this.managerSteppedUp, rejectRequest(refundId, "  ")), 400, "VALIDATION_FAILED");
		assertThat(amount(refundId)).isEqualTo(40_000);
		assertThat(status(refundId)).isEqualTo("REQUESTED");
	}

	// --- reject -------------------------------------------------------------------------------------------------

	@Test
	void aRejectedRefundIsCancelledAndItsAmountIsRefundableAgain() throws Exception {
		String refundId = requestBy(this.manager, 100_000);

		MockHttpServletResponse rejected = perform(this.managerSteppedUp, rejectRequest(refundId, "Khách nhận hàng rồi"));

		assertThat(rejected.getStatus()).as(rejected.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(rejected.getContentAsString(), "$.payment.refunds[0].status"))
			.isEqualTo("CANCELLED");
		assertThat(this.jdbc.sql("SELECT reason FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?) AND action = ?")
			.params(this.paymentId, "REFUND_REJECT")
			.query(String.class)
			.single()).isEqualTo("Khách nhận hàng rồi");
		assertThat(changes("REFUND_REJECT")).isEqualTo(1);
		requestBy(this.manager, 100_000);
	}

	// --- refundable amount (BE #200) ----------------------------------------------------------------------------

	@Test
	void theRefundableAmountDropsWhileARefundIsOpenAndComesBackWhenItCloses() throws Exception {
		assertThat(refundable()).isEqualTo(100_000);

		String rejected = requestBy(this.manager, 40_000);
		String failed = requestBy(this.manager, 25_000);
		assertThat(refundable()).isEqualTo(35_000);

		String afterReject = perform(this.managerSteppedUp, rejectRequest(rejected, "Không hoàn")).getContentAsString();
		assertThat(JsonPath.<Integer>read(afterReject, "$.payment.refundableAmount")).isEqualTo(75_000);

		assertThat(approve(this.managerSteppedUp, failed).getStatus()).isEqualTo(200);
		assertThat(refundable()).as("an approved refund is still open").isEqualTo(75_000);
		// FAILED is reached by BE #186; set the row as that step would leave it.
		this.jdbc.sql("UPDATE pay_refund SET status = 'FAILED' WHERE id = UUID_TO_BIN(?)").param(failed).update();
		assertThat(refundable()).isEqualTo(100_000);
	}

	// --- transitions --------------------------------------------------------------------------------------------

	@Test
	void anApprovedRefundTakesNoApprovalCommandAgain() throws Exception {
		String refundId = requestBy(this.manager, 40_000);
		assertThat(approve(this.managerSteppedUp, refundId).getStatus()).isEqualTo(200);

		assertProblem(approve(this.managerSteppedUp, refundId), 409, "REFUND_INVALID_TRANSITION");
		assertProblem(adjust(refundId, 30_000, "Bớt"), 409, "REFUND_INVALID_TRANSITION");
		assertProblem(perform(this.managerSteppedUp, rejectRequest(refundId, "Thôi")), 409, "REFUND_INVALID_TRANSITION");
		assertThat(status(refundId)).isEqualTo("APPROVED");
		assertThat(amount(refundId)).isEqualTo(40_000);
	}

	@Test
	void aCancelledRefundTakesNoApprovalCommand() throws Exception {
		String refundId = requestBy(this.manager, 40_000);
		assertThat(perform(this.managerSteppedUp, rejectRequest(refundId, "Sai")).getStatus()).isEqualTo(200);

		assertProblem(approve(this.managerSteppedUp, refundId), 409, "REFUND_INVALID_TRANSITION");
		assertProblem(adjust(refundId, 30_000, "Bớt"), 409, "REFUND_INVALID_TRANSITION");
		assertProblem(perform(this.managerSteppedUp, rejectRequest(refundId, "Lần nữa")), 409, "REFUND_INVALID_TRANSITION");
		assertThat(status(refundId)).isEqualTo("CANCELLED");
	}

	@Test
	void processingCompletedAndFailedRefundsTakeNoApprovalCommand() throws Exception {
		for (String state : new String[] { "PROCESSING", "COMPLETED", "FAILED" }) {
			String refundId = requestBy(this.manager, 10_000);
			// Reached by BE #186; set the row as that step would leave it.
			this.jdbc.sql("UPDATE pay_refund SET status = ? WHERE id = UUID_TO_BIN(?)").params(state, refundId).update();

			assertProblem(approve(this.managerSteppedUp, refundId), 409, "REFUND_INVALID_TRANSITION");
			assertProblem(adjust(refundId, 5_000, "Bớt"), 409, "REFUND_INVALID_TRANSITION");
			assertProblem(perform(this.managerSteppedUp, rejectRequest(refundId, "Thôi")), 409, "REFUND_INVALID_TRANSITION");
			assertThat(status(refundId)).as(state).isEqualTo(state);
		}
	}

	@Test
	void aRefundOfAnotherPaymentIsUnknown() throws Exception {
		String otherOrder = placeOrder(this.customer, this.branch, 1);
		String otherPayment = this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM pay_payment WHERE order_id = UUID_TO_BIN(?)")
			.param(otherOrder)
			.query(String.class)
			.single();
		String refundId = requestBy(this.manager, 40_000);
		String elsewhere = "/api/backoffice/v1/branches/" + this.branch + "/payments/" + otherPayment + "/refunds/";

		assertProblem(perform(this.managerSteppedUp, post(elsewhere + refundId + "/approve")), 404, "REFUND_NOT_FOUND");
		assertProblem(approve(this.managerSteppedUp, UUID.randomUUID().toString()), 404, "REFUND_NOT_FOUND");
		assertThat(status(refundId)).isEqualTo("REQUESTED");
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	private String requestBy(Session staff, long amount) throws Exception {
		MockHttpServletResponse requested = perform(staff, post(path() + "/refunds")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"amount\": %d, \"method\": \"CASH\", \"reasonCode\": \"CUSTOMER_REQUEST\"}".formatted(amount)));
		assertThat(requested.getStatus()).as(requested.getContentAsString()).isEqualTo(201);
		return JsonPath.read(requested.getContentAsString(), "$.refundId");
	}

	private MockHttpServletResponse approve(Session staff, String refundId) throws Exception {
		return perform(staff, post(path() + "/refunds/" + refundId + "/approve"));
	}

	private MockHttpServletResponse adjust(String refundId, long amount, String reason) throws Exception {
		return perform(this.managerSteppedUp, patch(path() + "/refunds/" + refundId).contentType(MediaType.APPLICATION_JSON)
			.content("{\"amount\": %d, \"adjustReason\": \"%s\"}".formatted(amount, reason)));
	}

	private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder rejectRequest(String refundId,
			String reason) {
		return post(path() + "/refunds/" + refundId + "/reject").contentType(MediaType.APPLICATION_JSON)
			.content("{\"reason\": \"%s\"}".formatted(reason));
	}

	private String status(String refundId) {
		return this.jdbc.sql("SELECT status FROM pay_refund WHERE id = UUID_TO_BIN(?)")
			.param(refundId)
			.query(String.class)
			.single();
	}

	private int refundable() throws Exception {
		MockHttpServletResponse payment = perform(this.manager,
				org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(path()));
		assertThat(payment.getStatus()).as(payment.getContentAsString()).isEqualTo(200);
		return JsonPath.read(payment.getContentAsString(), "$.refundableAmount");
	}

	private long amount(String refundId) {
		return count("SELECT amount FROM pay_refund WHERE id = UUID_TO_BIN(?)", refundId);
	}

	private String selfApproved() {
		return this.jdbc.sql("""
				SELECT JSON_EXTRACT(new_value, '$.selfApproved') FROM aud_audit_log
				WHERE entity_id = UUID_TO_BIN(?) AND action = 'REFUND_APPROVE'
				""").param(this.paymentId).query(String.class).single();
	}

	private long changes(String change) {
		return count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'PaymentChanged' AND JSON_UNQUOTE(JSON_EXTRACT(payload, '$.change')) = ?",
				this.paymentId, change);
	}

	private String path() {
		return "/api/backoffice/v1/branches/" + this.branch + "/payments/" + this.paymentId;
	}

}
