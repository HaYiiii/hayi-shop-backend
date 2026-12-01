package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.branch.application.BranchHoursService;
import vn.hayi.shop.branch.application.BranchService;
import vn.hayi.shop.branch.application.NewBranch;
import vn.hayi.shop.branch.application.WeeklyIntervalRequest;
import vn.hayi.shop.cart.api.CheckoutForOrders;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.Availability;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.ResolvedLine;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.ResolvedOption;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.ResolvedSelections;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver.SelectionRequest;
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
 * Create Order of a PICKUP order paid at the store (BE #123, API 03 §3, AGGREGATE-MAP T1, Decision BA). Real Branch,
 * slot calendar, slot counter, Order, Payment and outbox on MySQL; the Catalog resolver is a fake behind its
 * {@code api} port (its own behaviour is tested in Catalog). The Branch opens every day 07–21 with a PICKUP window
 * 09–10 (30-minute slots), cancel cutoff 60 minutes; the order is for tomorrow 09:30.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class }) // the context of CustomerCartTest
class CreateOrderTest {

	static final ActorContext OWNER = ActorContext.staff(UUID.randomUUID(), null);

	private static final AtomicInteger NEXT = new AtomicInteger();

	private static final LocalDate DAY = LocalDate.now(BranchTime.DEFAULT_ZONE).plusDays(1);

	@Autowired
	MockMvc mvc;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	PasswordEncoder passwordEncoder;

	@Autowired
	BranchService branches;

	@Autowired
	BranchHoursService hours;

	@Autowired
	FulfillmentConfigService configs;

	@Autowired
	PickupScheduleService schedules;

	@MockitoBean
	CatalogSelectionResolver resolver;

	@Autowired
	CheckoutForOrders checkoutForOrders;

	final Map<UUID, Long> prices = new ConcurrentHashMap<>();

	UUID latte;

	UUID variant;

	UUID milkGroup;

	UUID oatMilk;

	UUID branch;

	Customer customer;

	@BeforeEach
	void setUp() throws Exception {
		this.latte = UuidV7.generate();
		this.variant = UuidV7.generate();
		this.milkGroup = UuidV7.generate();
		this.oatMilk = UuidV7.generate();
		this.prices.put(this.latte, 60000L);
		when(this.resolver.resolve(any(), anyList(), any()))
			.thenAnswer(call -> new ResolvedSelections(
					call.<List<SelectionRequest>>getArgument(1).stream().map(this::resolve).toList(), "fp"));
		this.branch = branchWithPickup(null);
		this.customer = signIn("Ngọc Hà");
	}

