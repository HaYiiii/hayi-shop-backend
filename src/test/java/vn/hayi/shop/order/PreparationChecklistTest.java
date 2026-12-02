package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;

/**
 * The Barista Screen and the Preparation Checklist (BE #139, API 04 §3.4, Staff Ops §16.4–§16.5), over the fixture of
 * {@link CustomerOrderTestSupport}.
 */
class PreparationChecklistTest extends CustomerOrderTestSupport {

	Session barista;

	@BeforeEach
	void signInBarista() {
		this.barista = staffAt(this.branch, "BARISTA");
	}

	@Test
	void theQueueShowsWhatToMakePerCupAndNeverAPriceOrPii() throws Exception {
		String confirmed = placeOrder(this.customer, this.branch, 2);
		String pending = placeOrder(this.customer, this.branch, 1);
		Session manager = staffAt(this.branch, "MANAGER");
		command(manager, confirmed, "confirm");

		MockHttpServletResponse queue = queue(this.barista, "");

		assertThat(queue.getStatus()).as(queue.getContentAsString()).isEqualTo(200);
		String body = queue.getContentAsString();
		assertThat(JsonPath.<List<String>>read(body, "$.items[*].orderId")).as("CONFIRMED and PREPARING by default")
			.containsExactly(confirmed);
		Map<String, Object> line = JsonPath.read(body, "$.items[0].lines[0]");
		assertThat(line).containsEntry("productName", "Matcha Latte")
			.containsEntry("variantName", "L")
			.containsEntry("quantity", 2)
			.containsEntry("options", List.of("Sữa yến mạch"));
		assertThat(JsonPath.<List<String>>read(body, "$.items[0].lines[0].units[*].status"))
			.containsExactly("NOT_STARTED", "NOT_STARTED");
		assertThat(body).doesNotContain("Price", "price", "Total", "discount", "payment", "phone", "Phone",
				"recipient", "Ngọc Hà", this.customer.phone().substring(3));
		assertThat(JsonPath.<List<String>>read(queue(this.barista, "?status=PENDING").getContentAsString(),
				"$.items[*].orderId")).containsExactly(pending);
	}

	@Test
	void cupsAreTickedIdempotentlyAndMarkReadyWaitsForTheWholeChecklist() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 2);
		Session manager = staffAt(this.branch, "MANAGER");
		command(manager, orderId, "confirm");
		String itemId = itemId(manager, orderId);
		assertProblem(tick(this.barista, orderId, itemId, 1, "done"), 409, "ORDER_INVALID_TRANSITION");
		command(this.barista, orderId, "start-preparing");

		assertThat(tick(this.barista, orderId, itemId, 1, "done").getStatus()).isEqualTo(204);
		assertThat(tick(this.barista, orderId, itemId, 1, "done").getStatus()).as("idempotent").isEqualTo(204);
		assertThat(events(orderId)).as("only real changes are published").isEqualTo(1);
		assertProblem(command(this.barista, orderId, "mark-ready"), 422, "CHECKLIST_INCOMPLETE");
		assertThat(JsonPath.<Map<String, Object>>read(board(manager), "$.items[0].checklistProgress"))
			.containsEntry("done", 1)
			.containsEntry("total", 2);

		assertThat(tick(this.barista, orderId, itemId, 2, "done").getStatus()).isEqualTo(204);
		assertThat(tick(this.barista, orderId, itemId, 2, "undo").getStatus()).isEqualTo(204);
		assertThat(tick(this.barista, orderId, itemId, 2, "undo").getStatus()).isEqualTo(204);
		assertProblem(command(this.barista, orderId, "mark-ready"), 422, "CHECKLIST_INCOMPLETE");
		assertThat(tick(this.barista, orderId, itemId, 2, "done").getStatus()).isEqualTo(204);
		assertThat(events(orderId)).isEqualTo(4);
		assertThat(row("SELECT status FROM stf_preparation_checklist WHERE order_id = UUID_TO_BIN(?)", orderId))
			.containsEntry("status", "DONE");

		assertThat(command(this.barista, orderId, "mark-ready").getStatus()).isEqualTo(200);
		assertThat(JsonPath.<List<String>>read(queue(this.barista, "?status=READY").getContentAsString(),
				"$.items[0].lines[0].units[*].status")).containsExactly("DONE", "DONE");
		assertProblem(tick(this.barista, orderId, itemId, 1, "undo"), 409, "ORDER_INVALID_TRANSITION");
	}

	@Test
	void aCupTheOrderDoesNotHaveIsRefused() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		Session manager = staffAt(this.branch, "MANAGER");
		command(manager, orderId, "confirm");
		command(manager, orderId, "start-preparing");
		String itemId = itemId(manager, orderId);

		assertProblem(tick(this.barista, orderId, itemId, 2, "done"), 400, "VALIDATION_FAILED");
		assertProblem(tick(this.barista, orderId, java.util.UUID.randomUUID().toString(), 1, "done"), 400,
				"VALIDATION_FAILED");
		assertProblem(tick(staffAt(branchWithPickup(null), "BARISTA"), orderId, itemId, 1, "done"), 403,
				"BRANCH_SCOPE_DENIED");
	}

	@Test
	void anOverrideRecordsWhoAndWhyOnTheChecklist() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		Session manager = staffAt(this.branch, "MANAGER");
		command(manager, orderId, "confirm");
		command(manager, orderId, "start-preparing");

		MockHttpServletResponse ready = perform(manager,
				post("/api/backoffice/v1/branches/" + this.branch + "/orders/" + orderId + "/mark-ready")
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"override\": true, \"reason\": \"Khách đã lấy\"}"));

		assertThat(ready.getStatus()).as(ready.getContentAsString()).isEqualTo(200);
		assertThat(row("SELECT override_reason, overridden_by_user_id IS NOT NULL AS who FROM stf_preparation_checklist"
				+ " WHERE order_id = UUID_TO_BIN(?)", orderId))
			.containsEntry("override_reason", "Khách đã lấy")
			.containsEntry("who", 1L);
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	private MockHttpServletResponse queue(Session staff, String query) throws Exception {
		return perform(staff, get("/api/backoffice/v1/branches/" + this.branch + "/preparation-queue" + query));
	}

	private String board(Session staff) throws Exception {
		return perform(staff, get("/api/backoffice/v1/branches/" + this.branch + "/orders")).getContentAsString();
	}

	private MockHttpServletResponse command(Session staff, String orderId, String command) throws Exception {
		return perform(staff, post("/api/backoffice/v1/branches/" + this.branch + "/orders/" + orderId + "/" + command)
			.contentType(MediaType.APPLICATION_JSON)
			.content("{}"));
	}

	private MockHttpServletResponse tick(Session staff, String orderId, String itemId, int unit, String action)
			throws Exception {
		return perform(staff, post("/api/backoffice/v1/branches/" + this.branch + "/orders/" + orderId
				+ "/checklist/items/" + itemId + "/units/" + unit + "/" + action));
	}

	private String itemId(Session staff, String orderId) throws Exception {
		return JsonPath.read(perform(staff, get("/api/backoffice/v1/branches/" + this.branch + "/orders/" + orderId))
			.getContentAsString(), "$.items[0].orderItemId");
	}

	private long events(String orderId) {
		return count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'ChecklistChanged'", orderId);
	}

}
