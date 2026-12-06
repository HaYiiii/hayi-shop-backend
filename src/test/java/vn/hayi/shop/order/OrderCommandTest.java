package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;

/**
 * Staff semantic commands on one Order (BE #138, API 04 §3.2 and its "Quy tắc lệnh", Order §7.4–§7.6), over the fixture
 * of {@link CustomerOrderTestSupport}.
 */
class OrderCommandTest extends CustomerOrderTestSupport {

	Session manager;

	@BeforeEach
	void signInManager() {
		this.manager = staffAt(this.branch, "MANAGER");
	}

	@Test
	void anOrderGoesThroughItsLifecycleWithATimelineStepAndAnEventEachTime() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 2);

		for (String command : List.of("confirm", "start-preparing", "mark-ready", "complete")) {
			if ("mark-ready".equals(command)) {
				tickAll(orderId);
			}
			MockHttpServletResponse done = command(this.manager, orderId, command, null, null);
			assertThat(done.getStatus()).as(command + ": " + done.getContentAsString()).isEqualTo(200);
			assertThat(done.getHeader("ETag")).isEqualTo("\"v" + JsonPath.read(done.getContentAsString(), "$.version")
					+ "\"");
		}

		String body = perform(this.manager, get("/api/backoffice/v1/branches/" + this.branch + "/orders/" + orderId))
			.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("COMPLETED");
		assertThat(JsonPath.<List<String>>read(body, "$.timeline[*].status"))
			.containsExactly("PENDING", "CONFIRMED", "PREPARING", "READY", "COMPLETED");
		assertThat(JsonPath.<List<String>>read(body, "$.allowedActions")).isEmpty();
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'OrderStatusChanged'", orderId)).isEqualTo(4);
		assertThat(count("SELECT COUNT(*) FROM ord_order_status_history WHERE order_id = UUID_TO_BIN(?)"
				+ " AND actor_persona = 'STAFF'", orderId)).isEqualTo(4);
		assertThat(slotUsage()).as("a completed order keeps its place").containsExactly(1L, 2L);
	}

	@Test
	void aCommandFromTheWrongStatusNamesTheCurrentOne() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);

		MockHttpServletResponse refused = command(this.manager, orderId, "complete", null, null);
		assertProblem(refused, 409, "ORDER_INVALID_TRANSITION");
		assertThat(JsonPath.<String>read(refused.getContentAsString(), "$.currentStatus")).isEqualTo("PENDING");

		assertThat(command(this.manager, orderId, "confirm", null, null).getStatus()).isEqualTo(200);
		assertProblem(command(this.manager, orderId, "confirm", null, null), 409, "ORDER_INVALID_TRANSITION");
		assertProblem(command(this.manager, orderId, "confirm", null, "\"v99\""), 412, "VERSION_CONFLICT");
	}

	@Test
	void eachCommandNeedsItsPermission() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		Session barista = staffAt(this.branch, "BARISTA");

		assertProblem(command(barista, orderId, "confirm", null, null), 403, "PERMISSION_DENIED");
		assertProblem(command(barista, orderId, "cancel", "{\"reasonCode\": \"CUSTOMER_REQUEST\"}", null), 403,
				"PERMISSION_DENIED");
		assertThat(command(this.manager, orderId, "confirm", null, null).getStatus()).isEqualTo(200);
		assertThat(command(barista, orderId, "start-preparing", null, null).getStatus()).as("BARISTA prepares")
			.isEqualTo(200);
		assertProblem(command(staffAt(staffBranch(), "MANAGER"), orderId, "mark-ready", null, null), 403,
				"BRANCH_SCOPE_DENIED");
	}

	@Test
	void cancellingAfterPreparingIsPrivilegedNeedsAReasonAndReleasesTheSlot() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 2);
		command(this.manager, orderId, "confirm", null, null);
		command(this.manager, orderId, "start-preparing", null, null);
		Session staff = staffAt(this.branch, "STAFF");

		assertProblem(command(this.manager, orderId, "cancel", "{}", null), 422, "CANCEL_REASON_REQUIRED");
		assertProblem(command(staff, orderId, "cancel", "{\"reasonCode\": \"OUT_OF_STOCK\", \"reason\": \"Hết sữa\"}",
				null), 403, "PERMISSION_DENIED");
		assertProblem(command(this.manager, orderId, "cancel", "{\"reasonCode\": \"OUT_OF_STOCK\"}", null), 422,
				"CANCEL_REASON_REQUIRED");

		MockHttpServletResponse cancelled = command(this.manager, orderId, "cancel",
				"{\"reasonCode\": \"OUT_OF_STOCK\", \"reason\": \"Hết sữa yến mạch\"}", null);

		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<String>read(cancelled.getContentAsString(), "$.status")).isEqualTo("CANCELLED");
		assertThat(JsonPath.<String>read(cancelled.getContentAsString(), "$.payment.settlementStatus"))
			.isEqualTo("CANCELLED");
		assertThat(slotUsage()).as("released as in T5").containsExactly(0L, 0L);
		assertThat(count("SELECT COUNT(*) FROM ord_order_status_history WHERE order_id = UUID_TO_BIN(?)"
				+ " AND to_status = 'CANCELLED' AND is_privileged = 1 AND reason = 'OUT_OF_STOCK'", orderId))
			.isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?)"
				+ " AND action = 'ORDER_CANCEL' AND source = 'BACKOFFICE_WEB'", orderId)).isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type IN ('OrderCancelled', 'OrderStatusChanged')", orderId)).isEqualTo(4);
		assertProblem(command(this.manager, orderId, "cancel", "{\"reasonCode\": \"OUT_OF_STOCK\"}", null), 409,
				"ORDER_INVALID_TRANSITION");
	}

	/** BE #151: the Staff cancel reasons are a fixed list (D3i, 2026-12-06). */
	@Test
	void aStaffCancelReasonMustBeOneOfTheList() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		assertProblem(command(this.manager, orderId, "cancel", "{\"reasonCode\": \"FREE_TEXT\"}", null), 400,
				"VALIDATION_FAILED");
		assertProblem(bulkCancel(List.of(orderId), "FREE_TEXT"), 400, "VALIDATION_FAILED");

		for (String reason : List.of("CUSTOMER_REQUEST", "OUT_OF_STOCK", "STORE_ISSUE", "OTHER")) {
			String each = placeOrder(this.customer, this.branch, 1);
			MockHttpServletResponse cancelled = command(this.manager, each, "cancel",
					"{\"reasonCode\": \"" + reason + "\"}", null);
			assertThat(cancelled.getStatus()).as(reason + ": " + cancelled.getContentAsString()).isEqualTo(200);
		}
	}

	private MockHttpServletResponse bulkCancel(List<String> orderIds, String reason) throws Exception {
		return perform(this.manager, post("/api/backoffice/v1/branches/" + this.branch + "/orders/bulk/cancel")
			.contentType(MediaType.APPLICATION_JSON)
			.header("Idempotency-Key", java.util.UUID.randomUUID().toString())
			.content("{\"orderIds\": [\"" + String.join("\", \"", orderIds) + "\"], \"reasonCode\": \"" + reason
					+ "\"}"));
	}

	@Test
	void aPendingOrderIsCancelledWithACodeOnly() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);

		MockHttpServletResponse cancelled = command(staffAt(this.branch, "STAFF"), orderId, "cancel",
				"{\"reasonCode\": \"CUSTOMER_REQUEST\"}", null);

		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);
		assertThat(row("SELECT cancel_reason_code, cancelled_by_actor_type FROM ord_order WHERE id = UUID_TO_BIN(?)",
				orderId))
			.containsEntry("cancel_reason_code", "CUSTOMER_REQUEST")
			.containsEntry("cancelled_by_actor_type", "USER");
		assertThat(slotUsage()).containsExactly(0L, 0L);
	}

	@Test
	void markingReadyByOverrideNeedsThePermissionAndAReason() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		command(this.manager, orderId, "confirm", null, null);
		command(this.manager, orderId, "start-preparing", null, null);

		assertProblem(command(staffAt(this.branch, "STAFF"), orderId, "mark-ready", "{\"override\": true, "
				+ "\"reason\": \"Khách chờ\"}", null), 403, "PERMISSION_DENIED");
		assertProblem(command(this.manager, orderId, "mark-ready", "{\"override\": true}", null), 400,
				"VALIDATION_FAILED");
		MockHttpServletResponse ready = command(this.manager, orderId, "mark-ready",
				"{\"override\": true, \"reason\": \"Khách chờ ở quầy\"}", null);

		assertThat(ready.getStatus()).as(ready.getContentAsString()).isEqualTo(200);
		assertThat(count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?)"
				+ " AND action = 'ORDER_READY_OVERRIDE'", orderId)).isEqualTo(1);
	}

	@Test
	void theCustomersSelfCancelPublishesTheStatusChangeToo() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);

		MockHttpServletResponse cancelled = perform(this.customer,
				post("/api/customer/v1/orders/" + orderId + "/cancel").contentType(MediaType.APPLICATION_JSON)
					.content("{\"reasonCode\": \"CHANGED_MIND\"}"));

		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'OrderStatusChanged'", orderId)).isEqualTo(1);
	}

	/** Concurrent commands on one Order: exactly one wins, the other sees the new status; the slot moves once. */
	@Test
	void concurrentCommandsNeverLeaveAWrongState() throws Exception {
		for (int round = 0; round < 3; round++) {
			String orderId = placeOrder(this.customer, this.branch, 1);
			command(this.manager, orderId, "confirm", null, null);
			command(this.manager, orderId, "start-preparing", null, null);
			tickAll(orderId);
			assertThat(command(this.manager, orderId, "mark-ready", null, null).getStatus()).isEqualTo(200);

			List<MockHttpServletResponse> responses = race(
					() -> command(this.manager, orderId, "complete", null, null),
					() -> command(this.manager, orderId, "cancel",
							"{\"reasonCode\": \"CUSTOMER_REQUEST\", \"reason\": \"Khách đổi ý\"}", null));

			assertThat(responses).as("round %d", round)
				.extracting(MockHttpServletResponse::getStatus)
				.containsExactlyInAnyOrder(200, 409);
			String status = (String) row("SELECT status FROM ord_order WHERE id = UUID_TO_BIN(?)", orderId)
				.get("status");
			assertThat(status).isIn("COMPLETED", "CANCELLED");
			long released = count("SELECT COUNT(*) FROM ful_capacity_claim WHERE order_id = UUID_TO_BIN(?)"
					+ " AND status = 'RELEASED'", orderId);
			assertThat(released).as("round %d: released only when cancelled", round)
				.isEqualTo("CANCELLED".equals(status) ? 1 : 0);
			assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
					+ " AND event_type = 'OrderStatusChanged'", orderId)).as("round %d", round).isEqualTo(4);
		}
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	private MockHttpServletResponse command(Session staff, String orderId, String command, String json, String ifMatch)
			throws Exception {
		MockHttpServletRequestBuilder request = post(
				"/api/backoffice/v1/branches/" + this.branch + "/orders/" + orderId + "/" + command)
			.contentType(MediaType.APPLICATION_JSON)
			.content((json != null) ? json : "{}");
		if (ifMatch != null) {
			request = request.header("If-Match", ifMatch);
		}
		return perform(staff, request);
	}

	/** Ticks every cup of the Order on the Barista Screen (BE #139). */
	private void tickAll(String orderId) throws Exception {
		List<java.util.Map<String, Object>> items = JsonPath.read(perform(this.manager,
				get("/api/backoffice/v1/branches/" + this.branch + "/orders/" + orderId)).getContentAsString(),
				"$.items");
		for (java.util.Map<String, Object> item : items) {
			for (int unit = 1; unit <= (Integer) item.get("quantity"); unit++) {
				MockHttpServletResponse ticked = perform(this.manager,
						post("/api/backoffice/v1/branches/" + this.branch + "/orders/" + orderId + "/checklist/items/"
								+ item.get("orderItemId") + "/units/" + unit + "/done"));
				assertThat(ticked.getStatus()).as(ticked.getContentAsString()).isEqualTo(204);
			}
		}
	}

	private java.util.UUID staffBranch() {
		return branchWithPickup(null);
	}

	private List<Long> slotUsage() {
		var usage = row("SELECT used_orders, used_items FROM ful_slot_capacity WHERE branch_id = UUID_TO_BIN(?)"
				+ " AND slot_date = ? AND slot_start_time = '09:30:00'", this.branch.toString(), DAY);
		return List.of(((Number) usage.get("used_orders")).longValue(), ((Number) usage.get("used_items")).longValue());
	}

	private interface Call {

		MockHttpServletResponse run() throws Exception;

	}

	private static List<MockHttpServletResponse> race(Call first, Call second) throws Exception {
		CountDownLatch start = new CountDownLatch(1);
		List<CompletableFuture<MockHttpServletResponse>> futures = new ArrayList<>();
		for (Call call : List.of(first, second)) {
			futures.add(CompletableFuture.supplyAsync(() -> {
				try {
					start.await(10, TimeUnit.SECONDS);
					return call.run();
				}
				catch (Exception ex) {
					throw new IllegalStateException(ex);
				}
			}));
		}
		start.countDown();
		List<MockHttpServletResponse> responses = new ArrayList<>();
		for (CompletableFuture<MockHttpServletResponse> future : futures) {
			responses.add(future.get(30, TimeUnit.SECONDS));
		}
		return responses;
	}

}
