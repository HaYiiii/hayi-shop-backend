package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MvcResult;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.customer.api.CustomerProfiles;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.notification.application.NotificationWriter;
import vn.hayi.shop.notification.application.NotificationWriter.NewNotification;
import vn.hayi.shop.notification.application.QuietHoursRelease;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;
import vn.hayi.shop.shared.actor.Persona;

/**
 * Notification settings and quiet hours (BE #228; API 15 §2, Notification §14.5, §14.6), over the fixture of
 * {@link CustomerOrderTestSupport}: the defaults, saving under {@code If-Match}, mandatory categories that cannot be
 * turned off, a category turned off creating nothing, and quiet hours holding non-critical notifications until the
 * release job lets them out, while critical ones never wait. A {@code TEST_DIGEST} template stands for a non-critical
 * type of the {@code DIGEST} category.
 */
class NotificationSettingsTest extends CustomerOrderTestSupport {

	private static final String SETTINGS = "/api/customer/v1/me/notification-settings";

	private static final ZoneId HCM = ZoneId.of("Asia/Ho_Chi_Minh");

	@Autowired
	NotificationWriter writer;

	@Autowired
	QuietHoursRelease release;

	@Autowired
	CustomerProfiles customers;

	@BeforeEach
	void seedADigestTemplate() {
		this.jdbc.sql("""
				INSERT IGNORE INTO ntf_notification_template (id, notification_type, channel, locale, version_no,
				  subject_template, body_template, status, created_at)
				VALUES (UUID_TO_BIN(UUID()), 'TEST_DIGEST', 'IN_APP', 'vi-VN', 1, 'Tóm tắt {{code}}', 'Nội dung',
				  'ACTIVE', UTC_TIMESTAMP(6))""").update();
	}

	@AfterEach
	void realTime() {
		this.clock.reset();
	}

	@Test
	void aUserWhoNeverSavedGetsEveryCategoryOnAndNoQuietHoursAtVersionZero() throws Exception {
		MockHttpServletResponse response = perform(this.customer, get(SETTINGS));

		assertThat(response.getStatus()).isEqualTo(200);
		assertThat(response.getHeader("ETag")).isEqualTo("\"v0\"");
		String body = response.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.locale")).isEqualTo("vi-VN");
		assertThat(JsonPath.<Object>read(body, "$.quietHours")).isNull();
		assertThat(JsonPath.<List<Map<String, Object>>>read(body, "$.preferences")).containsExactly(
				preference("ORDER_UPDATES", true, true), preference("PAYMENT", true, true),
				preference("DIGEST", true, false), preference("PROMOTION", true, false));
	}

	@Test
	void savingNeedsTheCurrentVersionAndAddsOne() throws Exception {
		String change = settings("{\"start\": \"22:00\", \"end\": \"07:00\"}", "PROMOTION", false);

		assertThat(perform(this.customer, put(SETTINGS).contentType(MediaType.APPLICATION_JSON).content(change))
			.getStatus()).as("If-Match is required").isEqualTo(428);
		MockHttpServletResponse saved = save(this.customer, "\"v0\"", change);
		assertThat(saved.getStatus()).as(saved.getContentAsString()).isEqualTo(200);
		assertThat(saved.getHeader("ETag")).isEqualTo("\"v1\"");
		assertThat(save(this.customer, "\"v0\"", change).getStatus()).as("stale").isEqualTo(412);

		String body = perform(this.customer, get(SETTINGS)).getContentAsString();
		assertThat(JsonPath.<Map<String, Object>>read(body, "$.quietHours"))
			.isEqualTo(Map.of("start", "22:00", "end", "07:00"));
		assertThat(JsonPath.<List<Map<String, Object>>>read(body, "$.preferences"))
			.contains(preference("PROMOTION", false, false), preference("DIGEST", true, false));

		MockHttpServletResponse cleared = save(this.customer, "\"v1\"", settings("null", "PROMOTION", true));
		assertThat(cleared.getHeader("ETag")).isEqualTo("\"v2\"");
		assertThat(JsonPath.<Object>read(cleared.getContentAsString(), "$.quietHours")).isNull();
	}

