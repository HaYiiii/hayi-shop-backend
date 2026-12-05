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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.BeforeEach;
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
import vn.hayi.shop.MutableClock;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.StatementCounterConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.branch.application.BranchHoursService;
import vn.hayi.shop.branch.application.BranchService;
import vn.hayi.shop.branch.application.NewBranch;
import vn.hayi.shop.branch.application.WeeklyIntervalRequest;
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
import vn.hayi.shop.identity.BackofficeAuth;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.identity.IdentityFixtures;
import vn.hayi.shop.platform.outbox.OutboxRelay;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * Signed-in Customers placing PICKUP orders over HTTP, for the Order tests. Real Branch, slot calendar, slot counter,
 * Order, Payment and outbox on MySQL; the Catalog resolver is a fake behind its {@code api} port (its own behaviour is
 * tested in Catalog). Each Branch opens every day 07–21 with a PICKUP window 09–10 (30-minute slots), cancel cutoff
 * 60 minutes; orders are for tomorrow 09:30. Staff sign in through {@link IdentityFixtures}. One Spring context for
 * every Order test class.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class, IdentityFixtures.class,
		StatementCounterConfiguration.class })
abstract class CustomerOrderTestSupport {

	@Autowired
	IdentityFixtures fixtures;

	@Autowired
	MutableClock clock;

	/** A staff member with {@code role} at {@code branchId} and a live Backoffice session. */
	Session staffAt(UUID branchId, String role) {
		UUID userId = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(userId, branchId, role);
		return this.fixtures.openSession(userId);
	}

	/** A store-wide ADMIN with a live Backoffice session. */
	Session storeAdmin() {
		return this.fixtures.openSession(this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail()));
	}

	MockHttpServletResponse perform(Session staff, MockHttpServletRequestBuilder request) throws Exception {
		return new BackofficeAuth(this.mvc, this.clock).perform(request, staff, true);
	}

	static final ActorContext OWNER = ActorContext.staff(UUID.randomUUID(), null);

	static final LocalDate DAY = LocalDate.now(BranchTime.DEFAULT_ZONE).plusDays(1);

	private static final AtomicInteger NEXT = new AtomicInteger();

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

	final Map<UUID, Long> prices = new ConcurrentHashMap<>();

	UUID latte;

	UUID variant;

	UUID milkGroup;

	UUID oatMilk;

	UUID branch;

	Customer customer;

	@BeforeEach
	void setUpCustomerAndBranch() throws Exception {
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

	record Customer(UUID customerId, String phone, String access, String csrf) {
	}

	/** Adds {@code quantity} lattes and places the Cart; returns the new {@code orderId}. */
	String placeOrder(Customer customer, UUID branchId, int quantity) throws Exception {
		add(customer, branchId, quantity);
		MockHttpServletResponse created = create(customer, order(branchId, preview(customer, branchId), null),
				UUID.randomUUID());
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		String orderId = JsonPath.read(created.getContentAsString(), "$.orderId");
		convertCart(orderId);
		return orderId;
	}

	@Autowired
	OutboxRelay relay;

	/**
	 * Delivers the Order's {@code OrderCreated} now, as the relay would: its Cart becomes {@code CONVERTED} (Decision
	 * BA4, BE #149). The scheduled relay is off in tests.
	 */
	void convertCart(String orderId) {
		this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'OrderCreated'")
			.param(orderId)
			.query(String.class)
			.list()
			.forEach(eventId -> this.relay.deliver(UUID.fromString(eventId)));
	}

	private ResolvedLine resolve(SelectionRequest line) {
		long price = this.prices.get(line.productId());
		long unit = price + 10000;
		return new ResolvedLine(line.ref(), true, line.productId(), line.variantId(), List.of(this.oatMilk), unit,
				unit * line.quantity(), Availability.AVAILABLE, Availability.AVAILABLE, Map.of(), List.of(),
				"Matcha Latte", "L",
				List.of(new ResolvedOption(this.oatMilk, this.milkGroup, "Sữa", "Sữa yến mạch", 10000)));
	}

	UUID branchWithPickup(Integer maxOrders) {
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

	void add(Customer customer, UUID branchId, int quantity) throws Exception {
		MockHttpServletResponse added = perform(customer,
				post("/api/customer/v1/branches/" + branchId + "/cart/items").contentType(MediaType.APPLICATION_JSON)
					.content("{\"productId\": \"%s\", \"variantId\": \"%s\", \"optionItemIds\": [\"%s\"], \"quantity\": %d}"
						.formatted(this.latte, this.variant, this.oatMilk, quantity)));
		assertThat(added.getStatus()).as(added.getContentAsString()).isEqualTo(200);
	}

	/** Items in the Customer's {@code ACTIVE} Cart at the Branch (0 when there is none). */
	int cartItems(Customer customer, UUID branchId) throws Exception {
		MockHttpServletResponse cart = perform(customer, get("/api/customer/v1/branches/" + branchId + "/cart"));
		assertThat(cart.getStatus()).as(cart.getContentAsString()).isEqualTo(200);
		return JsonPath.<List<Object>>read(cart.getContentAsString(), "$.items").size();
	}

	String preview(Customer customer, UUID branchId) throws Exception {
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
	static String order(UUID branchId, String preview, String acknowledged) {
		long version = JsonPath.<Number>read(preview, "$.cartVersion").longValue();
		return ("{\"branchId\": \"%s\", \"cartVersion\": %d, \"acknowledgedFingerprint\": %s, \"fulfillment\": "
				+ "{\"type\": \"PICKUP\", \"timing\": \"SCHEDULED\", \"requestedDate\": \"%s\", \"slotStart\": \"09:30\"}}")
			.formatted(branchId, version, (acknowledged != null) ? "\"" + acknowledged + "\"" : "null", DAY);
	}

	MockHttpServletResponse create(Customer customer, String json, UUID key) throws Exception {
		MockHttpServletRequestBuilder request = post("/api/customer/v1/orders").contentType(MediaType.APPLICATION_JSON)
			.content(json);
		if (key != null) {
			request = request.header("Idempotency-Key", key.toString());
		}
		return perform(customer, request);
	}

	Map<String, Object> row(String sql, Object... params) {
		return this.jdbc.sql(sql).params(params).query().singleRow();
	}

	long count(String sql, Object... params) {
		return this.jdbc.sql(sql).params(params).query(Long.class).single();
	}

	MockHttpServletResponse perform(Customer customer, MockHttpServletRequestBuilder request) throws Exception {
		return this.mvc
			.perform(request.header("X-CSRF-Token", customer.csrf())
				.cookie(new Cookie("hy_c_at", customer.access()), new Cookie("hy_c_csrf", customer.csrf())))
			.andReturn()
			.getResponse();
	}

	static void assertProblem(MockHttpServletResponse response, int status, String code) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.code")).isEqualTo(code);
	}

	Customer signIn(String displayName) throws Exception {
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
