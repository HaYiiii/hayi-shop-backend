package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.StatementCounterConfiguration.StatementCounter;
import vn.hayi.shop.identity.BackofficeAuth.Session;

/**
 * The Order Board and the Staff view of an Order (BE #137, API 04 §3.1 and its "Quy tắc Board", Staff Ops §16.3),
 * over the fixture of {@link CustomerOrderTestSupport}. States the commands of BE #138 will set are written directly.
 */
class OrderBoardTest extends CustomerOrderTestSupport {

	@Autowired
	StatementCounter statements;

	Session manager;

	@BeforeEach
	void signInManager() {
		this.manager = staffAt(this.branch, "MANAGER");
	}

	@Test
	void aBoardItemCarriesTheSlotTimingMaskedPhonePaymentProjectionAndActions() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 3);

		Map<String, Object> item = only(board(this.manager, ""));

		assertThat(item).containsEntry("orderId", orderId)
			.containsEntry("status", "PENDING")
			.containsEntry("requestedDate", DAY.toString())
			.containsEntry("slotStart", "09:30")
			.containsEntry("slotEnd", "10:00")
			.containsEntry("isLate", false)
			.containsEntry("itemCount", 3)
			.containsEntry("grandTotal", 210000)
			.containsEntry("recipientName", "Ngọc Hà")
			.containsEntry("recipientPhoneMasked", vn.hayi.shop.shared.contact.PhoneMask.mask(this.customer.phone()));
		assertThat((Integer) item.get("minutesToSlot")).isPositive();
		assertThat(JsonPath.<Map<String, Object>>read(item, "$.payment"))
			.containsEntry("method", "PAY_AT_STORE")
			.containsEntry("settlementStatus", "UNPAID")
			.containsEntry("eligibleForConfirmation", true)
			.containsEntry("ineligibleReasons", List.of());
		assertThat(JsonPath.<Map<String, Object>>read(item, "$.checklistProgress")).containsEntry("done", 0)
			.containsEntry("total", 3);
		assertThat(JsonPath.<List<String>>read(item, "$.allowedActions")).containsExactly("CONFIRM", "CANCEL");

		setSlotStartedMinutesAgo(orderId, 5);
		Map<String, Object> late = only(board(this.manager, ""));
		assertThat(late).containsEntry("isLate", true).containsEntry("minutesToSlot", -5);
	}

	@Test
	void allowedActionsFollowTheStateAndTheCallersPermissions() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		Session barista = staffAt(this.branch, "BARISTA");
		Session staff = staffAt(this.branch, "STAFF");

		assertThat(actions(barista, orderId)).as("BARISTA, PENDING").isEmpty();
		setStatus(orderId, "CONFIRMED");
		assertThat(actions(this.manager, orderId)).containsExactly("START_PREPARING", "CANCEL");
		assertThat(actions(barista, orderId)).containsExactly("START_PREPARING");
		setStatus(orderId, "PREPARING");
		assertThat(actions(this.manager, orderId)).as("privileged cancel").containsExactly("MARK_READY", "CANCEL");
		assertThat(actions(staff, orderId)).as("no privileged cancel").containsExactly("MARK_READY");
		setStatus(orderId, "READY");
		assertThat(actions(this.manager, orderId)).containsExactly("COMPLETE", "CANCEL");
		setStatus(orderId, "COMPLETED");
		assertThat(actions(this.manager, orderId)).isEmpty();
	}

	@Test
	void theSlotViewSortsBySlotAndTheStatusViewByLifecycle() throws Exception {
		String early = placeOrder(this.customer, this.branch, 1);
		String late = placeOrder(this.customer, this.branch, 1);
		String earliest = placeOrder(this.customer, this.branch, 1);
		setSlot(earliest, "09:00:00");
		setStatus(early, "READY");
		setStatus(late, "PENDING");
		setStatus(earliest, "CONFIRMED");

		assertThat(ids(board(this.manager, ""))).as("SLOT by default").containsExactly(earliest, early, late);
		assertThat(ids(board(this.manager, "?view=STATUS"))).containsExactly(late, earliest, early);
	}

	@Test
	void everyFilterNarrowsTheBoard() throws Exception {
		String a = placeOrder(this.customer, this.branch, 1);
		String b = placeOrder(this.customer, this.branch, 1);
		String c = placeOrder(this.customer, this.branch, 1);
		setStatus(b, "CONFIRMED");
		setSlot(c, "09:00:00");
		this.jdbc.sql("UPDATE pay_payment SET settlement_status = 'PAID' WHERE order_id = UUID_TO_BIN(?)")
			.params(c)
			.update();
		this.jdbc.sql("UPDATE ord_order SET recipient_phone = '+84909998877' WHERE id = UUID_TO_BIN(?)")
			.params(a)
			.update();
		String codeOfB = (String) row("SELECT order_code FROM ord_order WHERE id = UUID_TO_BIN(?)", b)
			.get("order_code");

		assertThat(ids(board(this.manager, "?status=CONFIRMED"))).containsExactly(b);
		assertThat(ids(board(this.manager, "?status=PENDING,CONFIRMED"))).containsExactlyInAnyOrder(a, b, c);
		assertThat(ids(board(this.manager, "?requestedDate=" + DAY))).hasSize(3);
		assertThat(ids(board(this.manager, "?requestedDate=" + DAY.plusDays(1)))).isEmpty();
		assertThat(ids(board(this.manager, "?slotStart=09:00"))).containsExactly(c);
		assertThat(ids(board(this.manager, "?requestedDate=" + DAY + "&paymentState=PAID"))).containsExactly(c);
		assertThat(ids(board(this.manager, "?requestedDate=" + DAY + "&paymentState=UNPAID"))).containsExactlyInAnyOrder(a, b);
		assertThat(ids(board(this.manager, "?q=8877"))).as("last 4 digits of the phone").containsExactly(a);
		assertThat(ids(board(this.manager, "?q=" + codeOfB.toLowerCase()))).as("whole code").containsExactly(b);
		assertThat(ids(board(this.manager, "?q=" + codeOfB.substring(0, codeOfB.length() - 2))))
			.as("a prefix of 6+ characters")
			.contains(b);
		assertThat(ids(board(this.manager, "?q=HY1"))).as("under 6 characters: the whole code only").isEmpty();
		assertThat(ids(board(this.manager, "?requestedDate=" + DAY + "&status=CONFIRMED&paymentState=PAID"))).isEmpty();
	}

	@Test
	void thePaymentFilterIsBoundedToOneRequestedDay() throws Exception {
		String today = placeOrder(this.customer, this.branch, 1);
		String otherDay = placeOrder(this.customer, this.branch, 1);
		this.jdbc.sql("UPDATE ord_order SET requested_date = ? WHERE id = UUID_TO_BIN(?)")
			.params(DAY.plusDays(1), otherDay)
			.update();

		assertThat(ids(board(this.manager, "?requestedDate=" + DAY + "&paymentState=UNPAID"))).containsExactly(today);
		MockHttpServletResponse unbounded = perform(this.manager,
				get("/api/backoffice/v1/branches/" + this.branch + "/orders?paymentState=UNPAID"));
		assertProblem(unbounded, 400, "VALIDATION_FAILED");
		assertThat(unbounded.getContentAsString()).contains("requestedDate", "REQUIRED");
	}

	@Test
	void theBoardShowsWhetherEachOrderMayBeConfirmed() throws Exception {
		String atStore = placeOrder(this.customer, this.branch, 1);
		String reported = placeOrder(this.customer, this.branch, 1);
		String unpaid = placeOrder(this.customer, this.branch, 1);
		String prepaid = placeOrder(this.customer, this.branch, 1);
		for (String orderId : List.of(reported, unpaid, prepaid)) {
			this.jdbc.sql("UPDATE pay_payment SET payment_method = 'MANUAL_QR_TRANSFER',"
					+ " prepayment_requirement = 'PARTIAL_PREPAYMENT_REQUIRED', required_prepayment_amount = 20000"
					+ " WHERE order_id = UUID_TO_BIN(?)")
				.params(orderId)
				.update();
		}
		this.jdbc.sql("UPDATE pay_payment SET workflow_state = 'PENDING_VERIFICATION' WHERE order_id = UUID_TO_BIN(?)")
			.params(reported)
			.update();
		this.jdbc.sql("UPDATE pay_payment SET paid_amount = 20000, settlement_status = 'PARTIALLY_PAID'"
				+ " WHERE order_id = UUID_TO_BIN(?)")
			.params(prepaid)
			.update();

		String board = board(this.manager, "?requestedDate=" + DAY);

		assertThat(payment(board, atStore)).containsEntry("eligibleForConfirmation", true)
			.containsEntry("ineligibleReasons", List.of());
		assertThat(payment(board, reported)).containsEntry("eligibleForConfirmation", false)
			.containsEntry("ineligibleReasons", List.of("PAYMENT_PENDING_VERIFICATION"));
		assertThat(payment(board, unpaid)).containsEntry("ineligibleReasons", List.of("PREPAYMENT_NOT_SATISFIED"));
		assertThat(payment(board, prepaid)).containsEntry("eligibleForConfirmation", true);
		assertThat(actions(board, unpaid)).containsExactly("CANCEL");
		assertThat(actions(board, prepaid)).containsExactly("CONFIRM", "CANCEL");
		String detail = detail(this.manager, this.branch, unpaid).getContentAsString();
		assertThat(JsonPath.<List<String>>read(detail, "$.allowedActions")).containsExactly("CANCEL");
	}

	@Test
	void theBoardIsPagedWithAFixedNumberOfQueries() throws Exception {
		for (int i = 0; i < 5; i++) {
			placeOrder(this.customer, this.branch, 1);
		}
		board(this.manager, "?size=1");

		this.statements.reset();
		String one = board(this.manager, "?size=1");
		int forOne = this.statements.count();
		this.statements.reset();
		String five = board(this.manager, "?size=5");
		int forFive = this.statements.count();

		assertThat(forFive).as("statements do not grow with the page size").isEqualTo(forOne);
		assertThat(JsonPath.<List<Object>>read(one, "$.items")).hasSize(1);
		assertThat(JsonPath.<List<Object>>read(five, "$.items")).hasSize(5);
		assertThat(JsonPath.<Map<String, Object>>read(one, "$.page")).containsEntry("number", 0)
			.containsEntry("size", 1)
			.containsEntry("totalItems", 5)
			.containsEntry("totalPages", 5);
		assertThat(ids(board(this.manager, "?size=2&page=2"))).hasSize(1);
	}

	@Test
	void theDetailShowsTheFullPhoneOnlyWithPiiView() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 2);

		MockHttpServletResponse detail = detail(this.manager, this.branch, orderId);
		assertThat(detail.getStatus()).as(detail.getContentAsString()).isEqualTo(200);
		String body = detail.getContentAsString();
		assertThat(detail.getHeader("ETag")).isEqualTo("\"v" + JsonPath.read(body, "$.version") + "\"");
		assertThat(JsonPath.<String>read(body, "$.recipient.phone"))
			.isEqualTo(vn.hayi.shop.shared.contact.PhoneMask.national(this.customer.phone()));
		assertThat(JsonPath.<String>read(body, "$.source")).isEqualTo("CUSTOMER_WEB");
		assertThat(JsonPath.<String>read(body, "$.payment.settlementStatus")).isEqualTo("UNPAID");
		assertThat(JsonPath.<List<String>>read(body, "$.allowedActions")).containsExactly("CONFIRM", "CANCEL");
		assertThat(JsonPath.<Integer>read(body, "$.items[0].quantity")).isEqualTo(2);

		String masked = detail(staffAt(this.branch, "BARISTA"), this.branch, orderId).getContentAsString();
		assertThat(JsonPath.<String>read(masked, "$.recipient.phone"))
			.isEqualTo(vn.hayi.shop.shared.contact.PhoneMask.mask(this.customer.phone()));
	}

	@Test
	void anotherBranchsOrdersAreOutOfScopeOrNotFound() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		UUID other = branchWithPickup(null);
		Session elsewhere = staffAt(other, "MANAGER");

		assertProblem(perform(elsewhere, get("/api/backoffice/v1/branches/" + this.branch + "/orders")), 403,
				"BRANCH_SCOPE_DENIED");
		assertProblem(detail(elsewhere, other, orderId), 404, "ORDER_NOT_FOUND");
		assertThat(ids(perform(elsewhere, get("/api/backoffice/v1/branches/" + other + "/orders"))
			.getContentAsString())).isEmpty();
		assertProblem(detail(this.manager, this.branch, UUID.randomUUID().toString()), 404, "ORDER_NOT_FOUND");
		assertProblem(perform(this.manager, get("/api/backoffice/v1/branches/" + this.branch + "/orders?size=101")),
				400, "VALIDATION_FAILED");
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	private String board(Session staff, String query) throws Exception {
		MockHttpServletResponse board = perform(staff,
				get("/api/backoffice/v1/branches/" + this.branch + "/orders" + query));
		assertThat(board.getStatus()).as(board.getContentAsString()).isEqualTo(200);
		return board.getContentAsString();
	}

	private MockHttpServletResponse detail(Session staff, UUID branchId, String orderId) throws Exception {
		return perform(staff, get("/api/backoffice/v1/branches/" + branchId + "/orders/" + orderId));
	}

	private List<String> actions(Session staff, String orderId) throws Exception {
		return JsonPath.read(detail(staff, this.branch, orderId).getContentAsString(), "$.allowedActions");
	}

	private static Map<String, Object> payment(String board, String orderId) {
		List<Map<String, Object>> found = JsonPath.read(board, "$.items[?(@.orderId == '" + orderId + "')].payment");
		return found.getFirst();
	}

	private static List<String> actions(String board, String orderId) {
		List<List<String>> found = JsonPath.read(board,
				"$.items[?(@.orderId == '" + orderId + "')].allowedActions");
		return found.getFirst();
	}

	private static List<String> ids(String board) {
		return JsonPath.read(board, "$.items[*].orderId");
	}

	private static Map<String, Object> only(String board) {
		List<Map<String, Object>> items = JsonPath.read(board, "$.items");
		assertThat(items).hasSize(1);
		return items.getFirst();
	}

	private void setStatus(String orderId, String status) {
		this.jdbc.sql("UPDATE ord_order SET status = ? WHERE id = UUID_TO_BIN(?)").params(status, orderId).update();
	}

	private void setSlot(String orderId, String slotStart) {
		this.jdbc.sql("UPDATE ord_order SET slot_start_time = ? WHERE id = UUID_TO_BIN(?)")
			.params(slotStart, orderId)
			.update();
	}

	private void setSlotStartedMinutesAgo(String orderId, int minutes) {
		this.jdbc.sql("UPDATE ord_order SET requested_start_at = ? WHERE id = UUID_TO_BIN(?)")
			.params(Instant.now().minus(minutes, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS).minusMillis(1),
					orderId)
			.update();
	}

}