	@Test
	void twoFirstSavesAtOnceGiveOneSaveAndOneVersionConflictNeverAServerError() throws Exception {
		List<Customer> users = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			users.add(signIn("Song song " + i));
		}
		String change = settings("{\"start\": \"22:00\", \"end\": \"07:00\"}", "PROMOTION", false);
		try (ExecutorService pool = Executors.newFixedThreadPool(16)) {
			CountDownLatch go = new CountDownLatch(1);
			List<Future<Integer>> results = new ArrayList<>();
			for (Customer user : users) {
				for (int twice = 0; twice < 2; twice++) {
					results.add(pool.submit(() -> {
						go.await();
						return save(user, "\"v0\"", change).getStatus();
					}));
				}
			}
			go.countDown();
			for (int i = 0; i < users.size(); i++) {
				List<Integer> pair = List.of(results.get(2 * i).get(), results.get(2 * i + 1).get());
				assertThat(pair).as("user " + i).containsExactlyInAnyOrder(200, 412);
			}
		}
		for (Customer user : users) {
			assertThat(perform(user, get(SETTINGS)).getHeader("ETag")).isEqualTo("\"v1\"");
		}
	}

	@Test
	void aNullPreferenceIsRefusedNamingIt() throws Exception {
		MockHttpServletResponse refused = save(this.customer, "\"v0\"",
				"{\"locale\": \"vi-VN\", \"quietHours\": null, \"preferences\": [null]}");

		assertThat(refused.getStatus()).as(refused.getContentAsString()).isEqualTo(400);
		assertThat(JsonPath.<List<String>>read(refused.getContentAsString(), "$.errors[*].field"))
			.containsExactly("preferences[0]");
	}

	@Test
	void leavingOutQuietHoursMeansNone() throws Exception {
		save(this.customer, "\"v0\"", settings("{\"start\": \"22:00\", \"end\": \"07:00\"}", "DIGEST", true));

		MockHttpServletResponse saved = save(this.customer, "\"v1\"", "{\"locale\": \"vi-VN\", \"preferences\": []}");

		assertThat(saved.getStatus()).as(saved.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<Object>read(saved.getContentAsString(), "$.quietHours")).as("a full replace").isNull();
	}

	@Test
	void aMandatoryCategoryCannotBeTurnedOffAndNothingIsSaved() throws Exception {
		MockHttpServletResponse refused = save(this.customer, "\"v0\"", settings("null", "ORDER_UPDATES", false));

		assertThat(refused.getStatus()).isEqualTo(422);
		assertThat(JsonPath.<String>read(refused.getContentAsString(), "$.code"))
			.isEqualTo("NOTIFICATION_PREFERENCE_MANDATORY");
		assertThat(perform(this.customer, get(SETTINGS)).getHeader("ETag")).isEqualTo("\"v0\"");
	}

	@Test
	void quietHoursThatStartWhenTheyEndOrAreMalformedAreRefused() throws Exception {
		assertThat(save(this.customer, "\"v0\"", settings("{\"start\": \"22:00\", \"end\": \"22:00\"}", "DIGEST", true))
			.getStatus()).isEqualTo(400);
		assertThat(save(this.customer, "\"v0\"", settings("{\"start\": \"24:00\", \"end\": \"07:00\"}", "DIGEST", true))
			.getStatus()).isEqualTo(400);
	}

	@Test
	void aCategoryTurnedOffCreatesNothingButCriticalNoticesStillCome() throws Exception {
		save(this.customer, "\"v0\"", settings("null", "DIGEST", false));

		assertThat(notify("TEST_DIGEST", "STANDARD")).as("DIGEST is off").isEmpty();
		assertThat(notify("ORDER_READY", "ACTIVE_ORDER_CRITICAL")).isPresent();
		assertThat(unread()).isEqualTo(1);
	}

	@Test
	void quietHoursHoldANonCriticalNoticeUntilTheyEndWhileACriticalOneComesAtOnce() throws Exception {
		// quiet hours around now, ending in a minute or two: the session stays valid across the wait
		this.clock.freeze();
		LocalTime now = LocalDateTime.ofInstant(this.clock.instant(), HCM).toLocalTime();
		LocalTime end = now.plusMinutes(2).truncatedTo(ChronoUnit.MINUTES);
		save(this.customer, "\"v0\"", settings("{\"start\": \"" + hhmm(now.minusHours(1)) + "\", \"end\": \""
				+ hhmm(end) + "\"}", "DIGEST", true));
		MvcResult stream = this.mvc.perform(get("/api/customer/v1/events").accept(MediaType.TEXT_EVENT_STREAM)
			.cookie(new Cookie("hy_c_at", this.customer.access()))).andExpect(request().asyncStarted()).andReturn();

		UUID held = notify("TEST_DIGEST", "STANDARD").orElseThrow();
		UUID urgent = notify("ORDER_READY", "ACTIVE_ORDER_CRITICAL").orElseThrow();

		assertThat(listed()).containsExactly(urgent.toString());
		assertThat(unread()).isEqualTo(1);
		assertThat(perform(this.customer, get("/api/customer/v1/notifications")).getContentAsString())
			.doesNotContain(held.toString());
		assertThat(stream.getResponse().getContentAsString()).contains(urgent.toString()).doesNotContain(held.toString());
		assertThat(this.release.run()).as("quiet hours not over").isZero();

		Duration wait = Duration.between(now, end);
		this.clock.advance((wait.isNegative() ? wait.plusDays(1) : wait).plusSeconds(1)); // end may be past midnight
		assertThat(this.release.run()).isEqualTo(1);
		assertThat(this.release.run()).as("once").isZero();

		assertThat(listed()).containsExactlyInAnyOrder(urgent.toString(), held.toString());
		assertThat(unread()).isEqualTo(2);
		assertThat(stream.getResponse().getContentAsString()).contains(held.toString());
		assertThat(row("SELECT status, attempt_count FROM ntf_notification_delivery"
				+ " WHERE notification_id = UUID_TO_BIN(?)", held.toString()))
			.containsEntry("status", "DELIVERED")
			.containsEntry("attempt_count", 1);
	}

	@Test
	void staffSaveTheirOwnSettingsOnTheBackoffice() throws Exception {
		Session staff = staffAt(this.branch, "STAFF");
		String path = "/api/backoffice/v1/me/notification-settings";

		MockHttpServletResponse saved = perform(staff, put(path).header("If-Match", "\"v0\"")
			.contentType(MediaType.APPLICATION_JSON)
			.content(settings("{\"start\": \"23:00\", \"end\": \"06:00\"}", "DIGEST", false)));

		assertThat(saved.getStatus()).as(saved.getContentAsString()).isEqualTo(200);
		MockHttpServletResponse read = perform(staff, get(path));
		assertThat(read.getHeader("ETag")).isEqualTo("\"v1\"");
		assertThat(JsonPath.<List<Map<String, Object>>>read(read.getContentAsString(), "$.preferences"))
			.contains(preference("DIGEST", false, false));
		assertThat(perform(this.customer, get(SETTINGS)).getHeader("ETag")).as("the Customer's own are apart")
			.isEqualTo("\"v0\"");
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	private static String hhmm(LocalTime time) {
		return time.format(DateTimeFormatter.ofPattern("HH:mm"));
	}

	private static String settings(String quietHours, String category, boolean enabled) {
		return "{\"locale\": \"vi-VN\", \"quietHours\": " + quietHours + ", \"preferences\": [{\"category\": \""
				+ category + "\", \"channel\": \"IN_APP\", \"enabled\": " + enabled + "}]}";
	}

	private MockHttpServletResponse save(Customer customer, String ifMatch, String body) throws Exception {
		return perform(customer, put(SETTINGS).header("If-Match", ifMatch)
			.contentType(MediaType.APPLICATION_JSON)
			.content(body));
	}

	private static Map<String, Object> preference(String category, boolean enabled, boolean mandatory) {
		return Map.of("category", category, "channel", "IN_APP", "enabled", enabled, "mandatory", mandatory);
	}

	private Optional<UUID> notify(String type, String priorityClass) {
		UUID user = this.customers.userIdOf(this.customer.customerId()).orElseThrow();
		UUID source = UUID.randomUUID();
		return this.writer.notify(new NewNotification(type, priorityClass, user, Persona.CUSTOMER,
				Channel.customer(this.customer.customerId()), this.branch, "TEST", source, "TEST|" + source,
				Map.of("orderCode", "T1", "branchName", "X", "code", "T1"), null));
	}

	private List<String> listed() throws Exception {
		return JsonPath.read(perform(this.customer, get("/api/customer/v1/notifications")).getContentAsString(),
				"$.items[*].notificationId");
	}

	private int unread() throws Exception {
		return JsonPath.read(perform(this.customer, get("/api/customer/v1/notifications/unread-count"))
			.getContentAsString(), "$.count");
	}

}
