package vn.hayi.shop.expense;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.junit.jupiter.api.AfterEach;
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
import vn.hayi.shop.shared.time.BranchTime;

/** Owner/Admin record what the shop paid and read it back (Expense §16B, API 18, Decisions BO, BP). */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class, IdentityFixtures.class })
class BackofficeExpenseTest {

	static final String BACKOFFICE = "/api/backoffice/v1";

	static final String EXPENSES = BACKOFFICE + "/expenses";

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

	@BeforeEach
	void setUp() throws Exception {
		this.clock.reset();
		this.auth = new BackofficeAuth(this.mvc, this.clock);
		this.admin = this.fixtures.openSession(this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail()));
	}

	/** The clock is shared by the Spring context: a test that freezes it must not leave it frozen. */
	@AfterEach
	void resetClock() {
		this.clock.reset();
	}

	@Test
	void createsAManualExpenseAndReadsItBackWithAudit() throws Exception {
		MockHttpServletResponse created = create(this.admin, null, """
				{"paidOn": "%s", "category": "SUPPLIES", "amount": 450000, "branchId": null,
				 "vendorName": "Cửa hàng bao bì A", "note": "500 ly + ống hút", "receiptObjectId": null}
				""".formatted(today()));

		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		assertThat(created.getHeader("ETag")).isEqualTo("\"v0\"");
		String id = JsonPath.read(created.getContentAsString(), "$.expenseId");
		assertThat(created.getHeader("Location")).endsWith("/expenses/" + id);

		MockHttpServletResponse fetched = fetch(this.admin, id);
		assertThat(fetched.getStatus()).as(fetched.getContentAsString()).isEqualTo(200);
		assertThat(fetched.getHeader("ETag")).isEqualTo("\"v0\"");
		String body = fetched.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.paidOn")).isEqualTo(today().toString());
		assertThat(JsonPath.<String>read(body, "$.category")).isEqualTo("SUPPLIES");
		assertThat(JsonPath.<Integer>read(body, "$.amount")).isEqualTo(450000);
		assertThat(JsonPath.<Object>read(body, "$.branchId")).isNull();
		assertThat(JsonPath.<String>read(body, "$.vendorName")).isEqualTo("Cửa hàng bao bì A");
		assertThat(JsonPath.<String>read(body, "$.note")).isEqualTo("500 ly + ống hút");
		assertThat(JsonPath.<String>read(body, "$.source")).isEqualTo("MANUAL");
		assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("ACTIVE");
		assertThat(audits(id)).isEqualTo(1);
		// The stored calendar date is the one sent: no time zone shifts it on the way in.
		assertThat(this.jdbc.sql("SELECT DATE_FORMAT(paid_on, '%Y-%m-%d') FROM exp_expense_entry WHERE id = ?")
			.param(UuidBinary.toBytes(UUID.fromString(id)))
			.query(String.class)
			.single()).isEqualTo(today().toString());
	}

	@Test
	void theSameIdempotencyKeyCreatesOneEntry() throws Exception {
		String key = UUID.randomUUID().toString();
		String json = expense(today(), "OTHER", 1000, null);

		MockHttpServletResponse first = create(this.admin, key, json);
		MockHttpServletResponse again = create(this.admin, key, json);

		assertThat(again.getStatus()).as(again.getContentAsString()).isEqualTo(201);
		assertThat(again.getHeader("Idempotent-Replayed")).isEqualTo("true");
		String id = JsonPath.read(first.getContentAsString(), "$.expenseId");
		assertThat(JsonPath.<String>read(again.getContentAsString(), "$.expenseId")).isEqualTo(id);
		assertThat(audits(id)).isEqualTo(1);
		assertProblem(create(this.admin, key, expense(today(), "OTHER", 2000, null)), 409, "IDEMPOTENCY_KEY_REUSED");
	}

	@Test
	void refusesAnAmountThatIsNotPositive() throws Exception {
		assertProblem(create(this.admin, null, expense(today(), "OTHER", 0, null)), 422, "EXPENSE_AMOUNT_INVALID");
		assertProblem(create(this.admin, null, expense(today(), "OTHER", -1, null)), 422, "EXPENSE_AMOUNT_INVALID");
	}

	@Test
	void refusesAPaidOnAfterTodayInVietnam() throws Exception {
		// 18:00 UTC is already the next day in Vietnam: a UTC "today" would refuse the date Staff call today.
		this.clock.freezeAt(LocalDate.now(ZoneOffset.UTC).minusDays(1).atTime(18, 0).toInstant(ZoneOffset.UTC));
		this.admin = this.fixtures.openSession(this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail()));
		assertThat(today()).isEqualTo(LocalDate.ofInstant(this.clock.instant(), ZoneOffset.UTC).plusDays(1));

		MockHttpServletResponse refused = create(this.admin, null, expense(today().plusDays(1), "OTHER", 1000, null));

		assertProblem(refused, 400, "VALIDATION_FAILED");
		assertThat(JsonPath.<String>read(refused.getContentAsString(), "$.errors[0].field")).isEqualTo("paidOn");
		assertThat(JsonPath.<String>read(refused.getContentAsString(), "$.errors[0].code"))
			.isEqualTo("MUST_NOT_BE_FUTURE");
		assertThat(create(this.admin, null, expense(today(), "OTHER", 1000, null)).getStatus()).isEqualTo(201);
	}

	@Test
	void unknownExpenseBranchAndReceiptAreRefused() throws Exception {
		assertProblem(fetch(this.admin, UUID.randomUUID().toString()), 404, "EXPENSE_NOT_FOUND");
		assertProblem(create(this.admin, null, expense(today(), "OTHER", 1000, UUID.randomUUID().toString())), 404,
				"BRANCH_NOT_FOUND");
		assertProblem(create(this.admin, null, """
				{"paidOn": "%s", "category": "OTHER", "amount": 1000, "receiptObjectId": "%s"}
				""".formatted(today(), UUID.randomUUID())), 404, "EXPENSE_RECEIPT_NOT_FOUND");
	}

	@Test
	void listsNewestFirstAndFiltersByEachField() throws Exception {
		String branch = branch();
		// The database is shared between tests: a year of its own keeps the unfiltered-by-branch rows apart.
		int year = ThreadLocalRandom.current().nextInt(1000, 2000);
		String older = id(create(this.admin, null, expense(LocalDate.of(year, 1, 5), "LABOR", 1000, branch)));
		String newer = id(create(this.admin, null, expense(LocalDate.of(year, 2, 5), "SERVICE", 2000, branch)));
		String shared = id(create(this.admin, null, expense(LocalDate.of(year, 3, 5), "LABOR", 3000, null)));
		String voided = id(create(this.admin, null, expense(LocalDate.of(year, 1, 20), "LABOR", 4000, branch)));
		this.jdbc.sql("UPDATE exp_expense_entry SET status = 'VOIDED' WHERE id = ?")
			.param(UuidBinary.toBytes(UUID.fromString(voided)))
			.update();
		String range = "from=%d-01-01&to=%d-12-31".formatted(year, year);

		assertThat(list(range)).containsExactly(shared, newer, voided, older);
		assertThat(list("from=%d-01-20&to=%d-02-05".formatted(year, year))).containsExactly(newer, voided);
		assertThat(list(range + "&category=LABOR")).containsExactly(shared, voided, older);
		assertThat(list(range + "&branchId=" + branch)).containsExactly(newer, voided, older);
		assertThat(list(range + "&status=ACTIVE")).containsExactly(shared, newer, older);
		assertThat(list(range + "&status=VOIDED")).containsExactly(voided);

		MockHttpServletResponse paged = this.auth.perform(get(EXPENSES + "?" + range + "&page=1&size=3"), this.admin,
				false);
		assertThat(JsonPath.<List<String>>read(paged.getContentAsString(), "$.items[*].expenseId"))
			.containsExactly(older);
		assertThat(JsonPath.<Integer>read(paged.getContentAsString(), "$.page.totalItems")).isEqualTo(4);
	}

	@Test
	void onlyAStoreWidePermissionOpensTheLedger() throws Exception {
		String branch = branch();
		String id = id(create(this.admin, null, expense(today(), "LABOR", 1000, branch)));

		for (String role : List.of("ADMIN", "MANAGER")) {
			UUID user = this.fixtures.branchStaff();
			this.fixtures.assignToBranch(user, UUID.fromString(branch), role);
			Session session = this.fixtures.openSession(user);

			assertProblem(this.auth.perform(get(EXPENSES), session, false), 403, "PERMISSION_DENIED");
			assertProblem(this.auth.perform(get(EXPENSES + "?branchId=" + branch), session, false), 403,
					"PERMISSION_DENIED");
			assertProblem(fetch(session, id), 403, "PERMISSION_DENIED");
			assertProblem(create(session, null, expense(today(), "LABOR", 1000, branch)), 403, "PERMISSION_DENIED");
		}
	}

	@Test
	void aDateTheDatabaseCannotHoldIsRefused() throws Exception {
		assertInvalid(create(this.admin, null, """
				{"paidOn": "-0001-01-01", "category": "OTHER", "amount": 1000}
				"""), "paidOn", "OUT_OF_RANGE");
		assertInvalid(this.auth.perform(get(EXPENSES + "?from=-0001-01-01"), this.admin, false), "from",
				"OUT_OF_RANGE");
		assertInvalid(this.auth.perform(get(EXPENSES + "?to=0999-12-31"), this.admin, false), "to", "OUT_OF_RANGE");
	}

	@Test
	void anEditChangesWhatWasSentAndAuditsBeforeAndAfter() throws Exception {
		String branch = branch();
		String id = id(create(this.admin, null, """
				{"paidOn": "%s", "category": "OTHER", "amount": 1000, "vendorName": "A", "note": "ghi chú"}
				""".formatted(today())));

		MockHttpServletResponse edited = edit(id, "\"v0\"", """
				{"amount": 2000, "category": "SUPPLIES", "paidOn": "%s", "branchId": "%s", "note": null}
				""".formatted(today().minusDays(1), branch));

		assertThat(edited.getStatus()).as(edited.getContentAsString()).isEqualTo(200);
		assertThat(edited.getHeader("ETag")).isEqualTo("\"v1\"");
		String body = fetch(this.admin, id).getContentAsString();
		assertThat(JsonPath.<Integer>read(body, "$.amount")).isEqualTo(2000);
		assertThat(JsonPath.<String>read(body, "$.category")).isEqualTo("SUPPLIES");
		assertThat(JsonPath.<String>read(body, "$.paidOn")).isEqualTo(today().minusDays(1).toString());
		assertThat(JsonPath.<String>read(body, "$.branchId")).isEqualTo(branch);
		assertThat(JsonPath.<Object>read(body, "$.note")).isNull();
		assertThat(JsonPath.<String>read(body, "$.vendorName")).isEqualTo("A");
		assertThat(auditValues(id, "EXPENSE_UPDATE", "old_value")).contains("1000", "OTHER", "ghi chú")
			.doesNotContain("vendorName");
		assertThat(auditValues(id, "EXPENSE_UPDATE", "new_value")).contains("2000", "SUPPLIES", branch);

		assertThat(edit(id, "\"v1\"", "{\"amount\": 2000}").getHeader("ETag")).as("no change").isEqualTo("\"v1\"");
		assertThat(audits(id, "EXPENSE_UPDATE")).isEqualTo(1);
		assertProblem(edit(id, "\"v0\"", "{\"amount\": 3000}"), 412, "VERSION_CONFLICT");
		assertProblem(edit(id, null, "{\"amount\": 3000}"), 428, "PRECONDITION_REQUIRED");
	}

	@Test
	void anEditFollowsTheRulesOfCreate() throws Exception {
		String id = id(create(this.admin, null, expense(today(), "OTHER", 1000, null)));

		assertProblem(edit(id, "\"v0\"", "{\"amount\": 0}"), 422, "EXPENSE_AMOUNT_INVALID");
		assertInvalid(edit(id, "\"v0\"", "{\"paidOn\": \"%s\"}".formatted(today().plusDays(1))), "paidOn",
				"MUST_NOT_BE_FUTURE");
		assertInvalid(edit(id, "\"v0\"", "{\"paidOn\": \"-0001-01-01\"}"), "paidOn", "OUT_OF_RANGE");
		assertInvalid(edit(id, "\"v0\"", "{\"paidOn\": null}"), "paidOn", "NOT_BLANK");
		assertInvalid(edit(id, "\"v0\"", "{\"category\": \"RENT\"}"), "category", "INVALID_TYPE");
		assertInvalid(edit(id, "\"v0\"", "{\"status\": \"VOIDED\"}"), "status", "NOT_ALLOWED");
		assertProblem(edit(id, "\"v0\"", "{\"branchId\": \"%s\"}".formatted(UUID.randomUUID())), 404,
				"BRANCH_NOT_FOUND");
		assertProblem(edit(id, "\"v0\"", "{\"receiptObjectId\": \"%s\"}".formatted(UUID.randomUUID())), 404,
				"EXPENSE_RECEIPT_NOT_FOUND");
		assertProblem(edit(UUID.randomUUID().toString(), "\"v0\"", "{\"amount\": 1}"), 404, "EXPENSE_NOT_FOUND");
	}

	@Test
	void voidingNeedsAReasonAndIsFinal() throws Exception {
		String id = id(create(this.admin, null, expense(today(), "OTHER", 1000, null)));

		assertProblem(voidEntry(id, "\"v0\"", "{}"), 400, "VALIDATION_FAILED");
		assertInvalid(voidEntry(id, "\"v0\"", "{\"reason\": \"   \"}"), "reason", "NOT_BLANK");
		assertProblem(voidEntry(id, null, "{\"reason\": \"nhầm\"}"), 428, "PRECONDITION_REQUIRED");
		assertProblem(voidEntry(id, "\"v9\"", "{\"reason\": \"nhầm\"}"), 412, "VERSION_CONFLICT");

		MockHttpServletResponse voided = voidEntry(id, "\"v0\"", "{\"reason\": \"nhập nhầm\"}");

		assertThat(voided.getStatus()).as(voided.getContentAsString()).isEqualTo(200);
		assertThat(voided.getHeader("ETag")).isEqualTo("\"v1\"");
		assertThat(JsonPath.<String>read(voided.getContentAsString(), "$.status")).isEqualTo("VOIDED");
		assertThat(JsonPath.<String>read(voided.getContentAsString(), "$.voidReason")).isEqualTo("nhập nhầm");
		assertThat(auditValues(id, "EXPENSE_VOID", "old_value")).contains("ACTIVE");
		assertThat(auditValues(id, "EXPENSE_VOID", "new_value")).contains("VOIDED");
		assertThat(auditValues(id, "EXPENSE_VOID", "reason")).isEqualTo("nhập nhầm");
		assertProblem(voidEntry(id, "\"v1\"", "{\"reason\": \"lần nữa\"}"), 409, "EXPENSE_VOIDED");
		assertProblem(edit(id, "\"v1\"", "{\"amount\": 5}"), 409, "EXPENSE_VOIDED");
	}

	@Test
	void anEntryFromAStockReceiptCannotBeEditedButCanBeVoided() throws Exception {
		String id = id(create(this.admin, null, expense(today(), "INGREDIENT", 1000, null)));
		// Inventory (S17) does not exist yet to create one.
		this.jdbc.sql("UPDATE exp_expense_entry SET source = 'INVENTORY_RECEIPT' WHERE id = ?")
			.param(UuidBinary.toBytes(UUID.fromString(id)))
			.update();

		assertProblem(edit(id, "\"v0\"", "{\"amount\": 5}"), 409, "EXPENSE_NOT_EDITABLE");
		assertThat(voidEntry(id, "\"v0\"", "{\"reason\": \"nhập sai\"}").getStatus()).isEqualTo(200);
	}

	@Test
	void editingAndVoidingNeedTheStoreWidePermission() throws Exception {
		String branch = branch();
		String id = id(create(this.admin, null, expense(today(), "LABOR", 1000, branch)));
		UUID user = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(user, UUID.fromString(branch), "ADMIN");
		Session session = this.fixtures.openSession(user);

		assertProblem(this.auth.perform(patch(EXPENSES + "/" + id).contentType("application/merge-patch+json")
			.header("If-Match", "\"v0\"")
			.content("{\"amount\": 1}"), session, true), 403, "PERMISSION_DENIED");
		assertProblem(this.auth.perform(post(EXPENSES + "/" + id + "/void").contentType(MediaType.APPLICATION_JSON)
			.header("If-Match", "\"v0\"")
			.content("{\"reason\": \"x\"}"), session, true), 403, "PERMISSION_DENIED");
	}

	private MockHttpServletResponse edit(String id, String ifMatch, String json) throws Exception {
		var request = patch(EXPENSES + "/" + id).contentType("application/merge-patch+json").content(json);
		if (ifMatch != null) {
			request.header("If-Match", ifMatch);
		}
		return this.auth.perform(request, this.admin, true);
	}

	private MockHttpServletResponse voidEntry(String id, String ifMatch, String json) throws Exception {
		var request = post(EXPENSES + "/" + id + "/void").contentType(MediaType.APPLICATION_JSON).content(json);
		if (ifMatch != null) {
			request.header("If-Match", ifMatch);
		}
		return this.auth.perform(request, this.admin, true);
	}

	private static void assertInvalid(MockHttpServletResponse response, String field, String code) throws Exception {
		assertProblem(response, 400, "VALIDATION_FAILED");
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.errors[0].field")).isEqualTo(field);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.errors[0].code")).isEqualTo(code);
	}

	private String auditValues(String id, String action, String column) {
		return this.jdbc
			.sql("SELECT CAST(" + column + " AS CHAR) FROM aud_audit_log WHERE entity_id = ? AND action = ?")
			.params(UuidBinary.toBytes(UUID.fromString(id)), action)
			.query(String.class)
			.single();
	}

	private LocalDate today() {
		return BranchTime.localDate(this.clock.instant(), BranchTime.DEFAULT_ZONE);
	}

	private static String expense(LocalDate paidOn, String category, long amount, String branchId) {
		return """
				{"paidOn": "%s", "category": "%s", "amount": %d, "branchId": %s}
				""".formatted(paidOn, category, amount, (branchId != null) ? "\"" + branchId + "\"" : "null");
	}

	private MockHttpServletResponse create(Session session, String idempotencyKey, String json) throws Exception {
		var request = post(EXPENSES).contentType(MediaType.APPLICATION_JSON).content(json);
		if (idempotencyKey != null) {
			request.header("Idempotency-Key", idempotencyKey);
		}
		return this.auth.perform(request, session, true);
	}

	private static String id(MockHttpServletResponse created) throws Exception {
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		return JsonPath.read(created.getContentAsString(), "$.expenseId");
	}

	private MockHttpServletResponse fetch(Session session, String id) throws Exception {
		return this.auth.perform(get(EXPENSES + "/" + id), session, false);
	}

	private List<String> list(String query) throws Exception {
		MockHttpServletResponse listed = this.auth.perform(get(EXPENSES + "?" + query), this.admin, false);
		assertThat(listed.getStatus()).as(listed.getContentAsString()).isEqualTo(200);
		return JsonPath.read(listed.getContentAsString(), "$.items[*].expenseId");
	}

	private long audits(String id) {
		return audits(id, "EXPENSE_CREATE");
	}

	private long audits(String id, String action) {
		return this.jdbc.sql("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = ? AND action = ?")
			.params(UuidBinary.toBytes(UUID.fromString(id)), action)
			.query(Long.class)
			.single();
	}

	private String branch() throws Exception {
		MockHttpServletResponse created = this.auth.perform(post(BACKOFFICE + "/branches")
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"branchCode": "%s", "name": "HaYi Sổ chi", "address": {"line": "1 Lê Lợi", "province": "TP.HCM"}}
					""".formatted(("E-" + UUID.randomUUID().toString().substring(0, 8)).toUpperCase())), this.admin,
				true);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		return JsonPath.read(created.getContentAsString(), "$.branchId");
	}

	private static void assertProblem(MockHttpServletResponse response, int status, String code) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.code")).isEqualTo(code);
	}

}
