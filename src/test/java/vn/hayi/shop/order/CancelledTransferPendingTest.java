package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.notification.application.PaymentReminderService;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Decision BR (BE #256): an Order cancelled while the Customer's reported transfer is still unchecked. The Payment is
 * {@code CANCELLED} but the transfer stays {@code CUSTOMER_REPORTED}, waits in the queue as
 * {@code CANCELLED_TRANSFER_PENDING} (BR2), and Staff can still verify it, which gives the money back through a
 * system Refund (BR3, G6), or reject it, which gives back nothing.
 */
class CancelledTransferPendingTest extends CustomerOrderTestSupport {

	@Autowired
	PaymentReminderService reminders;

	Session manager;

	Session managerSteppedUp;

	String orderId;

	String paymentId;

	UUID reported;

	@BeforeEach
	void setUpOrderWithAReportedTransfer() throws Exception {
		UUID managerId = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(managerId, this.branch, "MANAGER");
		this.manager = this.fixtures.openSession(managerId);
		this.managerSteppedUp = this.fixtures.openSteppedUpSession(managerId);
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
		this.reported = reportedTransfer(20_000);
	}

	@Test
	void aStaffCancelLeavesTheTransferVerifiableAndVerifyingItRequestsItsRefund() throws Exception {
		MockHttpServletResponse cancelled = perform(this.manager,
				post("/api/backoffice/v1/branches/" + this.branch + "/orders/" + this.orderId + "/cancel")
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"reasonCode\": \"CUSTOMER_REQUEST\"}"));
		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);
		assertThat(settlement()).isEqualTo("CANCELLED");
		assertThat(transactionStatus()).as("BR1: the report is kept").isEqualTo("CUSTOMER_REPORTED");
		assertThat(queueLabels()).as("BR2").containsExactly("CANCELLED_TRANSFER_PENDING");

		MockHttpServletResponse verified = verify(this.reported, 20_000);

		assertThat(verified.getStatus()).as(verified.getContentAsString()).isEqualTo(200);
		assertThat(settlement()).as("still cancelled").isEqualTo("CANCELLED");
		assertThat(transactionStatus()).isEqualTo("SUCCEEDED");
		assertThat(refunds()).singleElement()
			.satisfies(refund -> assertThat(refund).containsEntry("status", "REQUESTED")
				.containsEntry("amount", 20_000L)
				.containsEntry("reason_code", "ORDER_CANCELLED")
				.containsEntry("method", "MANUAL_BANK_TRANSFER")
				.containsEntry("requested_by", null));
		assertThat(queueLabels()).as("only the Refund waits now").containsExactly("REFUND_REQUESTED");

		assertProblem(verify(this.reported, 20_000), 409, "PAYMENT_TRANSACTION_INVALID_STATE");
		assertThat(refunds()).as("a second verify makes no second Refund").hasSize(1);
	}

	@Test
	void aLateVerifyRefundsOnlyWhatJustCameInAndNeverMakesTheOrderConfirmable() throws Exception {
		MockHttpServletResponse collected = perform(this.manager, post(staffPayment() + "/collect")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"method\": \"PAY_AT_STORE\", \"amount\": 10000, \"providerReference\": null}"));
		assertThat(collected.getStatus()).as(collected.getContentAsString()).isEqualTo(200);
		assertThat(perform(this.customer, post("/api/customer/v1/orders/" + this.orderId + "/cancel")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"reasonCode\": \"CHANGED_MIND\"}")).getStatus()).isEqualTo(200);
		String first = staffPayment() + "/refunds/" + refunds().getFirst().get("id");
		MockHttpServletResponse kept = perform(this.managerSteppedUp, patch(first)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"amount\": 7000, \"adjustReason\": \"Giữ phí đã làm món\"}"));
		assertThat(kept.getStatus()).as(kept.getContentAsString()).isEqualTo(200);

		MockHttpServletResponse verified = verify(this.reported, 20_000);

		assertThat(verified.getStatus()).as(verified.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<Boolean>read(verified.getContentAsString(), "$.orderEligibleForConfirmation"))
			.as("a cancelled Order is never confirmed").isFalse();
		assertThat(refunds()).extracting(refund -> refund.get("amount"))
			.as("the 3,000 Staff kept stays kept (BK8): the new Refund is what just came in")
			.containsExactly(7_000L, 20_000L);
	}

	@Test
	void aCustomerCancelLeavesTheTransferRejectableAndRejectingItGivesNothingBack() throws Exception {
		MockHttpServletResponse cancelled = perform(this.customer,
				post("/api/customer/v1/orders/" + this.orderId + "/cancel").contentType(MediaType.APPLICATION_JSON)
					.content("{\"reasonCode\": \"CHANGED_MIND\"}"));
		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);
		assertThat(queueLabels()).containsExactly("CANCELLED_TRANSFER_PENDING");

		MockHttpServletResponse rejected = perform(this.manager,
				post(staffPayment() + "/transactions/" + this.reported + "/reject")
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"reason\": \"Không thấy tiền về\"}"));

		assertThat(rejected.getStatus()).as(rejected.getContentAsString()).isEqualTo(200);
		assertThat(transactionStatus()).isEqualTo("FAILED");
		assertThat(refunds()).isEmpty();
		assertThat(queueLabels()).as("out of the queue").isNull();
	}

	@Test
	void onACancelledPaymentOnlyAReportedTransferCanBeSettledAndNothingIsCollected() throws Exception {
		this.jdbc.sql("UPDATE pay_payment SET settlement_status = 'CANCELLED' WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();
		UUID open = transfer("CREATED", 20_000);

		assertProblem(verify(open, 20_000), 409, "PAYMENT_TRANSACTION_INVALID_STATE");
		assertProblem(perform(this.manager, post(staffPayment() + "/transactions/" + open + "/reject")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"reason\": \"Huỷ\"}")), 409, "PAYMENT_TRANSACTION_INVALID_STATE");
		assertProblem(perform(this.manager, post(staffPayment() + "/collect")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"method\": \"PAY_AT_STORE\", \"amount\": 10000, \"providerReference\": null}")), 409,
				"PAYMENT_TRANSACTION_INVALID_STATE");
	}

	@Test
	void aTransferStillWaitsOnceTheCancelRefundCompletedAndItsLateVerifyRefundsExactlyWhatCameIn()
			throws Exception {
		MockHttpServletResponse collected = perform(this.manager, post(staffPayment() + "/collect")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"method\": \"PAY_AT_STORE\", \"amount\": 10000, \"providerReference\": null}"));
		assertThat(collected.getStatus()).as(collected.getContentAsString()).isEqualTo(200);
		assertThat(perform(this.customer, post("/api/customer/v1/orders/" + this.orderId + "/cancel")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"reasonCode\": \"CHANGED_MIND\"}")).getStatus()).isEqualTo(200);
		completeRefund(refunds().getFirst().get("id").toString());
		assertThat(settlement()).isEqualTo("REFUNDED");
		assertThat(queueLabels()).as("Decision BR5: still waits").containsExactly("CANCELLED_TRANSFER_PENDING");

		MockHttpServletResponse verified = verify(this.reported, 20_000);

		assertThat(verified.getStatus()).as(verified.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<Boolean>read(verified.getContentAsString(), "$.orderEligibleForConfirmation")).isFalse();
		assertThat(settlement()).as("back to refund handling").isEqualTo("CANCELLED");
		assertThat(refunds()).extracting(refund -> refund.get("status") + " " + refund.get("amount"))
			.containsExactly("COMPLETED 10000", "REQUESTED 20000");
		assertThat(queueLabels()).containsExactly("REFUND_REQUESTED");
	}

	@Test
	void aPaymentRefundedWhileTheOrderWasOpenKeepsTheTransferSettleableOnceTheOrderIsCancelled() throws Exception {
		collect(10_000);
		MockHttpServletResponse requested = perform(this.manager, post(staffPayment() + "/refunds")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"amount\": 10000, \"method\": \"CASH\", \"reasonCode\": \"STORE_ISSUE\"}"));
		assertThat(requested.getStatus()).as(requested.getContentAsString()).isEqualTo(201);
		completeRefund(JsonPath.read(requested.getContentAsString(), "$.refundId"));
		assertThat(settlement()).isEqualTo("REFUNDED");
		assertThat(queueLabels()).as("the Order is still open (BK10)").isNull();

		customerCancel();

		assertThat(settlement()).as("nothing more to give back").isEqualTo("REFUNDED");
		assertThat(refunds()).hasSize(1);
		assertThat(queueLabels()).as("Decision BR5").containsExactly("CANCELLED_TRANSFER_PENDING");
		this.clock.freezeAt(Instant.now().plus(Duration.ofMinutes(15)));
		try {
			this.reminders.run();
		}
		finally {
			this.clock.reset();
		}
		assertThat(count("SELECT COUNT(*) FROM ntf_notification WHERE notification_type = 'PAYMENT_REVIEW_REMINDER'"
				+ " AND source_id = ?", UuidBinary.toBytes(this.reported)))
			.as("BR4 with BR5: the manager is reminded")
			.isEqualTo(1);
		MockHttpServletResponse verified = verify(this.reported, 20_000);
		assertThat(verified.getStatus()).as(verified.getContentAsString()).isEqualTo(200);
		assertThat(settlement()).isEqualTo("CANCELLED");
		assertThat(refunds()).extracting(refund -> refund.get("status") + " " + refund.get("amount"))
			.containsExactly("COMPLETED 10000", "REQUESTED 20000");
	}

	@Test
	void aLateRejectNeverMakesTheCancelledOrderConfirmable() throws Exception {
		this.jdbc.sql("UPDATE pay_payment SET prepayment_requirement = 'NOT_REQUIRED', required_prepayment_amount = 0"
				+ " WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();
		collect(10_000);
		customerCancel();
		completeRefund(refunds().getFirst().get("id").toString());
		assertThat(settlement()).isEqualTo("REFUNDED");

		MockHttpServletResponse rejected = perform(this.manager,
				post(staffPayment() + "/transactions/" + this.reported + "/reject")
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"reason\": \"Không thấy tiền về\"}"));

		assertThat(rejected.getStatus()).as(rejected.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<Boolean>read(rejected.getContentAsString(), "$.orderEligibleForConfirmation")).isFalse();
	}

	private void collect(long amount) throws Exception {
		MockHttpServletResponse collected = perform(this.manager, post(staffPayment() + "/collect")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"method\": \"PAY_AT_STORE\", \"amount\": %d, \"providerReference\": null}".formatted(amount)));
		assertThat(collected.getStatus()).as(collected.getContentAsString()).isEqualTo(200);
	}

	private void customerCancel() throws Exception {
		MockHttpServletResponse cancelled = perform(this.customer,
				post("/api/customer/v1/orders/" + this.orderId + "/cancel").contentType(MediaType.APPLICATION_JSON)
					.content("{\"reasonCode\": \"CHANGED_MIND\"}"));
		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);
	}

	@Test
	void aRefundedPaymentOfAnOpenOrderSettlesNoReportedTransfer() throws Exception {
		this.jdbc.sql("UPDATE pay_payment SET settlement_status = 'REFUNDED' WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();

		assertProblem(verify(this.reported, 20_000), 409, "PAYMENT_TRANSACTION_INVALID_STATE");
		assertThat(queueLabels()).isNull();
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	private MockHttpServletResponse verify(UUID transactionId, long amount) throws Exception {
		return perform(this.manager, post(staffPayment() + "/transactions/" + transactionId + "/verify")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"receivedAmount\": %d, \"providerReference\": \"FT-BR-%s\"}".formatted(amount,
					UUID.randomUUID())));
	}

	/** Approves (step-up), starts and completes the Refund, with evidence. */
	private void completeRefund(String refundId) throws Exception {
		String refund = staffPayment() + "/refunds/" + refundId;
		assertThat(perform(this.managerSteppedUp, post(refund + "/approve")).getStatus()).isEqualTo(200);
		assertThat(perform(this.manager, post(refund + "/start-processing")).getStatus()).isEqualTo(200);
		UUID evidence = UuidV7.generate();
		Instant now = Instant.now();
		this.jdbc.sql("""
				INSERT INTO sto_stored_object (id, provider, bucket, object_key, purpose, status, visibility,
				  created_at, updated_at, version)
				VALUES (?, 'S3', 'hayi-private-test', ?, 'REFUND_EVIDENCE', 'ACTIVE', 'PRIVATE', ?, ?, 0)
				""").params(UuidBinary.toBytes(evidence), "refund-evidence/" + evidence + ".pdf", now, now).update();
		MockHttpServletResponse completed = perform(this.manager, post(refund + "/complete")
			.header("Idempotency-Key", UUID.randomUUID().toString())
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"evidenceObjectId\": \"%s\"}".formatted(evidence)));
		assertThat(completed.getStatus()).as(completed.getContentAsString()).isEqualTo(200);
	}

	/** The labels of this Payment in the queue, or {@code null} when it is not listed. */
	private List<String> queueLabels() throws Exception {
		MockHttpServletResponse queue = perform(this.manager,
				get("/api/backoffice/v1/branches/" + this.branch + "/payment-review-queue?size=100"));
		assertThat(queue.getStatus()).as(queue.getContentAsString()).isEqualTo(200);
		List<List<String>> labels = JsonPath.read(queue.getContentAsString(),
				"$.items[?(@.paymentId == '" + this.paymentId + "')].labels");
		return labels.isEmpty() ? null : labels.getFirst();
	}

	private UUID reportedTransfer(long amount) {
		UUID id = transfer("CUSTOMER_REPORTED", amount);
		this.jdbc.sql("UPDATE pay_payment SET workflow_state = 'PENDING_VERIFICATION' WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();
		return id;
	}

	private UUID transfer(String status, long amount) {
		UUID id = UuidV7.generate();
		Instant now = Instant.now();
		this.jdbc.sql("""
				INSERT INTO pay_payment_transaction (id, payment_id, transaction_code, method, amount, status,
				  customer_reported_at, expires_at, created_at, updated_at)
				VALUES (?, UUID_TO_BIN(?), ?, 'MANUAL_QR_TRANSFER', ?, ?, ?, ?, ?, ?)
				""").params(UuidBinary.toBytes(id), this.paymentId, "HYBR" + id.toString().substring(27).toUpperCase(),
				amount, status, "CUSTOMER_REPORTED".equals(status) ? now : null, now.plus(Duration.ofMinutes(30)), now,
				now)
			.update();
		return id;
	}

	private List<Map<String, Object>> refunds() {
		return this.jdbc.sql("SELECT BIN_TO_UUID(id) AS id, status, amount, reason_code, method,"
				+ " BIN_TO_UUID(requested_by_user_id) AS requested_by FROM pay_refund WHERE payment_id = UUID_TO_BIN(?)"
				+ " ORDER BY created_at, id")
			.param(this.paymentId)
			.query()
			.listOfRows();
	}

	private String transactionStatus() {
		return this.jdbc.sql("SELECT status FROM pay_payment_transaction WHERE id = ?")
			.param(UuidBinary.toBytes(this.reported))
			.query(String.class)
			.single();
	}

	private String settlement() {
		return this.jdbc.sql("SELECT settlement_status FROM pay_payment WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.query(String.class)
			.single();
	}

	private String staffPayment() {
		return "/api/backoffice/v1/branches/" + this.branch + "/payments/" + this.paymentId;
	}

}
