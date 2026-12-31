package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.customer.api.CustomerProfiles;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.notification.application.NotificationWriter;
import vn.hayi.shop.notification.application.NotificationWriter.NewNotification;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;
import vn.hayi.shop.shared.actor.Persona;

/**
 * The S10 tracer (BE #226, Notification §14.3, §14.7–14.9, API 15 §1, §4): an Order that becomes {@code READY} gives
 * its Customer one in-app notification, in the center and on their stream; the center on both surfaces shows only the
 * signed-in user's own notifications for that persona. Over the fixture of {@link CustomerOrderTestSupport}.
 */
class NotificationCenterTest extends CustomerOrderTestSupport {

	@Autowired
	NotificationWriter writer;

	@Autowired
	CustomerProfiles customers;

	@Test
	void anOrderThatBecomesReadyNotifiesItsCustomerOnceEvenWhenTheEventIsReplayed() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		Customer other = signIn("Minh");
		MvcResult stream = open(customerStream(this.customer));
		MvcResult otherStream = open(customerStream(other));
		Session manager = staffAt(this.branch, "MANAGER");
		command(manager, orderId, "confirm", "{}");
		command(manager, orderId, "start-preparing", "{}");
		drainStatusEvents(orderId);
		assertThat(readyNotices(orderId)).as("PREPARING is not worth a notification (§14.3)").isZero();
		// CONFIRMED has its own notice (BE #227): one notification, one signal before READY
		assertThat(notifications(orderId)).isEqualTo(1);

		command(manager, orderId, "mark-ready", "{\"override\": true, \"reason\": \"Đã pha xong\"}");
		drainStatusEvents(orderId);

		String list = perform(this.customer, get("/api/customer/v1/notifications")).getContentAsString();
		String code = (String) row("SELECT order_code FROM ord_order WHERE id = UUID_TO_BIN(?)", orderId)
			.get("order_code");
		assertThat(JsonPath.<List<Object>>read(list, "$.items")).hasSize(2);
		assertThat(JsonPath.<Map<String, Object>>read(list, "$.items[0]")).as("newest first")
			.containsEntry("type", "ORDER_READY")
			.containsEntry("priorityClass", "ACTIVE_ORDER_CRITICAL")
			.containsEntry("title", "Đơn " + code + " đã sẵn sàng")
			.containsEntry("body", "Mời bạn đến quầy nhận đồ tại HaYi test.")
			.containsEntry("deepLink", "/orders/" + orderId)
			.containsEntry("state", "UNREAD");
		assertThat(unread(this.customer)).isEqualTo(2);
		String notificationId = JsonPath.read(list, "$.items[0].notificationId");
		assertThat(row("SELECT COUNT(*) AS n, MIN(d.channel) AS channel, MIN(d.status) AS status,"
				+ " MIN(n.template_id IS NOT NULL) AS templated FROM ntf_notification n"
				+ " JOIN ntf_notification_delivery d ON d.notification_id = n.id WHERE n.id = UUID_TO_BIN(?)",
				notificationId))
			.containsEntry("n", 1L)
			.containsEntry("channel", "IN_APP")
			.containsEntry("status", "DELIVERED")
			.containsEntry("templated", 1L);
		String events = stream.getResponse().getContentAsString();
		assertThat(events).contains("event:notification.created", notificationId, "\"type\":\"ORDER_READY\"");
		assertThat(otherStream.getResponse().getContentAsString()).doesNotContain("notification.created");

