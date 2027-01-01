package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import vn.hayi.shop.customer.api.CustomerProfiles;
import vn.hayi.shop.identity.IdentityFixtures;
import vn.hayi.shop.notification.application.NotificationWriter;
import vn.hayi.shop.notification.application.NotificationWriter.NewNotification;
import vn.hayi.shop.notification.application.PaymentReminderService;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;
import vn.hayi.shop.shared.actor.Persona;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * The payment reminders of BE #229 (Decisions BM2, BM3; Notification §14.4, §14.9) on a fixed clock: a QR transaction
 * tells its Customer 5 minutes before {@code expiresAt}, a reported transfer waiting 10 minutes tells every Staff who
 * can verify at the Branch, each once, with the approved copy (D3m); a transaction that has moved on tells no one.
 */
class PaymentRemindersTest extends CustomerOrderTestSupport {

	@Autowired
	PaymentReminderService reminders;

	@Autowired
	CustomerProfiles customerProfiles;

	@Autowired
	NotificationWriter writer;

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
		this.jdbc.sql("UPDATE pay_payment SET payment_method = 'MANUAL_QR_TRANSFER',"
				+ " prepayment_requirement = 'FULL_PREPAYMENT_REQUIRED', required_prepayment_amount = payable_amount"
				+ " WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();
		this.now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
		this.clock.freezeAt(this.now);
	}

	@AfterEach
	void resetClock() {
		this.clock.reset();
	}

	@Test
	void aQrAboutToExpireTellsItsCustomerOnceFiveMinutesBefore() {
		UUID qr = transaction("CREATED", 115_000, this.now.plus(Duration.ofMinutes(5)).plusMillis(1), null);
		this.reminders.run();
		assertThat(notices(qr)).as("still more than 5 minutes to go").isEmpty();

		this.clock.freezeAt(this.now.plusMillis(1));
		this.reminders.run();
		this.clock.freezeAt(this.now.plus(Duration.ofMinutes(2)));
		this.reminders.run();

		List<Map<String, Object>> notices = notices(qr);
		assertThat(notices).as("once per transaction").hasSize(1);
		String expiresAt = hhmm(this.now.plus(Duration.ofMinutes(5)).plusMillis(1));
		assertThat(notices.getFirst()).containsEntry("notification_type", "PAYMENT_EXPIRING")
			.containsEntry("priority_class", "FINANCIAL_CRITICAL")
			.containsEntry("recipient_persona", "CUSTOMER")
			.containsEntry("recipient", customerUser().toString())
			.containsEntry("title_rendered", "Mã QR của đơn " + code() + " sắp hết hạn")
			.containsEntry("body_rendered", "Còn khoảng 5 phút. Chuyển 115.000 ₫ trước " + expiresAt + " để giữ đơn.")
			.containsEntry("deep_link", "/orders/" + this.orderId);
	}

	@Test
	void aQrTheCustomerReportedOrThatHasMovedOnTellsNoOne() {
		Instant soon = this.now.plus(Duration.ofMinutes(3));
		UUID expired = transaction("EXPIRED", 20_000, soon, null);
		UUID lapsed = transaction("CREATED", 20_000, this.now, null);
		this.reminders.run();
		assertThat(notices(expired)).as("no longer CREATED").isEmpty();
		assertThat(notices(lapsed)).as("already past expiresAt").isEmpty();

		UUID qr = transaction("CREATED", 20_000, soon, null);
		transaction("CUSTOMER_REPORTED", 20_000, soon, this.now.minus(Duration.ofMinutes(1)));
		this.reminders.run();
		assertThat(notices(qr)).as("the Customer says they paid (BM2)").isEmpty();
	}