	@Test
	void anOrderIsPendingWithItsPaymentOutboxEventAndTheCartConverted() throws Exception {
		add(this.customer, this.branch, 2);
		String preview = preview(this.customer, this.branch);

		MockHttpServletResponse created = create(this.customer, order(this.branch, preview, null), UUID.randomUUID());

		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		String body = created.getContentAsString();
		String orderId = JsonPath.read(body, "$.orderId");
		assertThat(created.getHeader("Location")).isEqualTo("/api/customer/v1/orders/" + orderId);
		assertThat(JsonPath.<String>read(body, "$.orderCode")).matches("HY\\d{6}[0-9A-HJKMNP-TV-Z]{5}");
		assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("PENDING");
		assertThat(JsonPath.<Integer>read(body, "$.grandTotal")).isEqualTo(140000);
		assertThat(JsonPath.<String>read(body, "$.payment.method")).isEqualTo("PAY_AT_STORE");
		assertThat(JsonPath.<String>read(body, "$.payment.settlementStatus")).isEqualTo("UNPAID");
		assertThat(JsonPath.<Integer>read(body, "$.payment.requiredPrepaymentAmount")).isZero();
		assertThat(body).contains("\"paymentDueAt\":null", "\"nextAction\":null");

		Map<String, Object> order = row("SELECT status, grand_total, recipient_name, recipient_phone, slot_start_time,"
				+ " CAST(slot_end_time AS CHAR) AS slot_end, self_cancel_deadline, requested_start_at, capacity_claim_id"
				+ " FROM ord_order WHERE id = UUID_TO_BIN(?)", orderId);
		assertThat(order).containsEntry("status", "PENDING").containsEntry("grand_total", 140000L)
			.containsEntry("recipient_name", "Ngọc Hà").containsEntry("recipient_phone", this.customer.phone())
			.containsEntry("slot_end", "10:00:00");
		Instant slotStart = ZonedDateTime.of(DAY, LocalTime.of(9, 30), BranchTime.DEFAULT_ZONE).toInstant();
		assertThat(((java.time.LocalDateTime) order.get("self_cancel_deadline")).toInstant(java.time.ZoneOffset.UTC))
			.as("slot start − 60 min (Decision BA1)")
			.isEqualTo(slotStart.minusSeconds(3600));
		Map<String, Object> item = row("SELECT line_no, product_name_snapshot, variant_name_snapshot, quantity,"
				+ " unit_base_price, unit_options_price, unit_price, gross_line_total FROM ord_order_item"
				+ " WHERE order_id = UUID_TO_BIN(?)", orderId);
		assertThat(item).containsEntry("product_name_snapshot", "Matcha Latte").containsEntry("quantity", 2)
			.containsEntry("unit_base_price", 60000L).containsEntry("unit_options_price", 10000L)
			.containsEntry("unit_price", 70000L).containsEntry("gross_line_total", 140000L);
		assertThat(count("SELECT COUNT(*) FROM ord_order_item_option o JOIN ord_order_item i ON i.id = o.order_item_id"
				+ " WHERE i.order_id = UUID_TO_BIN(?) AND o.option_item_name_snapshot = 'Sữa yến mạch'", orderId))
			.isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM ord_order_status_history WHERE order_id = UUID_TO_BIN(?)"
				+ " AND to_status = 'PENDING' AND command = 'CreateOrder'", orderId)).isEqualTo(1);
		assertThat(row("SELECT payment_method, settlement_status, payable_amount, required_prepayment_amount"
				+ " FROM pay_payment WHERE order_id = UUID_TO_BIN(?)", orderId))
			.containsEntry("payment_method", "PAY_AT_STORE").containsEntry("settlement_status", "UNPAID")
			.containsEntry("payable_amount", 140000L).containsEntry("required_prepayment_amount", 0L);
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'OrderCreated' AND status = 'PENDING'", orderId)).isEqualTo(1);
		assertThat(row("SELECT used_orders, used_items FROM ful_slot_capacity WHERE branch_id = UUID_TO_BIN(?)"
				+ " AND slot_date = ? AND slot_start_time = '09:30:00'", this.branch.toString(), DAY))
			.containsEntry("used_orders", 1).containsEntry("used_items", 2);
		assertThat(count("SELECT COUNT(*) FROM ful_capacity_claim WHERE order_id = UUID_TO_BIN(?)"
				+ " AND status = 'ACTIVE' AND id = ?", orderId, order.get("capacity_claim_id"))).isEqualTo(1);
		assertThat(row("SELECT status, BIN_TO_UUID(converted_order_id) AS converted FROM crt_cart"
				+ " WHERE customer_id = (SELECT customer_id FROM ord_order WHERE id = UUID_TO_BIN(?))", orderId))
			.containsEntry("status", "CONVERTED").containsEntry("converted", orderId);
		assertThat(cartItems(this.customer, this.branch)).as("no ACTIVE Cart any more").isZero();
	}

	@Test
	void theSameIdempotencyKeyTwiceMakesOneOrderAndReplaysTheFirstAnswer() throws Exception {
		add(this.customer, this.branch, 1);
		String json = order(this.branch, preview(this.customer, this.branch), null);
		UUID key = UUID.randomUUID();

		MockHttpServletResponse first = create(this.customer, json, key);
		MockHttpServletResponse second = create(this.customer, json, key);

		assertThat(first.getStatus()).as(first.getContentAsString()).isEqualTo(201);
		assertThat(second.getStatus()).as(second.getContentAsString()).isEqualTo(201);
		assertThat(second.getHeader("Idempotent-Replayed")).isEqualTo("true");
		assertThat(second.getContentAsString()).isEqualTo(first.getContentAsString());
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE customer_id = UUID_TO_BIN(?)",
				this.customer.customerId().toString())).isEqualTo(1);
	}

	@Test
	void aPriceRaisedAfterThePreviewNeedsAcknowledgingAndLeavesTheCartUnchanged() throws Exception {
		add(this.customer, this.branch, 1);
		String before = preview(this.customer, this.branch);
		this.prices.put(this.latte, 65000L);

		MockHttpServletResponse refused = create(this.customer, order(this.branch, before, null), UUID.randomUUID());

		assertProblem(refused, 422, "PRICING_ACK_REQUIRED");
		String fingerprint = JsonPath.read(refused.getContentAsString(), "$.pricing.fingerprint");
		assertThat(JsonPath.<String>read(refused.getContentAsString(), "$.pricing.pricingResult"))
			.isEqualTo("REQUIRES_ACKNOWLEDGMENT");
		assertThat(JsonPath.<List<String>>read(refused.getContentAsString(), "$.pricing.issues[*].code"))
			.containsExactly("PRICE_INCREASED");
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE customer_id = UUID_TO_BIN(?)",
				this.customer.customerId().toString())).isZero();
		assertThat(cartItems(this.customer, this.branch)).as("the Cart is unchanged").isEqualTo(1);
		assertThat(usedOrders()).as("no slot kept").isZero();

		MockHttpServletResponse agreed = create(this.customer, order(this.branch, before, fingerprint),
				UUID.randomUUID());
		assertThat(agreed.getStatus()).as(agreed.getContentAsString()).isEqualTo(201);
		assertThat(JsonPath.<Integer>read(agreed.getContentAsString(), "$.grandTotal")).isEqualTo(75000);
	}

	@Test
	void twoCustomersRacingForTheLastPlaceGetOneOrderAndOneSlotFull() throws Exception {
		UUID small = branchWithPickup(1);
		Customer other = signIn("Minh");
		add(this.customer, small, 1);
		add(other, small, 1);
		String mine = order(small, preview(this.customer, small), null);
		String theirs = order(small, preview(other, small), null);
		CountDownLatch start = new CountDownLatch(1);

		CompletableFuture<MockHttpServletResponse> one = CompletableFuture.supplyAsync(() -> {
			await(start);
			return createUnchecked(this.customer, mine);
		});
		CompletableFuture<MockHttpServletResponse> two = CompletableFuture.supplyAsync(() -> {
			await(start);
			return createUnchecked(other, theirs);
		});
		start.countDown();
		List<MockHttpServletResponse> responses = new ArrayList<>(
				List.of(one.get(30, TimeUnit.SECONDS), two.get(30, TimeUnit.SECONDS)));

		assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsExactlyInAnyOrder(201, 422);
		MockHttpServletResponse loser = responses.stream().filter(response -> response.getStatus() == 422)
			.findFirst().orElseThrow();
		assertThat(JsonPath.<String>read(loser.getContentAsString(), "$.code")).isEqualTo("SLOT_FULL");
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE branch_id = UUID_TO_BIN(?)", small.toString()))
			.isEqualTo(1);
		assertThat(count("SELECT used_orders FROM ful_slot_capacity WHERE branch_id = UUID_TO_BIN(?)"
				+ " AND slot_date = ? AND slot_start_time = '09:30:00'", small.toString(), DAY)).isEqualTo(1);
	}

	/** Review of PR #131: one Cart sent twice at once with two keys is placed once; the other sees CART_CHANGED. */
	@Test
	void oneCartPlacedTwiceAtOnceWithTwoKeysMakesOneOrder() throws Exception {
		for (int round = 0; round < 3; round++) {
			add(this.customer, this.branch, 1);
			String json = order(this.branch, preview(this.customer, this.branch), null);
			CountDownLatch start = new CountDownLatch(1);
			CompletableFuture<MockHttpServletResponse> one = CompletableFuture.supplyAsync(() -> {
				await(start);
				return createUnchecked(this.customer, json);
			});
			CompletableFuture<MockHttpServletResponse> two = CompletableFuture.supplyAsync(() -> {
				await(start);
				return createUnchecked(this.customer, json);
			});
			start.countDown();
			List<MockHttpServletResponse> responses = List.of(one.get(30, TimeUnit.SECONDS),
					two.get(30, TimeUnit.SECONDS));

			assertThat(responses).as("round %d", round)
				.extracting(MockHttpServletResponse::getStatus)
				.containsExactlyInAnyOrder(201, 409);
			MockHttpServletResponse loser = responses.stream().filter(response -> response.getStatus() == 409)
				.findFirst().orElseThrow();
			assertThat(JsonPath.<String>read(loser.getContentAsString(), "$.code")).isEqualTo("CART_CHANGED");
			assertThat(count("SELECT COUNT(*) FROM ord_order WHERE customer_id = UUID_TO_BIN(?)",
					this.customer.customerId().toString())).as("round %d", round).isEqualTo(round + 1);
		}
	}

	@Test
	void convertingACartTwiceChangesNothingTheSecondTime() throws Exception {
		add(this.customer, this.branch, 1);
		String orderId = JsonPath.read(create(this.customer, order(this.branch, preview(this.customer, this.branch),
				null), UUID.randomUUID()).getContentAsString(), "$.orderId");
		Map<String, Object> converted = row("SELECT id, version FROM crt_cart WHERE converted_order_id = UUID_TO_BIN(?)",
				orderId);

		this.checkoutForOrders.convert(UuidBinary.fromBytes((byte[]) converted.get("id")), UUID.randomUUID());

		assertThat(row("SELECT BIN_TO_UUID(converted_order_id) AS converted, version, status FROM crt_cart WHERE id = ?",
				converted.get("id")))
			.containsEntry("converted", orderId)
			.containsEntry("version", converted.get("version"))
			.containsEntry("status", "CONVERTED");
	}

	@Test
	void withoutAKeyOrWithAStaleCartOrABlockedCheckoutNoOrderIsMade() throws Exception {
		add(this.customer, this.branch, 1);
		String preview = preview(this.customer, this.branch);
		String json = order(this.branch, preview, null);

		assertProblem(create(this.customer, json, null), 428, "IDEMPOTENCY_KEY_REQUIRED");
		add(this.customer, this.branch, 1);
		assertProblem(create(this.customer, json, UUID.randomUUID()), 409, "CART_CHANGED");
		String fresh = preview(this.customer, this.branch);
		MockHttpServletResponse qr = create(this.customer,
				order(this.branch, fresh, null).replace("}}", "}, \"paymentMethod\": \"MANUAL_QR_TRANSFER\"}"),
				UUID.randomUUID());
		assertProblem(qr, 422, "CHECKOUT_BLOCKED");
		assertThat(JsonPath.<List<String>>read(qr.getContentAsString(), "$.issues[*].code"))
			.containsExactly("PAYMENT_METHOD_NOT_AVAILABLE");
		MockHttpServletResponse coupon = create(this.customer,
				order(this.branch, fresh, null).replace("}}", "}, \"couponCode\": \"HAYI10\"}"), UUID.randomUUID());
		assertProblem(coupon, 400, "VALIDATION_FAILED");
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE customer_id = UUID_TO_BIN(?)",
				this.customer.customerId().toString())).isZero();
		assertThat(usedOrders()).isZero();
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	record Customer(UUID customerId, String phone, String access, String csrf) {
	}

	private ResolvedLine resolve(SelectionRequest line) {
		long price = this.prices.get(line.productId());
		long unit = price + 10000;
		return new ResolvedLine(line.ref(), true, line.productId(), line.variantId(), List.of(this.oatMilk), unit,
				unit * line.quantity(), Availability.AVAILABLE, Availability.AVAILABLE, Map.of(), List.of(),
				"Matcha Latte", "L",
				List.of(new ResolvedOption(this.oatMilk, this.milkGroup, "Sữa", "Sữa yến mạch", 10000)));
	}

	private UUID branchWithPickup(Integer maxOrders) {
		UUID id = this.branches.create(new NewBranch("O-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(),
				"HaYi test", "1 Lê Lợi", null, null, "TP.HCM", null, null, null, null), OWNER, null, null)
			.branchId();
		List<WeeklyIntervalRequest> week = new ArrayList<>();
		List<ScheduleWindowInput> windows = new ArrayList<>();
		for (int day = 1; day <= 7; day++) {
			week.add(new WeeklyIntervalRequest(day, LocalTime.of(7, 0), LocalTime.of(21, 0)));
			windows.add(new ScheduleWindowInput(day, LocalTime.of(9, 0), LocalTime.of(10, 0), null, null));
		}
		this.hours.replaceWeekly(id, week, new ExpectedVersion(0), OWNER, null, null);
		this.branches.activate(id, null, OWNER, null, null);
		this.configs.replace(id, "PICKUP",
				new FulfillmentRules(true, false, 7, 30, 180, 30, null, 60, maxOrders, null, null),
				new ExpectedVersion(0), OWNER, null, null);
		this.schedules.replaceWeekly(id, "PICKUP", windows, new ExpectedVersion(1), OWNER, null, null);
		return id;
	}

	private void add(Customer customer, UUID branchId, int quantity) throws Exception {
		MockHttpServletResponse added = perform(customer,
				post("/api/customer/v1/branches/" + branchId + "/cart/items").contentType(MediaType.APPLICATION_JSON)
					.content("{\"productId\": \"%s\", \"variantId\": \"%s\", \"optionItemIds\": [\"%s\"], \"quantity\": %d}"
						.formatted(this.latte, this.variant, this.oatMilk, quantity)));
		assertThat(added.getStatus()).as(added.getContentAsString()).isEqualTo(200);
	}

	/** Items in the Customer's {@code ACTIVE} Cart at the Branch (0 when there is none). */
	private int cartItems(Customer customer, UUID branchId) throws Exception {
		MockHttpServletResponse cart = perform(customer, get("/api/customer/v1/branches/" + branchId + "/cart"));
		assertThat(cart.getStatus()).as(cart.getContentAsString()).isEqualTo(200);
		return JsonPath.<List<Object>>read(cart.getContentAsString(), "$.items").size();
	}

	private String preview(Customer customer, UUID branchId) throws Exception {
		MockHttpServletResponse preview = perform(customer,
				post("/api/customer/v1/branches/" + branchId + "/checkout/preview")
					.contentType(MediaType.APPLICATION_JSON)
					.content(fulfillment()));
		assertThat(preview.getStatus()).as(preview.getContentAsString()).isEqualTo(200);
		return preview.getContentAsString();
	}

	private static String fulfillment() {
		return "{\"fulfillment\": {\"type\": \"PICKUP\", \"timing\": \"SCHEDULED\", \"requestedDate\": \"%s\", \"slotStart\": \"09:30\"}}"
			.formatted(DAY);
	}

	/** The order body of a preview: same branch, cart version and fulfillment. */
	private static String order(UUID branchId, String preview, String acknowledged) {
		long version = JsonPath.<Number>read(preview, "$.cartVersion").longValue();
		return ("{\"branchId\": \"%s\", \"cartVersion\": %d, \"acknowledgedFingerprint\": %s, \"fulfillment\": "
				+ "{\"type\": \"PICKUP\", \"timing\": \"SCHEDULED\", \"requestedDate\": \"%s\", \"slotStart\": \"09:30\"}}")
			.formatted(branchId, version, (acknowledged != null) ? "\"" + acknowledged + "\"" : "null", DAY);
	}

	private MockHttpServletResponse create(Customer customer, String json, UUID key) throws Exception {
		MockHttpServletRequestBuilder request = post("/api/customer/v1/orders").contentType(MediaType.APPLICATION_JSON)
			.content(json);
		if (key != null) {
			request = request.header("Idempotency-Key", key.toString());
		}
		return perform(customer, request);
	}

	private MockHttpServletResponse createUnchecked(Customer customer, String json) {
		try {
			return create(customer, json, UUID.randomUUID());
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private long usedOrders() {
		return count("SELECT COALESCE(SUM(used_orders), 0) FROM ful_slot_capacity WHERE branch_id = UUID_TO_BIN(?)",
				this.branch.toString());
	}

	private Map<String, Object> row(String sql, Object... params) {
		return this.jdbc.sql(sql).params(params).query().singleRow();
	}

	private long count(String sql, Object... params) {
		return this.jdbc.sql(sql).params(params).query(Long.class).single();
	}

	private MockHttpServletResponse perform(Customer customer, MockHttpServletRequestBuilder request)
			throws Exception {
		return this.mvc
			.perform(request.header("X-CSRF-Token", customer.csrf())
				.cookie(new Cookie("hy_c_at", customer.access()), new Cookie("hy_c_csrf", customer.csrf())))
			.andReturn()
			.getResponse();
	}

	private static void assertProblem(MockHttpServletResponse response, int status, String code) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.code")).isEqualTo(code);
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	private Customer signIn(String displayName) throws Exception {
		String national = "03" + String.format("%08d", (Instant.now().toEpochMilli() * 10 + NEXT.getAndIncrement())
				% 100_000_000L);
		String phone = "+84" + national.substring(1);
		UUID userId = UuidV7.generate();
		UUID customerId = UuidV7.generate();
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
				VALUES (?, ?, ?, ?, ?, 0)
				""").params(UuidBinary.toBytes(customerId), UuidBinary.toBytes(userId), displayName, now, now)
			.update();
		MockHttpServletResponse login = this.mvc.perform(post("/api/customer/v1/auth/login")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"phone\": \"%s\", \"password\": \"ca phe sua da\"}".formatted(national)))
			.andReturn()
			.getResponse();
		assertThat(login.getStatus()).as(login.getContentAsString()).isEqualTo(200);
		return new Customer(customerId, phone, login.getCookie("hy_c_at").getValue(),
				login.getCookie("hy_c_csrf").getValue());
	}

}
