package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;

/**
 * Bulk commands (BE #141, API 04 §3.2 Bulk and its "Quy tắc lệnh hàng loạt", Staff Ops §16.9), over the fixture of
 * {@link CustomerOrderTestSupport}.
 */
class BulkOrderCommandTest extends CustomerOrderTestSupport {

	Session manager;

	@BeforeEach
	void signInManager() {
		this.manager = staffAt(this.branch, "MANAGER");
	}

	@Test
	void eachOrderSucceedsOrFailsOnItsOwn() throws Exception {
		String pending = placeOrder(this.customer, this.branch, 1);
		String confirmed = placeOrder(this.customer, this.branch, 1);
		single(confirmed, "confirm");
		String elsewhere = placeOrder(this.customer, branchWithPickup(null), 1);

		MockHttpServletResponse done = bulk(this.manager, "confirm", List.of(pending, confirmed, elsewhere), null,
				UUID.randomUUID());

		assertThat(done.getStatus()).as(done.getContentAsString()).isEqualTo(200);
		List<Map<String, Object>> results = JsonPath.read(done.getContentAsString(), "$.results");
		assertThat(results).extracting(result -> result.get("orderId")).containsExactly(pending, confirmed, elsewhere);
		assertThat(results.get(0)).containsEntry("status", "SUCCEEDED").containsEntry("code", null);
		assertThat(results.get(1)).containsEntry("status", "FAILED").containsEntry("code", "ORDER_INVALID_TRANSITION");
		assertThat(results.get(2)).as("another Branch's Order").containsEntry("status", "FAILED")
			.containsEntry("code", "ORDER_NOT_FOUND");
		assertThat(status(pending)).as("not rolled back by the others").isEqualTo("CONFIRMED");
	}

	@Test
	void theSameKeyReplaysTheSameResults() throws Exception {
		String a = placeOrder(this.customer, this.branch, 1);
		String b = placeOrder(this.customer, this.branch, 1);
		UUID key = UUID.randomUUID();

		MockHttpServletResponse first = bulk(this.manager, "confirm", List.of(a, b), null, key);
		MockHttpServletResponse second = bulk(this.manager, "confirm", List.of(a, b), null, key);

		assertThat(first.getStatus()).as(first.getContentAsString()).isEqualTo(200);
		assertThat(second.getHeader("Idempotent-Replayed")).isEqualTo("true");
		assertThat(second.getContentAsString()).isEqualTo(first.getContentAsString());
		assertThat(JsonPath.<List<String>>read(second.getContentAsString(), "$.results[*].status"))
			.containsExactly("SUCCEEDED", "SUCCEEDED");
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id IN (UUID_TO_BIN(?), UUID_TO_BIN(?))"
				+ " AND event_type = 'OrderStatusChanged'", a, b)).as("no second run").isEqualTo(2);
	}

	@Test
	void theGuardsAndPermissionsOfTheSingleCommandApplyToEachOrder() throws Exception {
		String pending = placeOrder(this.customer, this.branch, 1);
		String preparing = placeOrder(this.customer, this.branch, 1);
		single(preparing, "confirm");
		single(preparing, "start-preparing");
		Session staff = staffAt(this.branch, "STAFF");

		MockHttpServletResponse cancelled = bulk(staff, "cancel", List.of(pending, preparing),
				"\"reasonCode\": \"CUSTOMER_REQUEST\", \"reason\": \"Khách gọi huỷ\"", UUID.randomUUID());

		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<List<String>>read(cancelled.getContentAsString(), "$.results[*].status"))
			.containsExactly("SUCCEEDED", "FAILED");
		assertThat(JsonPath.<String>read(cancelled.getContentAsString(), "$.results[1].code"))
			.as("cancel after PREPARING is privileged")
			.isEqualTo("PERMISSION_DENIED");
		assertThat(status(pending)).isEqualTo("CANCELLED");
		assertThat(status(preparing)).isEqualTo("PREPARING");
	}

	@Test
	void theRequestNeedsAKeyThePermissionAndAtLeastOneOrder() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);

		assertProblem(bulk(this.manager, "confirm", List.of(orderId), null, null), 428, "IDEMPOTENCY_KEY_REQUIRED");
		assertProblem(bulk(staffAt(this.branch, "BARISTA"), "confirm", List.of(orderId), null, UUID.randomUUID()), 403,
				"PERMISSION_DENIED");
		assertProblem(bulk(this.manager, "confirm", List.of(), null, UUID.randomUUID()), 400, "VALIDATION_FAILED");
		assertThat(status(orderId)).isEqualTo("PENDING");
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	private MockHttpServletResponse bulk(Session staff, String command, List<String> orderIds, String extra, UUID key)
			throws Exception {
		String ids = String.join("\", \"", orderIds);
		String json = "{\"orderIds\": [" + (orderIds.isEmpty() ? "" : "\"" + ids + "\"") + "]"
				+ ((extra != null) ? ", " + extra : "") + "}";
		MockHttpServletRequestBuilder request = post(
				"/api/backoffice/v1/branches/" + this.branch + "/orders/bulk/" + command)
			.contentType(MediaType.APPLICATION_JSON)
			.content(json);
		if (key != null) {
			request = request.header("Idempotency-Key", key.toString());
		}
		return perform(staff, request);
	}

	private void single(String orderId, String command) throws Exception {
		MockHttpServletResponse done = perform(this.manager,
				post("/api/backoffice/v1/branches/" + this.branch + "/orders/" + orderId + "/" + command)
					.contentType(MediaType.APPLICATION_JSON)
					.content("{}"));
		assertThat(done.getStatus()).as(done.getContentAsString()).isEqualTo(200);
	}

	private String status(String orderId) {
		return (String) row("SELECT status FROM ord_order WHERE id = UUID_TO_BIN(?)", orderId).get("status");
	}

}
