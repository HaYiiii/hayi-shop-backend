package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.payment.application.PaymentReviewAutoCancelService;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Staff holds and the Payment Review Auto-cancel (API 05 §3.3 and §4, Payment §9.8, Decision BJ, BE #165), across
 * Payment and Order: Payment asks through the outbox, Order decides and cancels as {@code JOB}.
 */
class PaymentHoldAutoCancelTest extends CustomerOrderTestSupport {

	@Autowired
	PaymentReviewAutoCancelService autoCancel;

	Session manager;

	Instant now;

	String orderId;

	String paymentId;

	@BeforeEach
	void setUpPaymentInReview() throws Exception {
		this.manager = staffAt(this.branch, "MANAGER");
		this.orderId = placeOrder(this.customer, this.branch, 1);
		this.paymentId = this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM pay_payment WHERE order_id = UUID_TO_BIN(?)")
			.param(this.orderId)
			.query(String.class)
			.single();
		this.now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
		this.clock.freezeAt(this.now);
		this.jdbc.sql("""
				UPDATE pay_payment SET payment_method = 'MANUAL_QR_TRANSFER',
				  prepayment_requirement = 'PARTIAL_PREPAYMENT_REQUIRED', required_prepayment_amount = 20000,
				  payment_due_at = ?, workflow_state = 'REVIEW_REQUIRED', review_required_at = ?, review_expires_at = ?
				WHERE id = UUID_TO_BIN(?)
				""")
			.params(utc(this.now.minus(Duration.ofMinutes(70))), utc(this.now.minus(Duration.ofMinutes(60))),
					utc(this.now.minus(Duration.ofMinutes(1))), this.paymentId)
			.update();
	}

	@AfterEach
	void resetClock() {
		this.clock.reset();
	}

	// --- auto-cancel --------------------------------------------------------------------------------------------

	@Test
	void anExpiredReviewCancelsTheOrderThroughOrderAsAJob() {
		assertThat(requestsAfterRun()).isEqualTo(1);
		assertThat(orderStatus()).as("Payment never changes the Order itself (Payment §9.11)").isEqualTo("PENDING");

		deliverRequests();

		assertThat(orderStatus()).isEqualTo("CANCELLED");
		assertThat(this.jdbc.sql("SELECT CONCAT(cancel_reason_code, '/', cancelled_by_actor_type) FROM ord_order"
				+ " WHERE id = UUID_TO_BIN(?)").param(this.orderId).query(String.class).single())
			.isEqualTo("PAYMENT_REVIEW_EXPIRED/JOB");
		assertThat(settlement()).as("the Payment is cancelled with its Order").isEqualTo("CANCELLED");
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'OrderCancelled' AND JSON_EXTRACT(payload, '$.cancelledBy') = 'JOB'", this.orderId))
			.isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?)"
				+ " AND action = 'ORDER_CANCEL' AND source = 'JOB'", this.orderId))
			.isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM ord_order_status_history WHERE order_id = UUID_TO_BIN(?)"
				+ " AND to_status = 'CANCELLED' AND actor_type = 'JOB'", this.orderId))
			.isEqualTo(1);
	}

	@Test
	void theReviewExpiresExactlyAtReviewExpiresAt() {
		reviewExpiresAt(this.now.plusMillis(1));
		assertThat(requestsAfterRun()).as("one millisecond before").isZero();

		reviewExpiresAt(this.now);

		assertThat(requestsAfterRun()).isEqualTo(1);
	}

	@Test
	void autoCancelIsIdempotent() {
		this.autoCancel.run();
		assertThat(requestsAfterRun()).as("one request per review").isEqualTo(1);
		deliverRequests();
		deliverRequests();

		assertThat(requestsAfterRun()).isEqualTo(1);
		assertThat(cancellationRequests()).isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'OrderCancelled'", this.orderId))
			.isEqualTo(1);
	}

	@Test
	void aPaymentHoldingMoneyStaysInTheQueue() throws Exception {
		this.jdbc.sql("UPDATE pay_payment SET paid_amount = 5000, settlement_status = 'PARTIALLY_PAID'"
				+ " WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();

		assertThat(requestsAfterRun()).isZero();

		assertThat(orderStatus()).isEqualTo("PENDING");
		assertThat(labels(getPayment())).contains("REVIEW_REQUIRED");
	}

	@Test
	void aReportedTransferStaffNeverVerifiedDoesNotSaveTheOrder() throws Exception {
		UUID reported = UuidV7.generate();
		this.jdbc.sql("""
				INSERT INTO pay_payment_transaction (id, payment_id, transaction_code, method, amount, status,
				  customer_reported_at, expires_at, created_at, updated_at)
				VALUES (?, UUID_TO_BIN(?), ?, 'MANUAL_QR_TRANSFER', 20000, 'CUSTOMER_REPORTED', ?, ?, ?, ?)
				""")
			.params(UuidBinary.toBytes(reported), this.paymentId, "HYRPT" + reported.toString().substring(24),
					utc(this.now.minus(Duration.ofMinutes(65))), utc(this.now.minus(Duration.ofMinutes(40))),
					utc(this.now.minus(Duration.ofMinutes(70))), utc(this.now.minus(Duration.ofMinutes(65))))
			.update();

		this.autoCancel.run();
		deliverRequests();

		// Decision BJ3: only verified money counts; a report is not money (Payment §9.7).
		assertThat(orderStatus()).isEqualTo("CANCELLED");

		// Decision BR1, BR3: the job's cancel keeps the report, and Staff can still verify it into a Refund.
		MockHttpServletResponse verified = perform(this.manager,
				post(path() + "/transactions/" + reported + "/verify")
					.header("Idempotency-Key", UUID.randomUUID().toString())
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"receivedAmount\": 20000, \"providerReference\": \"FT-BJ3-" + reported + "\"}"));
		assertThat(verified.getStatus()).as(verified.getContentAsString()).isEqualTo(200);
		assertThat(settlement()).isEqualTo("CANCELLED");
		assertThat(count("SELECT COUNT(*) FROM pay_refund WHERE payment_id = UUID_TO_BIN(?) AND status = 'REQUESTED'"
				+ " AND amount = 20000 AND requested_by_user_id IS NULL", this.paymentId))
			.isEqualTo(1);
	}

	@Test
	void anOrderAlreadyInPreparationIsLeftAsItIs() {
		this.jdbc.sql("UPDATE ord_order SET status = 'PREPARING' WHERE id = UUID_TO_BIN(?)")
			.param(this.orderId)
			.update();

		this.autoCancel.run();
		deliverRequests();

		assertThat(orderStatus()).as("Order decides (Payment §9.8)").isEqualTo("PREPARING");
		assertThat(settlement()).isEqualTo("UNPAID");
		assertThat(requestsAfterRun()).as("the refusal is final, not asked again").isEqualTo(1);
	}

	// --- holds --------------------------------------------------------------------------------------------------

	@Test
	void anActiveHoldPausesTheAutoCancelUntilHoldUntil() throws Exception {
		MockHttpServletResponse held = hold("Khách hẹn chuyển khoản lại", this.now.plus(Duration.ofMinutes(30)));
		assertThat(held.getStatus()).as(held.getContentAsString()).isEqualTo(201);

		assertThat(requestsAfterRun()).isZero();

		this.clock.freezeAt(this.now.plus(Duration.ofMinutes(30)));
		assertThat(requestsAfterRun()).as("holdUntil reached: the hold is over").isEqualTo(1);
		deliverRequests();
		assertThat(orderStatus()).isEqualTo("CANCELLED");
	}

	@Test
	void aHoldPlacedAfterTheRequestWinsAndTheReviewAsksAgainOnceItIsOver() throws Exception {
		assertThat(requestsAfterRun()).isEqualTo(1);
		assertThat(hold("Khách vừa gọi", this.now.plus(Duration.ofMinutes(20))).getStatus()).isEqualTo(201);

		deliverRequests();

		assertThat(orderStatus()).as("Order decides again under the Payment lock (BJ4)").isEqualTo("PENDING");
		assertThat(requestsAfterRun()).as("not while the hold lasts").isEqualTo(1);

		this.clock.freezeAt(this.now.plus(Duration.ofMinutes(20)));
		assertThat(requestsAfterRun()).as("the hold is over: the review asks again").isEqualTo(2);
		deliverRequests();
		assertThat(orderStatus()).isEqualTo("CANCELLED");
	}

	@Test
	void aRequestOvertakenByAHoldIsAskedAgainAfterTheRelease() throws Exception {
		requestsAfterRun();
		String holdId = JsonPath.read(hold("Chờ đối soát", this.now.plus(Duration.ofHours(2))).getContentAsString(),
				"$.payment.holds[0].holdId");
		deliverRequests();
		assertThat(orderStatus()).isEqualTo("PENDING");

		release(holdId);
		this.clock.freezeAt(this.now.plusSeconds(1));

		assertThat(requestsAfterRun()).isEqualTo(2);
		deliverRequests();
		assertThat(orderStatus()).isEqualTo("CANCELLED");
	}

	@Test
	void moneyVerifiedAfterTheRequestKeepsTheOrder() {
		requestsAfterRun();
		this.jdbc.sql("UPDATE pay_payment SET paid_amount = 5000, settlement_status = 'PARTIALLY_PAID'"
				+ " WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();

		deliverRequests();

		assertThat(orderStatus()).isEqualTo("PENDING");
	}

	@Test
	void releasingAHoldLetsTheAutoCancelRunAgain() throws Exception {
		String holdId = JsonPath.read(hold("Chờ đối soát", this.now.plus(Duration.ofHours(2))).getContentAsString(),
				"$.payment.holds[0].holdId");
		assertThat(requestsAfterRun()).isZero();

		MockHttpServletResponse released = release(holdId);

		assertThat(released.getStatus()).as(released.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<List<?>>read(released.getContentAsString(), "$.payment.holds")).isEmpty();
		assertThat(labels(released.getContentAsString())).doesNotContain("STAFF_HOLD");
		assertThat(requestsAfterRun()).isEqualTo(1);
	}

	@Test
	void aHoldShowsOnThePaymentAndInTheQueue() throws Exception {
		Instant until = this.now.plus(Duration.ofMinutes(45));

		String body = hold("  Khách gọi xin thêm thời gian  ", until).getContentAsString();

		assertThat(labels(body)).contains("STAFF_HOLD", "REVIEW_REQUIRED");
		assertThat(JsonPath.<String>read(body, "$.payment.holds[0].reason")).isEqualTo("Khách gọi xin thêm thời gian");
		assertThat(Instant.parse(JsonPath.read(body, "$.payment.holds[0].holdUntil"))).isEqualTo(until);
		assertThat(JsonPath.<String>read(body, "$.payment.holds[0].heldByUserId")).isNotBlank();
		String queue = perform(this.manager, get("/api/backoffice/v1/branches/" + this.branch
				+ "/payment-review-queue?label=STAFF_HOLD")).getContentAsString();
		assertThat(JsonPath.<List<String>>read(queue, "$.items[*].paymentId")).contains(this.paymentId);
		assertThat(count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?)"
				+ " AND action = 'PAYMENT_HOLD' AND reason = 'Khách gọi xin thêm thời gian'", this.paymentId))
			.isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'PaymentChanged'", this.paymentId))
			.isEqualTo(1);
	}

	@Test
	void aHoldNeedsAReasonAndAFutureHoldUntil() throws Exception {
		MockHttpServletResponse blank = hold("   ", this.now.plus(Duration.ofMinutes(5)));
		MockHttpServletResponse past = hold("Lý do", this.now);

		assertProblem(blank, 400, "VALIDATION_FAILED");
		assertThat(blank.getContentAsString()).contains("\"reason\"", "REQUIRED");
		assertProblem(past, 400, "VALIDATION_FAILED");
		assertThat(past.getContentAsString()).contains("\"holdUntil\"", "MUST_BE_FUTURE");
		assertThat(count("SELECT COUNT(*) FROM pay_payment_hold WHERE payment_id = UUID_TO_BIN(?)", this.paymentId))
			.isZero();
	}

	@Test
	void onlyAnOpenPaymentTakesAHold() throws Exception {
		this.jdbc.sql("UPDATE pay_payment SET paid_amount = payable_amount, settlement_status = 'PAID'"
				+ " WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();

		assertProblem(hold("Lý do", this.now.plus(Duration.ofMinutes(5))), 409, "PAYMENT_TRANSACTION_INVALID_STATE");
	}

	@Test
	void releasingAnUnknownHoldIsNotFoundAndAReleasedOneChangesNothing() throws Exception {
		assertProblem(release(UuidV7.generate().toString()), 404, "PAYMENT_HOLD_NOT_FOUND");
		String holdId = JsonPath.read(hold("Lý do", this.now.plus(Duration.ofMinutes(5))).getContentAsString(),
				"$.payment.holds[0].holdId");
		release(holdId);

		MockHttpServletResponse again = release(holdId);

		assertThat(again.getStatus()).isEqualTo(200);
		assertThat(count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?)"
				+ " AND action = 'PAYMENT_HOLD_RELEASE'", this.paymentId))
			.as("released once")
			.isEqualTo(1);
	}

	@Test
	void holdingNeedsPaymentHoldAndTheBranch() throws Exception {
		Session staff = staffAt(this.branch, "STAFF");
		Session elsewhere = staffAt(branchWithPickup(null), "MANAGER");

		assertProblem(perform(staff, holdRequest("Lý do", this.now.plus(Duration.ofMinutes(5)))), 403,
				"PERMISSION_DENIED");
		assertThat(perform(elsewhere, holdRequest("Lý do", this.now.plus(Duration.ofMinutes(5)))).getStatus())
			.isEqualTo(403);
	}

	private MockHttpServletResponse hold(String reason, Instant until) throws Exception {
		return perform(this.manager, holdRequest(reason, until));
	}

	private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder holdRequest(String reason,
			Instant until) {
		return post(path() + "/holds").contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"reason": "%s", "holdUntil": "%s"}
					""".formatted(reason, until));
	}

	private MockHttpServletResponse release(String holdId) throws Exception {
		return perform(this.manager, post(path() + "/holds/" + holdId + "/release"));
	}

	private String getPayment() throws Exception {
		return "{\"payment\":" + perform(this.manager, get(path())).getContentAsString() + "}";
	}

	private static List<String> labels(String body) {
		return JsonPath.read(body, "$.payment.labels");
	}

	private String path() {
		return "/api/backoffice/v1/branches/" + this.branch + "/payments/" + this.paymentId;
	}

	private void reviewExpiresAt(Instant at) {
		this.jdbc.sql("UPDATE pay_payment SET review_expires_at = ? WHERE id = UUID_TO_BIN(?)")
			.params(utc(at), this.paymentId)
			.update();
	}

	private String orderStatus() {
		return this.jdbc.sql("SELECT status FROM ord_order WHERE id = UUID_TO_BIN(?)")
			.param(this.orderId)
			.query(String.class)
			.single();
	}

	private String settlement() {
		return this.jdbc.sql("SELECT settlement_status FROM pay_payment WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.query(String.class)
			.single();
	}

	/** Delivers this Payment's cancellation requests only: a full drain may stop at other tests' events. */
	private void deliverRequests() {
		this.jdbc.sql("SELECT id FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'PaymentCancellationRequested'")
			.param(this.paymentId)
			.query(byte[].class)
			.list()
			.forEach(id -> this.relay.deliver(UuidBinary.fromBytes(id)));
	}

	/** Runs the job, then counts this Payment's requests so far: other tests' Payments share the database. */
	private long requestsAfterRun() {
		this.autoCancel.run();
		return cancellationRequests();
	}

	private long cancellationRequests() {
		return count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'PaymentCancellationRequested'", this.paymentId);
	}

	private static LocalDateTime utc(Instant instant) {
		return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

}
