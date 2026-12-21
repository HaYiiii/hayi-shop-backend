package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Cancelling an Order that holds verified money (Decision G6, BE #187; replaces the BI13 409): on every Staff and
 * Customer path the Order and its Payment are cancelled and the system requests a Refund of all of it, which Staff may
 * adjust and approve but never reject (BK5).
 */
class CancelWithRefundFlowTest extends CustomerOrderTestSupport {

	Session manager;

	Session managerSteppedUp;

	String orderId;

	String paymentId;

	@BeforeEach
	void setUpPaidOrder() {
		UUID managerId = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(managerId, this.branch, "MANAGER");
		this.manager = this.fixtures.openSession(managerId);
		this.managerSteppedUp = this.fixtures.openSteppedUpSession(managerId);
		this.orderId = placeOrderQuietly();
		this.jdbc.sql("UPDATE pay_payment SET payment_method = 'MANUAL_QR_TRANSFER',"
				+ " prepayment_requirement = 'PARTIAL_PREPAYMENT_REQUIRED', required_prepayment_amount = 20000,"
				+ " payment_due_at = ? WHERE order_id = UUID_TO_BIN(?)")
			.params(Instant.now().plus(Duration.ofMinutes(20)), this.orderId)
			.update();
		this.paymentId = paymentOf(this.orderId);
	}

	@Test
	void aCustomerCancelOfAPaidOrderRequestsARefundOfEverything() throws Exception {
		collect(this.paymentId, 10_000);

		MockHttpServletResponse cancelled = customerCancel(this.orderId, UUID.randomUUID());

		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);
		assertThat(status("ord_order", this.orderId)).isEqualTo("CANCELLED");
		assertThat(settlement(this.paymentId)).isEqualTo("CANCELLED");
		Map<String, Object> refund = onlyRefund(this.paymentId);
		assertThat(refund).containsEntry("status", "REQUESTED")
			.containsEntry("amount", 10_000L)
			.containsEntry("reason_code", "ORDER_CANCELLED")
			.containsEntry("method", "CASH")
			.containsEntry("requested_by", null);
		assertThat(count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?)"
				+ " AND action = 'REFUND_REQUEST' AND source = 'SYSTEM'", this.paymentId))
			.isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'PaymentChanged' AND JSON_UNQUOTE(payload->'$.change') = 'REFUND_REQUEST'"
				+ " AND JSON_UNQUOTE(payload->'$.settlementStatus') = 'CANCELLED'", this.paymentId))
			.isEqualTo(1);
	}

	@Test
	void aReplayedCancelMakesNoSecondRefund() throws Exception {
		collect(this.paymentId, 10_000);
		UUID key = UUID.randomUUID();
		assertThat(customerCancel(this.orderId, key).getStatus()).isEqualTo(200);

		MockHttpServletResponse replayed = customerCancel(this.orderId, key);

		assertThat(replayed.getStatus()).as(replayed.getContentAsString()).isEqualTo(200);
		assertThat(count("SELECT COUNT(*) FROM pay_refund WHERE payment_id = UUID_TO_BIN(?)", this.paymentId))
			.isEqualTo(1);
	}

	@Test
	void aStaffCancelAfterAVerifiedTransferRefundsByBankTransfer() throws Exception {
		UUID reported = transaction(this.paymentId, 20_000);
		MockHttpServletResponse verified = perform(this.manager,
				post(staffPayment(this.paymentId) + "/transactions/" + reported + "/verify")
					.header("Idempotency-Key", UUID.randomUUID().toString())
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"receivedAmount\": 20000, \"providerReference\": \"FT-G6-" + reported + "\"}"));
		assertThat(verified.getStatus()).as(verified.getContentAsString()).isEqualTo(200);

		MockHttpServletResponse cancelled = perform(this.manager,
				post("/api/backoffice/v1/branches/" + this.branch + "/orders/" + this.orderId + "/cancel")
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"reasonCode\": \"CUSTOMER_REQUEST\"}"));

		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);
		assertThat(status("ord_order", this.orderId)).isEqualTo("CANCELLED");
		assertThat(settlement(this.paymentId)).isEqualTo("CANCELLED");
		assertThat(onlyRefund(this.paymentId)).containsEntry("amount", 20_000L)
			.containsEntry("method", "MANUAL_BANK_TRANSFER");
	}

	@Test
	void aBulkCancelRefundsEachPaidOrder() throws Exception {
		collect(this.paymentId, 10_000);
		String unpaid = placeOrderQuietly();

		MockHttpServletResponse bulk = perform(this.manager,
				post("/api/backoffice/v1/branches/" + this.branch + "/orders/bulk/cancel")
					.header("Idempotency-Key", UUID.randomUUID().toString())
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"orderIds\": [\"" + this.orderId + "\", \"" + unpaid
							+ "\"], \"reasonCode\": \"CUSTOMER_REQUEST\"}"));

		assertThat(bulk.getStatus()).as(bulk.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<List<String>>read(bulk.getContentAsString(), "$.results[*].status"))
			.containsExactly("SUCCEEDED", "SUCCEEDED");
		assertThat(onlyRefund(this.paymentId)).containsEntry("amount", 10_000L);
		assertThat(settlement(paymentOf(unpaid))).isEqualTo("CANCELLED");
		assertThat(count("SELECT COUNT(*) FROM pay_refund WHERE payment_id = UUID_TO_BIN(?)", paymentOf(unpaid)))
			.as("nothing collected, nothing to give back")
			.isZero();
	}

	@Test
	void theSystemRefundIsAdjustedAndApprovedButNeverRejected() throws Exception {
		collect(this.paymentId, 10_000);
		assertThat(customerCancel(this.orderId, null).getStatus()).isEqualTo(200);
		String refund = staffPayment(this.paymentId) + "/refunds/" + onlyRefund(this.paymentId).get("id");

		assertProblem(perform(this.managerSteppedUp, post(refund + "/reject").contentType(MediaType.APPLICATION_JSON)
			.content("{\"reason\": \"Không hoàn\"}")), 409, "REFUND_INVALID_TRANSITION");

		MockHttpServletResponse adjusted = perform(this.managerSteppedUp, patch(refund)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"amount\": 7000, \"adjustReason\": \"Giữ phí đã làm món\"}"));
		assertThat(adjusted.getStatus()).as(adjusted.getContentAsString()).isEqualTo(200);
		MockHttpServletResponse approved = perform(this.managerSteppedUp, post(refund + "/approve"));
		assertThat(approved.getStatus()).as(approved.getContentAsString()).isEqualTo(200);
		assertThat(onlyRefund(this.paymentId)).containsEntry("status", "APPROVED").containsEntry("amount", 7_000L);
	}

	@Test
	void staffChangeTheMethodOfARequestedRefund() throws Exception {
		collect(this.paymentId, 10_000);
		assertThat(customerCancel(this.orderId, null).getStatus()).isEqualTo(200);
		String refund = staffPayment(this.paymentId) + "/refunds/" + onlyRefund(this.paymentId).get("id");

		MockHttpServletResponse changed = perform(this.managerSteppedUp, patch(refund)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"method\": \"MANUAL_BANK_TRANSFER\", \"adjustReason\": \"Khách muốn nhận chuyển khoản\"}"));

		// Decision BK9: the amount stays when only the method is sent; Audit keeps both values.
		assertThat(changed.getStatus()).as(changed.getContentAsString()).isEqualTo(200);
		assertThat(onlyRefund(this.paymentId)).containsEntry("method", "MANUAL_BANK_TRANSFER")
			.containsEntry("amount", 10_000L);
		assertThat(count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?)"
				+ " AND action = 'REFUND_ADJUST' AND JSON_UNQUOTE(old_value->'$.method') = 'CASH'"
				+ " AND JSON_UNQUOTE(new_value->'$.method') = 'MANUAL_BANK_TRANSFER'", this.paymentId))
			.isEqualTo(1);
	}

	@Test
	void anAdjustmentChangesSomething() throws Exception {
		collect(this.paymentId, 10_000);
		assertThat(customerCancel(this.orderId, null).getStatus()).isEqualTo(200);
		String refund = staffPayment(this.paymentId) + "/refunds/" + onlyRefund(this.paymentId).get("id");

		MockHttpServletResponse refused = perform(this.managerSteppedUp, patch(refund)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"adjustReason\": \"Không đổi gì\"}"));

		assertProblem(refused, 400, "VALIDATION_FAILED");
		assertThat(JsonPath.<String>read(refused.getContentAsString(), "$.errors[0].field")).isEqualTo("amount");
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	private String placeOrderQuietly() {
		try {
			return placeOrder(this.customer, this.branch, 1);
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private void collect(String paymentId, long amount) throws Exception {
		MockHttpServletResponse collected = perform(this.manager, post(staffPayment(paymentId) + "/collect")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"method\": \"PAY_AT_STORE\", \"amount\": %d, \"providerReference\": null}".formatted(amount)));
		assertThat(collected.getStatus()).as(collected.getContentAsString()).isEqualTo(200);
	}

	private MockHttpServletResponse customerCancel(String orderId, UUID key) throws Exception {
		var request = post("/api/customer/v1/orders/" + orderId + "/cancel").contentType(MediaType.APPLICATION_JSON)
			.content("{\"reasonCode\": \"CHANGED_MIND\"}");
		return perform(this.customer, (key != null) ? request.header("Idempotency-Key", key.toString()) : request);
	}

	private UUID transaction(String paymentId, long amount) {
		UUID id = UuidV7.generate();
		Instant now = Instant.now();
		this.jdbc.sql("""
				INSERT INTO pay_payment_transaction (id, payment_id, transaction_code, method, amount, status,
				  customer_reported_at, expires_at, created_at, updated_at)
				VALUES (?, UUID_TO_BIN(?), ?, 'MANUAL_QR_TRANSFER', ?, 'CUSTOMER_REPORTED', ?, ?, ?, ?)
				""").params(UuidBinary.toBytes(id), paymentId, "HYPAY" + id.toString().substring(28).toUpperCase(),
				amount, now, now.plus(Duration.ofMinutes(30)), now, now)
			.update();
		this.jdbc.sql("UPDATE pay_payment SET workflow_state = 'PENDING_VERIFICATION' WHERE id = UUID_TO_BIN(?)")
			.param(paymentId)
			.update();
		return id;
	}

	private Map<String, Object> onlyRefund(String paymentId) {
		return this.jdbc.sql("SELECT BIN_TO_UUID(id) AS id, status, amount, reason_code, method,"
				+ " BIN_TO_UUID(requested_by_user_id) AS requested_by FROM pay_refund WHERE payment_id = UUID_TO_BIN(?)")
			.param(paymentId)
			.query()
			.singleRow();
	}

	private String paymentOf(String orderId) {
		return this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM pay_payment WHERE order_id = UUID_TO_BIN(?)")
			.param(orderId)
			.query(String.class)
			.single();
	}

	private String settlement(String paymentId) {
		return this.jdbc.sql("SELECT settlement_status FROM pay_payment WHERE id = UUID_TO_BIN(?)")
			.param(paymentId)
			.query(String.class)
			.single();
	}

	private String status(String table, String id) {
		return this.jdbc.sql("SELECT status FROM " + table + " WHERE id = UUID_TO_BIN(?)")
			.param(id)
			.query(String.class)
			.single();
	}

	private String staffPayment(String paymentId) {
		return "/api/backoffice/v1/branches/" + this.branch + "/payments/" + paymentId;
	}

}
