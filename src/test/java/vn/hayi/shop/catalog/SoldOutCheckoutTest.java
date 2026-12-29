package vn.hayi.shop.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.branch.application.BranchHoursService;
import vn.hayi.shop.branch.application.WeeklyIntervalRequest;
import vn.hayi.shop.catalog.application.SoldOutReopenService;
import vn.hayi.shop.fulfillment.application.FulfillmentConfigService;
import vn.hayi.shop.fulfillment.application.FulfillmentRules;
import vn.hayi.shop.fulfillment.application.PickupScheduleService;
import vn.hayi.shop.fulfillment.application.ScheduleWindowInput;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * End to end with the real Catalog: an item in a Customer's Cart is sold out until a time, checkout reports it
 * (Decision AJ2), the reopen job ends the stop and checkout passes again (API 08 §3, API 03 §2, BE #217).
 */
class SoldOutCheckoutTest extends BranchMenuTestSupport {

	private static final ActorContext OWNER = ActorContext.staff(UUID.randomUUID(), null);

	private static final AtomicInteger NEXT = new AtomicInteger();

	@Autowired
	PasswordEncoder passwordEncoder;

	@Autowired
	BranchHoursService hours;

	@Autowired
	FulfillmentConfigService configs;

	@Autowired
	PickupScheduleService schedules;

	@Autowired
	SoldOutReopenService reopen;

	@AfterEach
	void resetClock() {
		this.clock.reset();
	}

	@Test
	void aCartItemSoldOutUntilATimeBlocksOnlyPickupsBeforeItEnds() throws Exception {
		pickupEveryDay();
		Product latte = product(category(null), 45000);
		list(latte.id());
		String[] customer = signIn();
		add(customer, latte);
		LocalDate tomorrow = LocalDate.ofInstant(this.clock.instant(), BranchTime.DEFAULT_ZONE).plusDays(1);
		assertThat(JsonPath.<String>read(preview(customer, tomorrow, "09:00"), "$.pricingResult")).isEqualTo("VALID");

		// sold out until tomorrow 09:30 Branch time (Decision BN1, BE #232)
		soldOutAction(this.admin, "SOLD_OUT_UNTIL", "{\"type\": \"PRODUCT\", \"id\": \"" + latte.id() + "\"}", null,
				BranchTime.toInstant(tomorrow, LocalTime.of(9, 30), BranchTime.DEFAULT_ZONE));

		String blocked = preview(customer, tomorrow, "09:00");
		assertThat(JsonPath.<String>read(blocked, "$.pricingResult")).isEqualTo("BLOCKED");
		assertThat(JsonPath.<List<String>>read(blocked, "$.lines[0].issues[*].code")).contains("PRODUCT_SOLD_OUT");
		for (String[] pickup : List.of(new String[] { tomorrow.toString(), "09:30" },
				new String[] { tomorrow.plusDays(1).toString(), "09:00" })) {
			String passes = preview(customer, LocalDate.parse(pickup[0]), pickup[1]);
			assertThat(JsonPath.<String>read(passes, "$.pricingResult")).as(String.join(" ", pickup) + ": " + passes)
				.isEqualTo("VALID");
		}
	}

	@Test
	void aCartItemSoldOutUntilATimeBlocksCheckoutUntilTheJobReopensIt() throws Exception {
		pickupEveryDay();
		Product latte = product(category(null), 45000);
		list(latte.id());
		String[] customer = signIn();
		add(customer, latte);
		LocalDate tomorrow = LocalDate.ofInstant(this.clock.instant(), BranchTime.DEFAULT_ZONE).plusDays(1);

		soldOutAction(this.admin, "SOLD_OUT_UNTIL", "{\"type\": \"PRODUCT\", \"id\": \"" + latte.id() + "\"}", null,
				this.clock.instant().plus(Duration.ofMinutes(2)));

		// the Cart without a pickup time is checked now, before the end: blocked
		String blocked = cartNow(customer);
		assertThat(JsonPath.<List<String>>read(blocked, "$.items[0].issues[*].code")).contains("PRODUCT_SOLD_OUT");
		assertThat(JsonPath.<String>read(preview(customer, tomorrow, "09:00"), "$.pricingResult"))
			.as("tomorrow is after the end (BN1)")
			.isEqualTo("VALID");

		this.clock.advance(Duration.ofMinutes(3)); // short: the sessions' access tokens stay valid
		this.reopen.run();

		String passes = cartNow(customer);
		assertThat(JsonPath.<List<String>>read(passes, "$.items[0].issues[*].code")).as(passes)
			.doesNotContain("PRODUCT_SOLD_OUT");
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	private void soldOutAction(vn.hayi.shop.identity.BackofficeAuth.Session staff, String action, String target,
			String reason, Instant until) throws Exception {
		MockHttpServletResponse response = postSoldOutAction(staff, action, target, reason, until);
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
	}

	/** Open 07:00–21:00 and PICKUP with a 09:00–10:00 window every day. */
	private void pickupEveryDay() {
		UUID id = UUID.fromString(this.branch);
		List<WeeklyIntervalRequest> week = new ArrayList<>();
		List<ScheduleWindowInput> windows = new ArrayList<>();
		for (int day = 1; day <= 7; day++) {
			week.add(new WeeklyIntervalRequest(day, LocalTime.of(7, 0), LocalTime.of(21, 0)));
			windows.add(new ScheduleWindowInput(day, LocalTime.of(9, 0), LocalTime.of(10, 0), null, null));
		}
		this.hours.replaceWeekly(id, week, new ExpectedVersion(0), OWNER, null, null);
		this.configs.replace(id, "PICKUP",
				new FulfillmentRules(true, false, 7, 30, 180, 30, null, 60, null, null, null), new ExpectedVersion(0),
				OWNER, null, null);
		this.schedules.replaceWeekly(id, "PICKUP", windows, new ExpectedVersion(1), OWNER, null, null);
	}

	private void add(String[] customer, Product product) throws Exception {
		MockHttpServletResponse added = perform(customer,
				post("/api/customer/v1/branches/" + this.branch + "/cart/items").contentType(MediaType.APPLICATION_JSON)
					.content("{\"productId\": \"%s\", \"variantId\": \"%s\", \"optionItemIds\": [], \"quantity\": 1}"
						.formatted(product.id(), product.variants().getFirst())));
		assertThat(added.getStatus()).as(added.getContentAsString()).isEqualTo(200);
	}

	/** Checkout preview for a scheduled pickup on {@code day} at {@code slotStart} (Branch time). */
	private String preview(String[] customer, LocalDate day, String slotStart) throws Exception {
		return preview(customer, ("{\"fulfillment\": {\"type\": \"PICKUP\", \"timing\": \"SCHEDULED\","
				+ " \"requestedDate\": \"%s\", \"slotStart\": \"%s\"}}").formatted(day, slotStart));
	}

	/** The Cart without {@code at}: its items are checked now. */
	private String cartNow(String[] customer) throws Exception {
		MockHttpServletResponse cart = perform(customer,
				org.springframework.test.web.servlet.request.MockMvcRequestBuilders
					.get("/api/customer/v1/branches/" + this.branch + "/cart"));
		assertThat(cart.getStatus()).as(cart.getContentAsString()).isEqualTo(200);
		return cart.getContentAsString();
	}

	private String preview(String[] customer, String body) throws Exception {
		MockHttpServletResponse preview = perform(customer,
				post("/api/customer/v1/branches/" + this.branch + "/checkout/preview")
					.contentType(MediaType.APPLICATION_JSON)
					.content(body));
		assertThat(preview.getStatus()).as(preview.getContentAsString()).isEqualTo(200);
		return preview.getContentAsString();
	}

	private MockHttpServletResponse perform(String[] customer, MockHttpServletRequestBuilder request)
			throws Exception {
		return this.mvc
			.perform(request.header("X-CSRF-Token", customer[1])
				.cookie(new Cookie("hy_c_at", customer[0]), new Cookie("hy_c_csrf", customer[1])))
			.andReturn()
			.getResponse();
	}

	/** A signed-in Customer: {@code [access token, CSRF token]}. */
	private String[] signIn() throws Exception {
		String national = "03" + String.format("%08d", (Instant.now().toEpochMilli() * 10 + NEXT.getAndIncrement())
				% 100_000_000L);
		String phone = "+84" + national.substring(1);
		UUID userId = UuidV7.generate();
		Instant now = Instant.now();
		this.jdbc.sql("INSERT INTO iam_user (id, status, created_at, updated_at) VALUES (?, 'ACTIVE', ?, ?)")
			.params(UuidBinary.toBytes(userId), now, now)
			.update();
		this.jdbc.sql("""
				INSERT INTO iam_login_identifier (id, user_id, identifier_type, normalized_value, verified_at, created_at,
				  updated_at)
				VALUES (?, ?, 'PHONE', ?, ?, ?, ?)
				""").params(UuidBinary.toBytes(UuidV7.generate()), UuidBinary.toBytes(userId), phone, now, now, now)
			.update();
		this.jdbc.sql("""
				INSERT INTO iam_user_credential (user_id, password_hash, must_change_password, password_changed_at, updated_at)
				VALUES (?, ?, 0, ?, ?)
				""").params(UuidBinary.toBytes(userId), this.passwordEncoder.encode("ca phe sua da"), now, now).update();
		this.jdbc.sql("""
				INSERT INTO cus_customer_profile (id, user_id, display_name, created_at, updated_at, version)
				VALUES (?, ?, 'Ngọc Hà', ?, ?, 0)
				""").params(UuidBinary.toBytes(UuidV7.generate()), UuidBinary.toBytes(userId), now, now).update();
		MockHttpServletResponse login = this.mvc.perform(post("/api/customer/v1/auth/login")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"phone\": \"%s\", \"password\": \"ca phe sua da\"}".formatted(national)))
			.andReturn()
			.getResponse();
		assertThat(login.getStatus()).as(login.getContentAsString()).isEqualTo(200);
		return new String[] { login.getCookie("hy_c_at").getValue(), login.getCookie("hy_c_csrf").getValue() };
	}

}