	@Test
	void aQrOfACancelledPaymentTellsNoOne() {
		this.jdbc.sql("UPDATE pay_payment SET settlement_status = 'CANCELLED' WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();
		UUID qr = transaction("CREATED", 20_000, this.now.plus(Duration.ofMinutes(3)), null);

		this.reminders.run();

		assertThat(notices(qr)).isEmpty();
	}

	@Test
	void aTransferWaitingTenMinutesRemindsEveryStaffWhoCanVerifyAtTheBranchOnce() throws Exception {
		UUID staff = staff(this.branch, "STAFF");
		UUID manager = staff(this.branch, "MANAGER");
		staff(this.branch, "BARISTA"); // no PAYMENT_VERIFY
		staff(branchWithPickup(null), "STAFF"); // another Branch
		UUID left = staff(this.branch, "STAFF");
		this.fixtures.endAssignment(left, this.branch);
		UUID disabled = staff(this.branch, "STAFF");
		this.jdbc.sql("UPDATE iam_user SET status = 'DISABLED' WHERE id = ?").param(UuidBinary.toBytes(disabled))
			.update();
		this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail()); // store-wide, but not assigned here
		Instant reportedAt = this.now.minus(Duration.ofMinutes(10)).plusMillis(1);
		UUID transfer = transaction("CUSTOMER_REPORTED", 115_000, null, reportedAt);

		this.reminders.run();
		assertThat(notices(transfer)).as("not 10 minutes yet").isEmpty();

		this.clock.freezeAt(this.now.plusMillis(1));
		this.reminders.run();

		List<Map<String, Object>> notices = notices(transfer);
		assertThat(notices).extracting(notice -> notice.get("recipient"))
			.containsExactlyInAnyOrder(staff.toString(), manager.toString());
		assertThat(notices.getFirst()).containsEntry("notification_type", "PAYMENT_REVIEW_REMINDER")
			.containsEntry("priority_class", "FINANCIAL_CRITICAL")
			.containsEntry("recipient_persona", "STAFF")
			.containsEntry("title_rendered", "Chuyển khoản của đơn " + code() + " chờ kiểm tra 10 phút")
			.containsEntry("body_rendered",
					"115.000 ₫ · khách báo đã chuyển lúc " + hhmm(reportedAt) + ". Mở để xác minh.")
			.containsEntry("deep_link", "/branches/" + this.branch + "/payments/" + this.paymentId);

		UUID newcomer = staff(this.branch, "STAFF");
		this.clock.freezeAt(this.now.plus(Duration.ofMinutes(5)));
		this.reminders.run();
		assertThat(notices(transfer)).as("once per queue entry, even for Staff assigned since").hasSize(2)
			.extracting(notice -> notice.get("recipient"))
			.doesNotContain(newcomer.toString());
	}

