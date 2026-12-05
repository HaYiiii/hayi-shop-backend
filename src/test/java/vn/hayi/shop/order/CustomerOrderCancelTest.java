package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;

/**
 * The Customer cancels their own Order (BE #125, API 04 §2, Order §7.6, AGGREGATE-MAP T5, Decision BA2), over the
 * fixture of {@link CustomerOrderTestSupport}.
 */
class CustomerOrderCancelTest extends CustomerOrderTestSupport {

	@Test
	void cancellingAPendingOrderReleasesTheSlotAndCancelsThePayment() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 2);
		assertThat(slotUsage(this.branch)).containsExactly(1L, 2L);

		MockHttpServletResponse cancelled = cancel(this.customer, orderId,
				"{\"reasonCode\": \"OTHER\", \"reasonText\": \"  Đổi lịch  \"}", null);

		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);
		String body = cancelled.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("CANCELLED");
		assertThat(JsonPath.<List<String>>read(body, "$.allowedActions")).as("no CANCEL any more").isEmpty();
		assertThat(JsonPath.<List<String>>read(body, "$.timeline[*].status")).containsExactly("PENDING", "CANCELLED");
		assertThat(JsonPath.<String>read(body, "$.payment.settlementStatus")).isEqualTo("CANCELLED");
		assertThat(cancelled.getHeader("ETag")).isEqualTo("\"v" + JsonPath.read(body, "$.version") + "\"");

		assertThat(slotUsage(this.branch)).as("the slot is free again").containsExactly(0L, 0L);
		assertThat(row("SELECT status, release_reason FROM ful_capacity_claim WHERE order_id = UUID_TO_BIN(?)",
				orderId))
			.containsEntry("status", "RELEASED")
			.containsEntry("release_reason", "CANCELLED");
		assertThat(row("SELECT settlement_status, cancelled_at IS NOT NULL AS stamped FROM pay_payment"
				+ " WHERE order_id = UUID_TO_BIN(?)", orderId))
			.containsEntry("settlement_status", "CANCELLED")
			.containsEntry("stamped", 1L);
		assertThat(row("SELECT status, cancel_reason_code, cancel_reason_text, cancelled_by_actor_type"
				+ " FROM ord_order WHERE id = UUID_TO_BIN(?)", orderId))
			.containsEntry("status", "CANCELLED")
			.containsEntry("cancel_reason_code", "OTHER")
			.containsEntry("cancel_reason_text", "Đổi lịch")
			.containsEntry("cancelled_by_actor_type", "USER");
		assertThat(count("SELECT COUNT(*) FROM ord_order_status_history WHERE order_id = UUID_TO_BIN(?)"
				+ " AND from_status = 'PENDING' AND to_status = 'CANCELLED' AND command = 'CancelOrder'"
				+ " AND reason = 'OTHER'", orderId)).isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'OrderCancelled'", orderId)).isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?)"
				+ " AND action = 'ORDER_CANCEL' AND source = 'CUSTOMER_WEB'", orderId)).isEqualTo(1);
	}

	@Test
	void theReleasedPlaceCanBeTakenByAnotherCustomer() throws Exception {
		UUID small = branchWithPickup(1);
		String mine = placeOrder(this.customer, small, 1);
		Customer other = signIn("Minh");
		add(other, small, 1);
		String theirs = order(small, preview(other, small), null);

		// Full at recompute is a blocking issue; SLOT_FULL is only the race at claim (API 03 §3).
		assertProblem(create(other, theirs, UUID.randomUUID()), 422, "CHECKOUT_BLOCKED");
		assertThat(cancel(this.customer, mine, "{\"reasonCode\": \"CHANGED_MIND\"}", null).getStatus())
			.isEqualTo(200);
		MockHttpServletResponse retried = create(other, order(small, preview(other, small), null), UUID.randomUUID());

		assertThat(retried.getStatus()).as(retried.getContentAsString()).isEqualTo(201);
		assertThat(slotUsage(small)).containsExactly(1L, 1L);
	}

	@Test
	void cancellingAgainOrTooLateIsRefusedAndReleasesNothingTwice() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		String other = placeOrder(this.customer, this.branch, 3);
		assertThat(cancel(this.customer, orderId, "{\"reasonCode\": \"CHANGED_MIND\"}", null).getStatus())
			.isEqualTo(200);

		assertProblem(cancel(this.customer, orderId, "{\"reasonCode\": \"CHANGED_MIND\"}", null), 409,
				"ORDER_SELF_CANCEL_NOT_ALLOWED");
		assertThat(slotUsage(this.branch)).as("only the first cancel gave its place back").containsExactly(1L, 3L);

		setState(other, "CONFIRMED", Instant.now().minus(1, ChronoUnit.MINUTES));
		assertProblem(cancel(this.customer, other, "{\"reasonCode\": \"CHANGED_MIND\"}", null), 409,
				"ORDER_SELF_CANCEL_NOT_ALLOWED");
		setState(other, "PREPARING", null);
		assertProblem(cancel(this.customer, other, "{\"reasonCode\": \"CHANGED_MIND\"}", null), 409,
				"ORDER_SELF_CANCEL_NOT_ALLOWED");
		setState(other, "CONFIRMED", Instant.now().plus(1, ChronoUnit.HOURS));
		assertThat(cancel(this.customer, other, "{\"reasonCode\": \"CHANGED_MIND\"}", null).getStatus())
			.as("CONFIRMED before the cutoff")
			.isEqualTo(200);
		assertThat(slotUsage(this.branch)).containsExactly(0L, 0L);
	}

	@Test
	void anotherCustomersOrderIsNotFoundAndStaysAsItWas() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		Customer other = signIn("Minh");

		assertProblem(cancel(other, orderId, "{\"reasonCode\": \"CHANGED_MIND\"}", null), 404, "ORDER_NOT_FOUND");
		assertThat(row("SELECT status FROM ord_order WHERE id = UUID_TO_BIN(?)", orderId))
			.containsEntry("status", "PENDING");
		assertThat(slotUsage(this.branch)).containsExactly(1L, 1L);
	}

	@Test
	void theReasonIsCheckedAndIfMatchIsOptionalButMustBeCurrent() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);

		assertProblem(cancel(this.customer, orderId, "{\"reasonCode\": \"TOO_SLOW\"}", null), 400,
				"VALIDATION_FAILED");
		assertProblem(cancel(this.customer, orderId, "{}", null), 400, "VALIDATION_FAILED");
		assertProblem(cancel(this.customer, orderId,
				"{\"reasonCode\": \"OTHER\", \"reasonText\": \"%s\"}".formatted("x".repeat(501)), null), 400,
				"VALIDATION_FAILED");
		String etag = perform(this.customer, get("/api/customer/v1/orders/" + orderId)).getHeader("ETag");
		assertProblem(cancel(this.customer, orderId, "{\"reasonCode\": \"OTHER\"}", "\"v99\""), 412,
				"VERSION_CONFLICT");
		assertThat(row("SELECT status FROM ord_order WHERE id = UUID_TO_BIN(?)", orderId))
			.containsEntry("status", "PENDING");

		MockHttpServletResponse cancelled = cancel(this.customer, orderId,
				"{\"reasonCode\": \"OTHER\", \"reasonText\": \"%s\"}".formatted("x".repeat(500)), etag);
		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isEqualTo(200);
	}

	/** PR #135 review: a cancel and a create in the same slot at once must not deadlock each other. */
	@Test
	void aCancelAndACreateInTheSameSlotAtOnceBothSucceed() throws Exception {
		Customer other = signIn("Minh");
		long items = 0;
		for (int round = 0; round < 3; round++) {
			String mine = placeOrder(this.customer, this.branch, 2);
			add(other, this.branch, 1);
			String theirs = order(this.branch, preview(other, this.branch), null);
			CountDownLatch start = new CountDownLatch(1);

			CompletableFuture<MockHttpServletResponse> cancelling = CompletableFuture.supplyAsync(() -> {
				await(start);
				return unchecked(() -> cancel(this.customer, mine, "{\"reasonCode\": \"CHANGED_MIND\"}", null));
			});
			CompletableFuture<MockHttpServletResponse> creating = CompletableFuture.supplyAsync(() -> {
				await(start);
				return unchecked(() -> create(other, theirs, UUID.randomUUID()));
			});
			start.countDown();
			MockHttpServletResponse cancelled = cancelling.get(30, TimeUnit.SECONDS);
			MockHttpServletResponse created = creating.get(30, TimeUnit.SECONDS);

			assertThat(cancelled.getStatus()).as("round %d: %s", round, cancelled.getContentAsString()).isEqualTo(200);
			assertThat(created.getStatus()).as("round %d: %s", round, created.getContentAsString()).isEqualTo(201);
			convertCart(JsonPath.read(created.getContentAsString(), "$.orderId"));
			items += 1;
			assertThat(slotUsage(this.branch)).as("round %d: only the new orders hold places", round)
				.containsExactly((long) round + 1, items);
		}
	}

	@Test
	void twoCancelsAtOnceCancelOnceAndReleaseOnce() throws Exception {
		for (int round = 0; round < 3; round++) {
			String orderId = placeOrder(this.customer, this.branch, 2);
			CountDownLatch start = new CountDownLatch(1);
			List<CompletableFuture<MockHttpServletResponse>> both = List.of(1, 2)
				.stream()
				.map(i -> CompletableFuture.supplyAsync(() -> {
					await(start);
					return unchecked(() -> cancel(this.customer, orderId, "{\"reasonCode\": \"CHANGED_MIND\"}", null));
				}))
				.toList();
			start.countDown();
			List<MockHttpServletResponse> responses = new ArrayList<>();
			for (CompletableFuture<MockHttpServletResponse> future : both) {
				responses.add(future.get(30, TimeUnit.SECONDS));
			}

			assertThat(responses).as("round %d", round)
				.extracting(MockHttpServletResponse::getStatus)
				.containsExactlyInAnyOrder(200, 409);
			MockHttpServletResponse loser = responses.stream()
				.filter(response -> response.getStatus() == 409)
				.findFirst()
				.orElseThrow();
			assertThat(JsonPath.<String>read(loser.getContentAsString(), "$.code")).as("waits, then sees CANCELLED")
				.isEqualTo("ORDER_SELF_CANCEL_NOT_ALLOWED");
			assertThat(slotUsage(this.branch)).as("round %d: released exactly once", round).containsExactly(0L, 0L);
		}
	}

	@Test
	void theSameIdempotencyKeyReplaysTheCancel() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		UUID key = UUID.randomUUID();

		MockHttpServletResponse first = perform(this.customer, cancelRequest(orderId, "{\"reasonCode\": \"OTHER\"}")
			.header("Idempotency-Key", key.toString()));
		MockHttpServletResponse second = perform(this.customer, cancelRequest(orderId, "{\"reasonCode\": \"OTHER\"}")
			.header("Idempotency-Key", key.toString()));

		assertThat(first.getStatus()).as(first.getContentAsString()).isEqualTo(200);
		assertThat(second.getStatus()).as(second.getContentAsString()).isEqualTo(200);
		assertThat(second.getHeader("Idempotent-Replayed")).isEqualTo("true");
		assertThat(second.getHeader("ETag")).isEqualTo(first.getHeader("ETag"));
		assertThat(second.getContentAsString()).isEqualTo(first.getContentAsString());
		assertThat(count("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?)"
				+ " AND action = 'ORDER_CANCEL'", orderId)).isEqualTo(1);
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	private MockHttpServletRequestBuilder cancelRequest(String orderId, String json) {
		return post("/api/customer/v1/orders/" + orderId + "/cancel").contentType(MediaType.APPLICATION_JSON)
			.content(json);
	}

	private interface Call {

		MockHttpServletResponse run() throws Exception;

	}

	private static MockHttpServletResponse unchecked(Call call) {
		try {
			return call.run();
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	private MockHttpServletResponse cancel(Customer customer, String orderId, String json, String ifMatch)
			throws Exception {
		MockHttpServletRequestBuilder request = post("/api/customer/v1/orders/" + orderId + "/cancel")
			.contentType(MediaType.APPLICATION_JSON)
			.content(json);
		if (ifMatch != null) {
			request = request.header("If-Match", ifMatch);
		}
		return perform(customer, request);
	}

	/** {@code used_orders}, {@code used_items} of the 09:30 slot on {@link #DAY}. */
	private List<Long> slotUsage(UUID branchId) {
		var usage = row("SELECT used_orders, used_items FROM ful_slot_capacity WHERE branch_id = UUID_TO_BIN(?)"
				+ " AND slot_date = ? AND slot_start_time = '09:30:00'", branchId.toString(), DAY);
		return List.of(((Number) usage.get("used_orders")).longValue(), ((Number) usage.get("used_items")).longValue());
	}

	/** Confirming and preparing come in later slices (S6); the state is set directly. */
	private void setState(String orderId, String status, Instant selfCancelDeadline) {
		this.jdbc.sql("UPDATE ord_order SET status = ?, self_cancel_deadline = ? WHERE id = UUID_TO_BIN(?)")
			.params(status, selfCancelDeadline, orderId)
			.update();
	}

}
