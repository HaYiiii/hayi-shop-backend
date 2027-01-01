package vn.hayi.shop.expense;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.MutableClock;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.identity.BackofficeAuth;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.identity.IdentityFixtures;
import vn.hayi.shop.platform.persistence.UuidBinary;

/** The month's money in and out (Expense §16B.6, Report §15.2 and §15.4, API 18 §2). */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class, IdentityFixtures.class })
class ExpenseSummaryTest {

	private static final String BACKOFFICE = "/api/backoffice/v1";

	private static final String EXPENSES = BACKOFFICE + "/expenses";

	@Autowired
	MockMvc mvc;

	@Autowired
	IdentityFixtures fixtures;

	@Autowired
	MutableClock clock;

	@Autowired
	JdbcClient jdbc;

	BackofficeAuth auth;

	Session admin;

	private static final AtomicInteger NEXT_YEAR = new AtomicInteger(2000);

	/** The database is shared between tests: a year of its own keeps other rows out of the totals. */
	YearMonth month;

	@BeforeEach
	void setUp() throws Exception {
		this.clock.reset();
		this.auth = new BackofficeAuth(this.mvc, this.clock);
		this.admin = this.fixtures.openSession(this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail()));
		this.month = YearMonth.of(NEXT_YEAR.getAndIncrement(), 6);
	}

	@Test
	void anEmptyMonthIsAllZeros() throws Exception {
		MockHttpServletResponse response = summary(this.admin, "month=" + this.month);

		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.month")).isEqualTo(this.month.toString());
		assertTotals(response, 0, 0, 0, 0, 0);
		assertThat(JsonPath.<List<Object>>read(response.getContentAsString(), "$.byCategory")).isEmpty();
	}

	@Test
	void moneyInIsWhatArrivedMinusCompletedRefundsByVietnamMonth() throws Exception {
		UUID branch = UUID.randomUUID();
		UUID payment = payment(branch);
		// 17:00 UTC on the last day of the previous month is 00:00 on the 1st in Vietnam.
		Instant start = this.month.atDay(1).atStartOfDay().minusHours(7).toInstant(java.time.ZoneOffset.UTC);
		Instant end = this.month.plusMonths(1).atDay(1).atStartOfDay().minusHours(7).toInstant(java.time.ZoneOffset.UTC);
		// What arrived counts, not what was asked.
		transaction(payment, "SUCCEEDED", 100_000, 90_000L, start);
		transaction(payment, "SUCCEEDED", 20_000, 20_000L, end.minusSeconds(1));
		transaction(payment, "SUCCEEDED", 5_000, 5_000L, start.minusSeconds(1));
		transaction(payment, "SUCCEEDED", 7_000, 7_000L, end);
		transaction(payment, "FAILED", 40_000, null, start);
		refund(payment, "COMPLETED", 30_000, start);
		refund(payment, "COMPLETED", 1_000, end);
		refund(payment, "APPROVED", 2_000, null);

		MockHttpServletResponse response = summary(this.admin, "month=" + this.month + "&branchId=" + branch);

		assertTotals(response, 110_000, 30_000, 80_000, 0, 80_000);
	}

	@Test
	void expensesAreActiveEntriesOfTheMonthByCategory() throws Exception {
		expense(this.month.atDay(1).toString(), "LABOR", 4_000, null);
		expense(this.month.atEndOfMonth().toString(), "LABOR", 1_000, null);
		expense(this.month.atDay(2).toString(), "INGREDIENT", 2_000, null);
		expense(this.month.atDay(1).minusDays(1).toString(), "LABOR", 100, null);
		expense(this.month.plusMonths(1).atDay(1).toString(), "LABOR", 200, null);
		voidExpense(expense(this.month.atDay(3).toString(), "SERVICE", 9_000, null));

		MockHttpServletResponse response = summary(this.admin, "month=" + this.month);

		String body = response.getContentAsString();
		assertTotals(response, 0, 0, 0, 7_000, -7_000);
		assertThat(JsonPath.<List<String>>read(body, "$.byCategory[*].category")).containsExactly("INGREDIENT",
				"LABOR");
		assertThat(JsonPath.<List<Integer>>read(body, "$.byCategory[*].amount")).containsExactly(2_000, 5_000);
	}

	@Test
	void aBranchCountsItsOwnMoneyAndNeverTheSharedCosts() throws Exception {
		String branch = branch();
		Instant inside = this.month.atDay(10).atStartOfDay().toInstant(java.time.ZoneOffset.UTC);
		UUID own = payment(UUID.fromString(branch));
		UUID other = payment(UUID.randomUUID());
		transaction(own, "SUCCEEDED", 50_000, 50_000L, inside);
		transaction(other, "SUCCEEDED", 8_000, 8_000L, inside);
		refund(own, "COMPLETED", 5_000, inside);
		refund(other, "COMPLETED", 700, inside);
		expense(this.month.atDay(4).toString(), "LABOR", 3_000, branch);
		expense(this.month.atDay(4).toString(), "LABOR", 6_000, null);

		assertTotals(summary(this.admin, "month=" + this.month + "&branchId=" + branch), 50_000, 5_000, 45_000, 3_000,
				42_000);
		assertTotals(summary(this.admin, "month=" + this.month), 58_000, 5_700, 52_300, 9_000, 43_300);
	}

	@Test
	void aMonthThatIsNotAMonthIsRefused() throws Exception {
		for (String query : List.of("", "month=2027-13", "month=2027-1", "month=2027-01-01", "month=abcd")) {
			assertThat(summary(this.admin, query).getStatus()).as(query).isEqualTo(400);
		}
	}

	@Test
	void onlyTheStoreWidePermissionSeesTheTotals() throws Exception {
		String branch = branch();
		UUID user = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(user, UUID.fromString(branch), "ADMIN");
		Session session = this.fixtures.openSession(user);

		assertThat(summary(session, "month=" + this.month).getStatus()).isEqualTo(403);
		assertThat(summary(session, "month=" + this.month + "&branchId=" + branch).getStatus()).isEqualTo(403);
	}

	private MockHttpServletResponse summary(Session session, String query) throws Exception {
		return this.auth.perform(get(EXPENSES + "/summary?" + query), session, false);
	}

	private static void assertTotals(MockHttpServletResponse response, int cashCollected, int refunded, int income,
			int expenseTotal, int net) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
		String body = response.getContentAsString();
		assertThat(JsonPath.<Integer>read(body, "$.cashCollected")).as("cashCollected").isEqualTo(cashCollected);
		assertThat(JsonPath.<Integer>read(body, "$.refunded")).as("refunded").isEqualTo(refunded);
		assertThat(JsonPath.<Integer>read(body, "$.income")).as("income").isEqualTo(income);
		assertThat(JsonPath.<Integer>read(body, "$.expenseTotal")).as("expenseTotal").isEqualTo(expenseTotal);
		assertThat(JsonPath.<Integer>read(body, "$.net")).as("net").isEqualTo(net);
	}

	private String expense(String paidOn, String category, long amount, String branchId) throws Exception {
		MockHttpServletResponse created = this.auth.perform(post(EXPENSES).contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"paidOn": "%s", "category": "%s", "amount": %d, "branchId": %s}
					""".formatted(paidOn, category, amount, (branchId != null) ? "\"" + branchId + "\"" : "null")),
				this.admin, true);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		return JsonPath.read(created.getContentAsString(), "$.expenseId");
	}

	private void voidExpense(String id) throws Exception {
		MockHttpServletResponse voided = this.auth.perform(post(EXPENSES + "/" + id + "/void")
			.header("If-Match", "\"v0\"")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"reason\": \"nhập nhầm\"}"), this.admin, true);
		assertThat(voided.getStatus()).as(voided.getContentAsString()).isEqualTo(200);
	}

	private String branch() throws Exception {
		MockHttpServletResponse created = this.auth.perform(post(BACKOFFICE + "/branches")
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"branchCode": "%s", "name": "HaYi Sổ chi", "address": {"line": "1 Lê Lợi", "province": "TP.HCM"}}
					""".formatted(("S-" + UUID.randomUUID().toString().substring(0, 8)).toUpperCase())), this.admin,
				true);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		return JsonPath.read(created.getContentAsString(), "$.branchId");
	}

	/** Payment rows are written directly: the summary only reads them, and needs instants in the past. */
	private UUID payment(UUID branchId) {
		UUID id = UUID.randomUUID();
		Timestamp now = Timestamp.from(this.clock.instant());
		this.jdbc.sql("""
				INSERT INTO pay_payment (id, order_id, branch_id, payer_customer_id, payment_method,
				  prepayment_requirement, payable_amount, settlement_status, created_at, updated_at)
				VALUES (?, ?, ?, ?, 'PAY_AT_STORE', 'NOT_REQUIRED', 1000000, 'PAID', ?, ?)""")
			.params(bytes(id), bytes(UUID.randomUUID()), bytes(branchId), bytes(UUID.randomUUID()), now, now)
			.update();
		return id;
	}

	private void transaction(UUID paymentId, String status, long amount, Long received, Instant verifiedAt) {
		UUID id = UUID.randomUUID();
		Timestamp now = Timestamp.from(this.clock.instant());
		this.jdbc.sql("""
				INSERT INTO pay_payment_transaction (id, payment_id, transaction_code, method, amount,
				  received_amount, status, verified_at, created_at, updated_at)
				VALUES (?, ?, ?, 'PAY_AT_STORE', ?, ?, ?, ?, ?, ?)""")
			.params(bytes(id), bytes(paymentId), "S" + id.toString().substring(0, 18), amount, received, status,
					Timestamp.from(verifiedAt), now, now)
			.update();
	}

	private void refund(UUID paymentId, String status, long amount, Instant completedAt) {
		UUID id = UUID.randomUUID();
		Timestamp now = Timestamp.from(this.clock.instant());
		this.jdbc.sql("""
				INSERT INTO pay_refund (id, payment_id, refund_code, amount, status, method, reason_code,
				  completed_at, created_at, updated_at)
				VALUES (?, ?, ?, ?, ?, 'CASH', 'CUSTOMER_REQUEST', ?, ?, ?)""")
			.params(bytes(id), bytes(paymentId), "R" + id.toString().substring(0, 18), amount, status,
					(completedAt != null) ? Timestamp.from(completedAt) : null, now, now)
			.update();
	}

	private static byte[] bytes(UUID id) {
		return UuidBinary.toBytes(id);
	}

}