	@Test
	void aTransferOfARefundedPaymentOfAnOpenOrderRemindsNoOne() {
		staff(this.branch, "STAFF");
		UUID transfer = transaction("CUSTOMER_REPORTED", 20_000, null, this.now.minus(Duration.ofMinutes(15)));
		this.jdbc.sql("UPDATE pay_payment SET settlement_status = 'REFUNDED' WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();

		this.reminders.run();

		assertThat(notices(transfer)).as("out of the review queue (BK10)").isEmpty();
	}

	@Test
	void aTransferOfACancelledOrderRemindsAlsoOnceItsRefundsCompleted() {
		UUID staff = staff(this.branch, "STAFF");
		UUID transfer = transaction("CUSTOMER_REPORTED", 20_000, null, this.now.minus(Duration.ofMinutes(15)));
		this.jdbc.sql("UPDATE pay_payment SET settlement_status = 'REFUNDED', cancelled_at = UTC_TIMESTAMP(6)"
				+ " WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();

		this.reminders.run();

		assertThat(notices(transfer)).as("Decision BR5")
			.extracting(notice -> notice.get("recipient"))
			.containsExactly(staff.toString());
	}

	@Test
	void aTransferOfACancelledOrderStillReminds() {
		UUID staff = staff(this.branch, "STAFF");
		UUID transfer = transaction("CUSTOMER_REPORTED", 20_000, null, this.now.minus(Duration.ofMinutes(15)));
		this.jdbc.sql("UPDATE pay_payment SET settlement_status = 'CANCELLED' WHERE id = UUID_TO_BIN(?)")
			.param(this.paymentId)
			.update();

		this.reminders.run();

		assertThat(notices(transfer)).as("Decision BR4: it waits in the queue as CANCELLED_TRANSFER_PENDING")
			.extracting(notice -> notice.get("recipient"))
			.containsExactly(staff.toString());
	}

	@Test
	void theRecipientsOfOneTransferAreStoredAllOrNone() {
		UUID first = staff(this.branch, "STAFF");
		UUID second = staff(this.branch, "STAFF");
		UUID source = UuidV7.generate();
		NewNotification remind = reminder(first, source, "PAYMENT_REVIEW_REMINDER");
		NewNotification broken = reminder(second, source, "NO_SUCH_TEMPLATE");

		assertThatThrownBy(() -> this.writer.notifyAll(List.of(remind, broken)))
			.isInstanceOf(IllegalStateException.class);

		assertThat(notices(source)).as("the first one is rolled back with the second").isEmpty();
	}

	private NewNotification reminder(UUID userId, UUID source, String type) {
		return new NewNotification(type, "FINANCIAL_CRITICAL", userId, Persona.STAFF, Channel.staffUser(userId),
				this.branch, "PAYMENT_TRANSACTION", source, type + "|PAYMENT_TRANSACTION|" + source + "|" + userId,
				Map.of("orderCode", "HY1", "amount", "1 ₫", "reportedAt", "09:00"), "/");
	}

	@Test
	void aTransferStaffHaveHandledRemindsNoOne() {
		staff(this.branch, "STAFF");
		UUID verified = transaction("SUCCEEDED", 20_000, null, this.now.minus(Duration.ofMinutes(15)));

		this.reminders.run();

		assertThat(notices(verified)).isEmpty();
	}

	private UUID staff(UUID branchId, String role) {
		UUID userId = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(userId, branchId, role);
		return userId;
	}

	private UUID transaction(String status, long amount, Instant expiresAt, Instant reportedAt) {
		UUID id = UuidV7.generate();
		this.jdbc.sql("""
				INSERT INTO pay_payment_transaction (id, payment_id, transaction_code, method, amount, status,
				  customer_reported_at, expires_at, created_at, updated_at)
				VALUES (?, UUID_TO_BIN(?), ?, 'MANUAL_QR_TRANSFER', ?, ?, ?, ?, ?, ?)
				""")
			.params(UuidBinary.toBytes(id), this.paymentId, "HYREM" + id.toString().substring(24).toUpperCase(),
					amount, status, utcOrNull(reportedAt), utcOrNull(expiresAt),
					utc(this.now.minus(Duration.ofMinutes(30))), utc(this.now.minus(Duration.ofMinutes(30))))
			.update();
		return id;
	}

	private List<Map<String, Object>> notices(UUID transactionId) {
		return this.jdbc.sql("""
				SELECT notification_type, priority_class, recipient_persona, BIN_TO_UUID(recipient_user_id) AS recipient,
				  title_rendered, body_rendered, deep_link
				FROM ntf_notification WHERE source_type = 'PAYMENT_TRANSACTION' AND source_id = ?
				ORDER BY created_at
				""").param(UuidBinary.toBytes(transactionId)).query().listOfRows();
	}

	private UUID customerUser() {
		return this.customerProfiles.userIdOf(this.customer.customerId()).orElseThrow();
	}

	private String code() {
		return this.jdbc.sql("SELECT order_code FROM ord_order WHERE id = UUID_TO_BIN(?)")
			.param(this.orderId)
			.query(String.class)
			.single();
	}

	private static String hhmm(Instant instant) {
		return instant.atZone(BranchTime.DEFAULT_ZONE).format(DateTimeFormatter.ofPattern("HH:mm"));
	}

	private static LocalDateTime utcOrNull(Instant instant) {
		return (instant != null) ? utc(instant) : null;
	}

	private static LocalDateTime utc(Instant instant) {
		return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

}
