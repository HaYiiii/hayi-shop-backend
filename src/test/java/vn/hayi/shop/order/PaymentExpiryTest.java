package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import vn.hayi.shop.payment.application.PaymentExpiryService;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Payment Expiry (API 05 §4, Payment §9.8, BE #164) on a fixed clock: QR transactions past {@code expiresAt} expire, a
 * QR Payment past {@code paymentDueAt} without its deposit goes to review, and the Order is left as it is.
 */
class PaymentExpiryTest extends CustomerOrderTestSupport {

	@Autowired
	PaymentExpiryService expiry;

	Instant now;

	String orderId;

	String paymentId;

	@BeforeEach
	void setUpQrPayment() throws Exception {
		this.orderId = placeOrder(this.customer, this.branch, 1);
		this.paymentId = this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM pay_payment WHERE order_id = UUID_TO_BIN(?)")
			.param(this.orderId)
			.query(String.class)
			.single();
		this.now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
		this.clock.freezeAt(this.now);
		qrPayment(20_000, this.now.plus(Duration.ofMinutes(10)));
	}

	@AfterEach
	void resetClock() {
		this.clock.reset();
	}

	@Test
	void aPaymentGoesToReviewWhenItsDueTimeComesWithoutTheDeposit() {
		due(this.now.plusMillis(1));
		this.expiry.run();
		assertThat(workflow()).as("one millisecond before the due time").isEqualTo("NONE");

		due(this.now);
		this.expiry.run();

		assertThat(workflow()).isEqualTo("REVIEW_REQUIRED");
		assertThat(instant("review_required_at")).isEqualTo(this.now);
		assertThat(instant("review_expires_at")).as("the QR default grace, 60 minutes")
			.isEqualTo(this.now.plus(Duration.ofMinutes(60)));
		assertThat(orderStatus()).as("no Order PAYMENT_REVIEW (Payment §9.8)").isEqualTo("PENDING");
		assertThat(paymentChangedEvents()).isEqualTo(1);
	}

	@Test
	void theGraceIsTheBranchsReviewGrace() {
		this.jdbc.sql("""
				INSERT INTO pay_payment_method_config (id, branch_id, method, is_enabled, prepayment_requirement,
				  due_minutes, review_grace_minutes, transaction_ttl_minutes, version, created_at, updated_at)
				VALUES (?, ?, 'MANUAL_QR_TRANSFER', TRUE, 'FULL_PREPAYMENT_REQUIRED', 15, 25, 30, 1, ?, ?)
				""")
			.params(UuidBinary.toBytes(UuidV7.generate()), UuidBinary.toBytes(this.branch), utc(this.now),
					utc(this.now))
			.update();
		due(this.now.minusSeconds(1));

		this.expiry.run();

		assertThat(instant("review_expires_at")).isEqualTo(this.now.plus(Duration.ofMinutes(25)));
	}

	@Test
	void runningAgainChangesNothingMore() {
		due(this.now.minusSeconds(1));
		this.expiry.run();
		UUID transaction = transaction("CREATED", this.now.minusSeconds(1));
		this.expiry.run();

		this.clock.freezeAt(this.now.plus(Duration.ofMinutes(5)));
		PaymentExpiryService.Result again = this.expiry.run();

		assertThat(again.paymentsFlagged()).isZero();
		assertThat(instant("review_required_at")).as("the review clock is not reset (Decision BG5)")
			.isEqualTo(this.now);
		assertThat(paymentChangedEvents()).isEqualTo(1);
		assertThat(transactionStatus(transaction)).isEqualTo("EXPIRED");
	}

	@Test
	void anOrderThatOwesNoDepositIsNotFlagged() {
		qrPayment(0, this.now.minusSeconds(1));

		this.expiry.run();

		assertThat(workflow()).isEqualTo("NONE");
		assertThat(paymentChangedEvents()).isZero();
	}

	@Test
	void aMetDepositIsNotFlagged() {
		due(this.now.minusSeconds(1));
		this.jdbc.sql("UPDATE pay_payment SET paid_amount = 20000, settlement_status = 'PARTIALLY_PAID'"
				+ " WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();

		this.expiry.run();

		assertThat(workflow()).isEqualTo("NONE");
	}

	@Test
	void aPaymentWaitingForStaffAlsoGoesToReview() {
		due(this.now.minusSeconds(1));
		UUID reported = transaction("CUSTOMER_REPORTED", this.now.minus(Duration.ofHours(1)));
		this.jdbc.sql("UPDATE pay_payment SET workflow_state = 'PENDING_VERIFICATION' WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();

		this.expiry.run();

		// The reported transfer still shows as PENDING_VERIFICATION in the queue next to the review (Decision BH2).
		assertThat(workflow()).isEqualTo("REVIEW_REQUIRED");
		assertThat(transactionStatus(reported)).isEqualTo("CUSTOMER_REPORTED");
	}

	@Test
	void aQrTransactionExpiresAtItsExpiresAtButAReportedOneDoesNot() {
		UUID live = transaction("CREATED", this.now.plusMillis(1));
		UUID lapsed = transaction("CREATED", this.now);
		UUID reported = transaction("CUSTOMER_REPORTED", this.now.minus(Duration.ofHours(1)));

		PaymentExpiryService.Result result = this.expiry.run();

		assertThat(transactionStatus(live)).isEqualTo("CREATED");
		assertThat(transactionStatus(lapsed)).isEqualTo("EXPIRED");
		assertThat(transactionStatus(reported)).as("it waits for Staff (Decision BG5)").isEqualTo("CUSTOMER_REPORTED");
		assertThat(result.transactionsExpired()).isPositive();
		assertThat(workflow()).as("transaction expiry is not the due time (Payment §9.8)").isEqualTo("NONE");
	}

	private void qrPayment(long deposit, Instant dueAt) {
		this.jdbc.sql("UPDATE pay_payment SET payment_method = 'MANUAL_QR_TRANSFER',"
				+ " prepayment_requirement = ?, required_prepayment_amount = ?, payment_due_at = ?"
				+ " WHERE id = UUID_TO_BIN(?)")
			.params((deposit > 0) ? "PARTIAL_PREPAYMENT_REQUIRED" : "NOT_REQUIRED", deposit, utc(dueAt), this.paymentId)
			.update();
	}

	private void due(Instant dueAt) {
		this.jdbc.sql("UPDATE pay_payment SET payment_due_at = ? WHERE id = UUID_TO_BIN(?)")
			.params(utc(dueAt), this.paymentId)
			.update();
	}

	private UUID transaction(String status, Instant expiresAt) {
		UUID id = UuidV7.generate();
		this.jdbc.sql("""
				INSERT INTO pay_payment_transaction (id, payment_id, transaction_code, method, amount, status,
				  customer_reported_at, expires_at, created_at, updated_at)
				VALUES (?, UUID_TO_BIN(?), ?, 'MANUAL_QR_TRANSFER', 20000, ?, ?, ?, ?, ?)
				""")
			.params(UuidBinary.toBytes(id), this.paymentId, "HYEXP" + id.toString().substring(24).toUpperCase(),
					status, "CUSTOMER_REPORTED".equals(status) ? utc(this.now) : null, utc(expiresAt),
					utc(this.now.minus(Duration.ofHours(2))), utc(this.now.minus(Duration.ofHours(2))))
			.update();
		return id;
	}

	private String workflow() {
		return this.jdbc.sql("SELECT workflow_state FROM pay_payment WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.query(String.class)
			.single();
	}

	private Instant instant(String column) {
		return this.jdbc.sql("SELECT " + column + " FROM pay_payment WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.query(LocalDateTime.class)
			.single()
			.toInstant(ZoneOffset.UTC);
	}

	private String orderStatus() {
		return this.jdbc.sql("SELECT status FROM ord_order WHERE id = UUID_TO_BIN(?)")
			.param(this.orderId)
			.query(String.class)
			.single();
	}

	private String transactionStatus(UUID id) {
		return this.jdbc.sql("SELECT status FROM pay_payment_transaction WHERE id = ?")
			.param(UuidBinary.toBytes(id))
			.query(String.class)
			.single();
	}

	private long paymentChangedEvents() {
		return count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'PaymentChanged'", this.paymentId);
	}

	private static LocalDateTime utc(Instant instant) {
		return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

}