		// the relay delivers at least once: the same event handled again creates nothing and signals nothing
		this.jdbc.sql("UPDATE evt_outbox_delivery SET status = 'PENDING', next_attempt_at = '2000-01-01'"
				+ " WHERE handler_name = 'notification.OrderReady' AND event_id IN (SELECT id FROM evt_outbox_event"
				+ " WHERE aggregate_id = UUID_TO_BIN(?) AND event_type = 'OrderStatusChanged')")
			.param(orderId)
			.update();
		int attempts = statusEventIds(orderId).stream()
			.mapToInt(eventId -> this.relay.deliver(UUID.fromString(eventId)))
			.sum();
		assertThat(attempts).as("the handler really ran again").isPositive();
		assertThat(readyNotices(orderId)).isEqualTo(1);
		assertThat(occurrences(stream.getResponse().getContentAsString(), "event:notification.created")).isEqualTo(2);
		assertThat(unread(this.customer)).isEqualTo(2);
	}

	@Test
	void anOrderAlreadyCompletedWhenItsReadyEventIsHandledNotifiesNoOne() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		Session manager = staffAt(this.branch, "MANAGER");
		command(manager, orderId, "confirm", "{}");
		command(manager, orderId, "start-preparing", "{}");
		command(manager, orderId, "mark-ready", "{\"override\": true, \"reason\": \"Đã pha xong\"}");
		command(manager, orderId, "complete", "{}");

		drainStatusEvents(orderId);

		assertThat(notifications(orderId)).as("a stale READY is suppressed (§14.9)").isZero();
		assertThat(unread(this.customer)).isZero();
	}

	@Test
	void theCustomerCenterShowsReadsAndArchivesOnlyTheCallersOwnCustomerNotifications() throws Exception {
		Customer other = signIn("Minh");
		UUID mine = notifyCustomer(this.customer, "A1");
		UUID second = notifyCustomer(this.customer, "A2");
		UUID theirs = notifyCustomer(other, "B1");
		UUID myStaffOne = notify(userOf(this.customer), Persona.STAFF, Channel.staffUser(userOf(this.customer)), "S1");

		assertThat(ids(perform(this.customer, get("/api/customer/v1/notifications")))).containsExactly(second, mine);
		assertThat(unread(this.customer)).isEqualTo(2);
		for (UUID notMine : List.of(theirs, myStaffOne)) {
			assertProblem(customerPost(this.customer, notMine + "/read"), 404, "NOTIFICATION_NOT_FOUND");
			assertProblem(customerPost(this.customer, notMine + "/archive"), 404, "NOTIFICATION_NOT_FOUND");
		}
		assertProblem(customerPost(this.customer, UUID.randomUUID() + "/read"), 404, "NOTIFICATION_NOT_FOUND");

		MockHttpServletResponse read = customerPost(this.customer, mine + "/read");
		assertThat(JsonPath.<String>read(read.getContentAsString(), "$.state")).isEqualTo("READ");
		assertThat(JsonPath.<String>read(customerPost(this.customer, mine + "/read").getContentAsString(), "$.state"))
			.as("again")
			.isEqualTo("READ");
		assertThat(unread(this.customer)).isEqualTo(1);
		assertThat(JsonPath.<String>read(customerPost(this.customer, mine + "/archive").getContentAsString(),
				"$.state"))
			.isEqualTo("ARCHIVED");
		assertThat(ids(perform(this.customer, get("/api/customer/v1/notifications")))).containsExactly(second);
		assertThat(ids(perform(this.customer, get("/api/customer/v1/notifications?state=ARCHIVED"))))
			.containsExactly(mine);
		assertThat(JsonPath.<String>read(customerPost(this.customer, mine + "/read").getContentAsString(), "$.state"))
			.as("an archived one stays archived")
			.isEqualTo("ARCHIVED");

		assertThat(customerPost(this.customer, "read-all").getStatus()).isEqualTo(204);
		assertThat(unread(this.customer)).isZero();
		assertThat(unread(other)).as("someone else's stay unread").isEqualTo(1);
		assertThat(row("SELECT user_state FROM ntf_notification WHERE id = UUID_TO_BIN(?)", myStaffOne.toString()))
			.as("the same person's Staff one is another persona")
			.containsEntry("user_state", "UNREAD");
	}

	@Test
	void theStaffCenterShowsOnlyTheCallersStaffNotificationsPageByPage() throws Exception {
		UUID staffUser = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(staffUser, this.branch, "STAFF");
		Session staff = this.fixtures.openSession(staffUser);
		Session colleague = staffAt(this.branch, "STAFF");
		UUID first = notify(staffUser, Persona.STAFF, Channel.staffUser(staffUser), "S1");
		UUID secondId = notify(staffUser, Persona.STAFF, Channel.staffUser(staffUser), "S2");
		UUID third = notify(staffUser, Persona.STAFF, Channel.staffUser(staffUser), "S3");
		UUID asCustomer = notify(staffUser, Persona.CUSTOMER, Channel.customer(UUID.randomUUID()), "C1");

		MockHttpServletResponse page1 = perform(staff, get("/api/backoffice/v1/notifications?limit=2"));
		assertThat(ids(page1)).containsExactly(third, secondId);
		String cursor = JsonPath.read(page1.getContentAsString(), "$.page.nextCursor");
		MockHttpServletResponse page2 = perform(staff, get("/api/backoffice/v1/notifications?limit=2&cursor=" + cursor));
		assertThat(ids(page2)).containsExactly(first);
		assertThat(JsonPath.<Object>read(page2.getContentAsString(), "$.page.nextCursor")).isNull();
		assertProblem(perform(staff, get("/api/backoffice/v1/notifications?cursor=bm9wZQ")), 400, "VALIDATION_FAILED");
		String farFuture = java.util.Base64.getUrlEncoder()
			.withoutPadding()
			.encodeToString(("n1|+100000-01-01T00:00:00Z|" + UUID.randomUUID())
				.getBytes(java.nio.charset.StandardCharsets.UTF_8));
		assertProblem(perform(staff, get("/api/backoffice/v1/notifications?cursor=" + farFuture)), 400,
				"VALIDATION_FAILED");
		assertThat(ids(perform(colleague, get("/api/backoffice/v1/notifications")))).isEmpty();

		assertProblem(staffPost(staff, asCustomer + "/read"), 404, "NOTIFICATION_NOT_FOUND");
		assertProblem(staffPost(colleague, first + "/archive"), 404, "NOTIFICATION_NOT_FOUND");
		assertThat(JsonPath.<String>read(staffPost(staff, first + "/read").getContentAsString(), "$.state"))
			.isEqualTo("READ");
		assertThat(JsonPath.<Number>read(perform(staff, get("/api/backoffice/v1/notifications/unread-count"))
			.getContentAsString(), "$.count")
			.longValue()).isEqualTo(2);
		assertThat(staffPost(staff, "read-all").getStatus()).isEqualTo(204);
		assertThat(JsonPath.<Number>read(perform(staff, get("/api/backoffice/v1/notifications/unread-count"))
			.getContentAsString(), "$.count")
			.longValue()).isZero();
		assertThat(JsonPath.<String>read(staffPost(staff, third + "/archive").getContentAsString(), "$.state"))
			.isEqualTo("ARCHIVED");
	}

	@Test
	void aStaffNotificationReachesOnlyThatUsersBranchStreamsAndAResumeGetsWhatItMissed() throws Exception {
		UUID staffUser = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(staffUser, this.branch, "MANAGER");
		Session staff = this.fixtures.openSession(staffUser);
		Session colleague = staffAt(this.branch, "MANAGER");
		MvcResult mine = open(branchStream(staff, null));
		MvcResult theirs = open(branchStream(colleague, null));

		UUID first = notify(staffUser, Persona.STAFF, Channel.staffUser(staffUser), "S1");

		assertThat(mine.getResponse().getContentAsString()).contains("event:notification.created", first.toString());
		assertThat(theirs.getResponse().getContentAsString()).doesNotContain("notification.created");

		UUID second = notify(staffUser, Persona.STAFF, Channel.staffUser(staffUser), "S2");
		String resumed = open(branchStream(staff, first.toString())).getResponse().getContentAsString();
		assertThat(resumed).contains(second.toString()).doesNotContain("id:" + first);
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	private UUID userOf(Customer customer) {
		return this.customers.userIdOf(customer.customerId()).orElseThrow();
	}

	private UUID notifyCustomer(Customer customer, String code) {
		return notify(userOf(customer), Persona.CUSTOMER, Channel.customer(customer.customerId()), code);
	}

	/** An ORDER_READY-typed notification with a unique key (only that template is seeded, Decision BM1). */
	private UUID notify(UUID userId, Persona persona, Channel signal, String code) {
		UUID source = UUID.randomUUID();
		return this.writer
			.notify(new NewNotification("ORDER_READY", "ACTIVE_ORDER_CRITICAL", userId, persona, signal, this.branch,
					"ORDER", source, "TEST|" + source + "|" + userId, Map.of("orderCode", code, "branchName", "X"),
					null))
			.orElseThrow();
	}

	private static List<UUID> ids(MockHttpServletResponse response) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
		return JsonPath.<List<String>>read(response.getContentAsString(), "$.items[*].notificationId")
			.stream()
			.map(UUID::fromString)
			.toList();
	}

	private long unread(Customer customer) throws Exception {
		MockHttpServletResponse count = perform(customer, get("/api/customer/v1/notifications/unread-count"));
		assertThat(count.getStatus()).as(count.getContentAsString()).isEqualTo(200);
		return JsonPath.<Number>read(count.getContentAsString(), "$.count").longValue();
	}

	private MockHttpServletResponse customerPost(Customer customer, String path) throws Exception {
		return perform(customer, post("/api/customer/v1/notifications/" + path));
	}

	private MockHttpServletResponse staffPost(Session staff, String path) throws Exception {
		return perform(staff, post("/api/backoffice/v1/notifications/" + path));
	}

	private void command(Session staff, String orderId, String command, String body) throws Exception {
		MockHttpServletResponse response = perform(staff,
				post("/api/backoffice/v1/branches/" + this.branch + "/orders/" + orderId + "/" + command)
					.contentType(MediaType.APPLICATION_JSON)
					.content(body));
		assertThat(response.getStatus()).as(command + ": " + response.getContentAsString()).isEqualTo(200);
	}

	private long readyNotices(String orderId) {
		return count("SELECT COUNT(*) FROM ntf_notification WHERE notification_type = 'ORDER_READY'"
				+ " AND source_id = UUID_TO_BIN(?)", orderId);
	}

	private long notifications(String orderId) {
		return count("SELECT COUNT(*) FROM ntf_notification WHERE source_type = 'ORDER' AND source_id = UUID_TO_BIN(?)",
				orderId);
	}

	private List<String> statusEventIds(String orderId) {
		return this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'OrderStatusChanged' ORDER BY occurred_at, id")
			.param(orderId)
			.query(String.class)
			.list();
	}

	/** Drains until every status event of the Order is dispatched (other tests may have left a backlog). */
	private void drainStatusEvents(String orderId) {
		for (int pass = 0; pass < 200; pass++) {
			this.relay.drain();
			if (count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
					+ " AND event_type = 'OrderStatusChanged' AND status <> 'DISPATCHED'", orderId) == 0) {
				return;
			}
		}
		throw new AssertionError("Status events of Order " + orderId + " were not dispatched");
	}

	private static int occurrences(String text, String part) {
		return (int) Pattern.compile(Pattern.quote(part)).matcher(text).results().count();
	}

	private MockHttpServletRequestBuilder customerStream(Customer customer) {
		return get("/api/customer/v1/events").accept(MediaType.TEXT_EVENT_STREAM)
			.cookie(new Cookie("hy_c_at", customer.access()));
	}

	private MockHttpServletRequestBuilder branchStream(Session staff, String lastEventId) {
		var request = get("/api/backoffice/v1/branches/" + this.branch + "/events").accept(MediaType.TEXT_EVENT_STREAM)
			.cookie(new Cookie("hy_b_at", staff.access()));
		return (lastEventId != null) ? request.header("Last-Event-ID", lastEventId) : request;
	}

	private MvcResult open(MockHttpServletRequestBuilder request) throws Exception {
		return this.mvc.perform(request).andExpect(request().asyncStarted()).andReturn();
	}

}
