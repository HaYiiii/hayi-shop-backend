package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * The Customer order notices of BE #227 (Notification §14.3, §14.5, Decision G6), over the fixture of
 * {@link CustomerOrderTestSupport}: a confirmed Order and an Order cancelled by someone else each tell the Customer
 * once, {@code ACTIVE_ORDER_CRITICAL}, with the approved copy (D3m); the cancel notice gives the reason label and never an amount; the
 * Customer's own cancel (BQ1) and a confirmation already overtaken tell no one.
 */
class OrderNoticesTest extends CustomerOrderTestSupport {

	static final DateTimeFormatter DD_MM = DateTimeFormatter.ofPattern("dd/MM");

	Session manager;

	@BeforeEach
	void setUpManager() {
		this.manager = staffAt(this.branch, "MANAGER");
	}

	@Test
	void aConfirmedOrderTellsItsCustomerOnceEvenWhenTheEventIsHandledAgain() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);

		command(orderId, "confirm", "{}");
		drain(orderId);

		Map<String, Object> notice = onlyNotice(orderId);
		assertThat(notice).containsEntry("type", "ORDER_CONFIRMED")
			.containsEntry("priorityClass", "ACTIVE_ORDER_CRITICAL")
			.containsEntry("title", "Đơn " + code(orderId) + " đã được xác nhận")
			.containsEntry("body", "Tiệm đang chuẩn bị. Giờ lấy dự kiến " + pickupTime(orderId) + " ngày "
					+ DAY.format(DD_MM) + " tại HaYi test.")
			.containsEntry("deepLink", "/orders/" + orderId);

		handleAgain(orderId, "notification.OrderConfirmed");
		assertThat(notices(orderId)).as("one per Order and state").isEqualTo(1);
	}

	@Test
	void anOrderForTodayGivesOnlyThePickupTime() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		command(orderId, "confirm", "{}");

		this.clock.freezeAt(DAY.atTime(9, 0).atZone(BranchTime.DEFAULT_ZONE).toInstant());
		try {
			drain(orderId);
		}
		finally {
			this.clock.reset();
		}

		assertThat(storedBody(orderId))
			.isEqualTo("Tiệm đang chuẩn bị. Giờ lấy dự kiến " + pickupTime(orderId) + " tại HaYi test.");
	}

	@Test
	void anotherDayIsJudgedInHoChiMinhTime() throws Exception {
		String lastMinute = placeOrder(this.customer, this.branch, 1);
		String firstMinute = placeOrder(this.customer, this.branch, 1);
		Instant midnight = DAY.atStartOfDay(BranchTime.DEFAULT_ZONE).toInstant();
		// The relay drains every due event, so each Order is confirmed only right before its own drain.
		command(lastMinute, "confirm", "{}");
		try {
			this.clock.freezeAt(midnight.minusSeconds(1)); // 23:59:59 the day before, 16:59:59 UTC
			drain(lastMinute);
		}
		finally {
			this.clock.reset();
		}
		command(firstMinute, "confirm", "{}");
		try {
			this.clock.freezeAt(midnight); // 00:00 on the day, still the day before in UTC
			drain(firstMinute);
		}
		finally {
			this.clock.reset();
		}

		assertThat(storedBody(lastMinute)).contains(pickupTime(lastMinute) + " ngày " + DAY.format(DD_MM) + " tại");
		assertThat(storedBody(firstMinute)).contains("dự kiến " + pickupTime(firstMinute) + " tại");
	}

	private String storedBody(String orderId) {
		return this.jdbc.sql("SELECT body_rendered FROM ntf_notification WHERE source_type = 'ORDER'"
				+ " AND source_id = UUID_TO_BIN(?) AND notification_type = 'ORDER_CONFIRMED'")
			.param(orderId)
			.query(String.class)
			.single();
	}

	@Test
	void aConfirmationAlreadyOvertakenByReadyIsNotSent() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		command(orderId, "confirm", "{}");
		command(orderId, "start-preparing", "{}");
		command(orderId, "mark-ready", "{\"override\": true, \"reason\": \"Đã pha xong\"}");

		drain(orderId);

		assertThat(types(orderId)).containsExactly("ORDER_READY");
	}

	@Test
	void aStaffCancelOfAPaidOrderGivesTheReasonAndTheRefundButNoAmount() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		String paymentId = paymentOf(orderId);
		this.jdbc.sql("UPDATE pay_payment SET payment_method = 'MANUAL_QR_TRANSFER',"
				+ " prepayment_requirement = 'PARTIAL_PREPAYMENT_REQUIRED', required_prepayment_amount = 20000,"
				+ " payment_due_at = ? WHERE id = UUID_TO_BIN(?)")
			.params(Instant.now().plus(Duration.ofMinutes(20)), paymentId)
			.update();
		MockHttpServletResponse collected = perform(this.manager,
				post("/api/backoffice/v1/branches/" + this.branch + "/payments/" + paymentId + "/collect")
					.header("Idempotency-Key", UUID.randomUUID().toString())
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"method\": \"PAY_AT_STORE\", \"amount\": 10000, \"providerReference\": null}"));
		assertThat(collected.getStatus()).as(collected.getContentAsString()).isEqualTo(200);

		command(orderId, "cancel", "{\"reasonCode\": \"OUT_OF_STOCK\", \"reason\": \"Hết sữa\"}");
		drain(orderId);

		Map<String, Object> notice = onlyNotice(orderId);
		assertThat(notice).containsEntry("type", "ORDER_CANCELLED")
			.containsEntry("priorityClass", "ACTIVE_ORDER_CRITICAL")
			.containsEntry("title", "Đơn " + code(orderId) + " đã bị huỷ")
			.containsEntry("body",
					"Lý do: tiệm đã hết món. Khoản đã trả (nếu có) sẽ được hoàn, xem chi tiết trong đơn.");
		assertThat((String) notice.get("body")).as("no amount the customer cannot see").doesNotContainPattern("\\d");

		handleAgain(orderId, "notification.OrderCancelled");
		assertThat(notices(orderId)).isEqualTo(1);
	}

	@Test
	void theCancelReasonIsTheLabelTheCustomerReadsNeverTheCode() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);

		command(orderId, "cancel", "{\"reasonCode\": \"CUSTOMER_REQUEST\"}");
		drain(orderId);

		assertThat(onlyNotice(orderId)).containsEntry("type", "ORDER_CANCELLED")
			.containsEntry("body",
					"Lý do: theo yêu cầu của bạn. Khoản đã trả (nếu có) sẽ được hoàn, xem chi tiết trong đơn.");
	}

	@Test
	void theCustomersOwnCancelTellsNoOne() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		MockHttpServletResponse cancelled = perform(this.customer,
				post("/api/customer/v1/orders/" + orderId + "/cancel").contentType(MediaType.APPLICATION_JSON)
					.content("{\"reasonCode\": \"CHANGED_MIND\"}"));
		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);

		drain(orderId);

		assertThat(notices(orderId)).as("they see it on screen (§14.3)").isZero();
	}

	private void command(String orderId, String command, String body) throws Exception {
		MockHttpServletResponse response = perform(this.manager,
				post("/api/backoffice/v1/branches/" + this.branch + "/orders/" + orderId + "/" + command)
					.contentType(MediaType.APPLICATION_JSON)
					.content(body));
		assertThat(response.getStatus()).as(command + ": " + response.getContentAsString()).isEqualTo(200);
	}

	/** Drains until every event of the Order is dispatched (other tests may have left a backlog). */
	private void drain(String orderId) {
		for (int pass = 0; pass < 200; pass++) {
			this.relay.drain();
			if (count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
					+ " AND status <> 'DISPATCHED'", orderId) == 0) {
				return;
			}
		}
		throw new AssertionError("Events of Order " + orderId + " were not dispatched");
	}

	/** Sets the handler's deliveries of the Order back to due, and runs them: at-least-once delivery. */
	private void handleAgain(String orderId, String handler) {
		this.jdbc.sql("UPDATE evt_outbox_delivery SET status = 'PENDING', next_attempt_at = '2000-01-01'"
				+ " WHERE handler_name = ? AND event_id IN (SELECT id FROM evt_outbox_event"
				+ " WHERE aggregate_id = UUID_TO_BIN(?))")
			.params(handler, orderId)
			.update();
		int attempts = this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)")
			.param(orderId)
			.query(String.class)
			.list()
			.stream()
			.mapToInt(eventId -> this.relay.deliver(UUID.fromString(eventId)))
			.sum();
		assertThat(attempts).as("the handler really ran again").isPositive();
	}

	private Map<String, Object> onlyNotice(String orderId) throws Exception {
		List<Map<String, Object>> items = JsonPath.read(perform(this.customer, get("/api/customer/v1/notifications"))
			.getContentAsString(), "$.items[?(@.deepLink == '/orders/" + orderId + "')]");
		assertThat(items).hasSize(1);
		return items.get(0);
	}

	private List<String> types(String orderId) {
		return this.jdbc.sql("SELECT notification_type FROM ntf_notification WHERE source_type = 'ORDER'"
				+ " AND source_id = UUID_TO_BIN(?) ORDER BY notification_type")
			.param(orderId)
			.query(String.class)
			.list();
	}

	private long notices(String orderId) {
		return count("SELECT COUNT(*) FROM ntf_notification WHERE source_type = 'ORDER' AND source_id = UUID_TO_BIN(?)",
				orderId);
	}

	private String code(String orderId) {
		return this.jdbc.sql("SELECT order_code FROM ord_order WHERE id = UUID_TO_BIN(?)")
			.param(orderId)
			.query(String.class)
			.single();
	}

	private String pickupTime(String orderId) {
		return this.jdbc.sql("SELECT TIME_FORMAT(slot_start_time, '%H:%i') FROM ord_order WHERE id = UUID_TO_BIN(?)")
			.param(orderId)
			.query(String.class)
			.single();
	}

	private String paymentOf(String orderId) {
		return this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM pay_payment WHERE order_id = UUID_TO_BIN(?)")
			.param(orderId)
			.query(String.class)
			.single();
	}

}
