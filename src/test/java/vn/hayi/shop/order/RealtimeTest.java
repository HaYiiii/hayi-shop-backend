package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.servlet.http.Cookie;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MvcResult;

import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.platform.outbox.OutboxHandler;
import vn.hayi.shop.platform.outbox.OutboxMessage;
import vn.hayi.shop.platform.outbox.OutboxRelay;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.platform.realtime.RealtimeHub;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * The outbox relay and the SSE streams (BE #140, API 15 §4 and its "Quy tắc realtime", Decision G9), over the fixture
 * of {@link CustomerOrderTestSupport}. The scheduled relay is off in tests; each test drains it.
 */
class RealtimeTest extends CustomerOrderTestSupport {

	@Autowired
	RealtimeHub hub;

	@AfterEach
	void resetClock() {
		this.clock.reset();
	}

	@Test
	void aStatusChangeReachesItsBranchAndCustomerStreamsOnly() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		Session manager = staffAt(this.branch, "MANAGER");
		UUID otherBranch = branchWithPickup(null);
		Customer other = signIn("Minh");

		MvcResult branchStream = open(branchStream(manager, this.branch, null));
		MvcResult otherBranchStream = open(branchStream(staffAt(otherBranch, "MANAGER"), otherBranch, null));
		MvcResult customerStream = open(customerStream(this.customer, null));
		MvcResult otherCustomerStream = open(customerStream(other, null));

		MockHttpServletResponse confirmed = perform(manager,
				post("/api/backoffice/v1/branches/" + this.branch + "/orders/" + orderId + "/confirm")
					.contentType(MediaType.APPLICATION_JSON)
					.content("{}"));
		assertThat(confirmed.getStatus()).isEqualTo(200);
		drainUntilDispatched(orderId, 2);

		String branchEvents = branchStream.getResponse().getContentAsString();
		assertThat(branchEvents).contains("event:order.changed", orderId, "\"status\":\"CONFIRMED\"");
		assertThat(customerStream.getResponse().getContentAsString()).contains("event:order.changed", orderId,
				"\"status\":\"CONFIRMED\"");
		assertThat(otherBranchStream.getResponse().getContentAsString()).doesNotContain(orderId);
		assertThat(otherCustomerStream.getResponse().getContentAsString()).doesNotContain(orderId);
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_delivery d JOIN evt_outbox_event e ON e.id = d.event_id"
				+ " WHERE e.aggregate_id = UUID_TO_BIN(?) AND d.handler_name = 'order.Realtime'"
				+ " AND d.status = 'PROCESSED'", orderId))
			.as("OrderCreated (relayed when placed, before the streams opened) and OrderStatusChanged")
			.isEqualTo(2);
	}

	@Test
	void aPaymentStaffSettledReachesItsBranchAndCustomerStreams() throws Exception {
		String orderId = placeOrder(this.customer, this.branch, 1);
		String paymentId = this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM pay_payment WHERE order_id = UUID_TO_BIN(?)")
			.param(orderId)
			.query(String.class)
			.single();
		Session manager = staffAt(this.branch, "MANAGER");
		MvcResult branchStream = open(branchStream(manager, this.branch, null));
		MvcResult customerStream = open(customerStream(this.customer, null));
		MvcResult otherCustomerStream = open(customerStream(signIn("Lan"), null));

		MockHttpServletResponse collected = perform(manager,
				post("/api/backoffice/v1/branches/" + this.branch + "/payments/" + paymentId + "/collect")
					.header("Idempotency-Key", UUID.randomUUID().toString())
					.contentType(MediaType.APPLICATION_JSON)
					.content("{\"method\": \"PAY_AT_STORE\", \"amount\": 10000}"));
		assertThat(collected.getStatus()).as(collected.getContentAsString()).isEqualTo(200);
		for (int pass = 0; pass < 200 && count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id ="
				+ " UUID_TO_BIN(?) AND status = 'DISPATCHED'", paymentId) == 0; pass++) {
			this.relay.drain();
		}

		assertThat(branchStream.getResponse().getContentAsString()).contains("event:payment.changed", orderId,
				paymentId, "\"settlementStatus\":\"PARTIALLY_PAID\"");
		assertThat(customerStream.getResponse().getContentAsString()).contains("event:payment.changed", orderId);
		assertThat(otherCustomerStream.getResponse().getContentAsString()).doesNotContain(orderId);
	}

	@Test
	void stoppingTheAppClosesOpenStreamsBeforeTheGracefulShutdown() throws Exception {
		Session manager = staffAt(this.branch, "MANAGER");
		MvcResult stream = open(branchStream(manager, this.branch, null));
		assertThat(this.hub.listeners(RealtimeHub.Channel.branch(this.branch))).isPositive();

		int closed = this.hub.closeAll();

		assertThat(closed).isPositive();
		assertThat(this.hub.listeners(RealtimeHub.Channel.branch(this.branch))).isZero();
		// Throws when the async request is still open after 5 s; a completed SSE stream has no result value.
		org.assertj.core.api.Assertions.assertThatCode(() -> stream.getAsyncResult(5_000))
			.as("the async request ends, so nothing waits for it")
			.doesNotThrowAnyException();
	}

	@Test
	void aReconnectWithLastEventIdGetsWhatItMissed() throws Exception {
		Session manager = staffAt(this.branch, "MANAGER");
		String first = placeOrder(this.customer, this.branch, 1);
		drainUntilDispatched(first, 1);
		String firstEventId = eventIds(first).getFirst();
		String second = placeOrder(this.customer, this.branch, 1);
		drainUntilDispatched(second, 1);

		MvcResult resumed = open(branchStream(manager, this.branch, firstEventId));

		String events = resumed.getResponse().getContentAsString();
		assertThat(events).contains(second).doesNotContain(first);

		// Review of PR #148: an id no longer (or never) buffered asks the client to reload.
		MvcResult unknown = open(branchStream(manager, this.branch, UuidV7.generate().toString()));
		assertThat(unknown.getResponse().getContentAsString()).contains("event:reset").doesNotContain(second);
	}

	@Test
	void theCustomerStreamNeedsASignedInCustomerAndTheBranchStreamItsScope() throws Exception {
		UUID otherBranch = branchWithPickup(null);

		MockHttpServletResponse anonymous = this.mvc.perform(get("/api/customer/v1/events")).andReturn().getResponse();
		assertThat(anonymous.getStatus()).isEqualTo(401);
		MockHttpServletResponse outOfScope = perform(staffAt(otherBranch, "MANAGER"),
				get("/api/backoffice/v1/branches/" + this.branch + "/events"));
		assertProblem(outOfScope, 403, "BRANCH_SCOPE_DENIED");
	}

	@Test
	void aFailingHandlerIsRetriedWithBackoffThenDeadLettered() throws Exception {
		String type = "TestEvent" + UUID.randomUUID().toString().substring(0, 8);
		UUID eventId = insertEvent(type);
		AtomicInteger calls = new AtomicInteger();
		AtomicInteger failuresLeft = new AtomicInteger(2);
		OutboxRelay flaky = new OutboxRelay(this.jdbc, List.of(handler(type, message -> {
			calls.incrementAndGet();
			if (failuresLeft.getAndDecrement() > 0) {
				throw new IllegalStateException("subscriber down");
			}
		})), this.clock);

		flaky.drain();
		assertThat(delivery(eventId)).isEqualTo("FAILED");
		flaky.drain();
		assertThat(calls).as("not before its backoff").hasValue(1);
		this.clock.advance(Duration.ofSeconds(3));
		flaky.drain();
		this.clock.advance(Duration.ofSeconds(5));
		flaky.drain();

		assertThat(calls).hasValue(3);
		assertThat(delivery(eventId)).isEqualTo("PROCESSED");
		assertThat(eventStatus(eventId)).isEqualTo("DISPATCHED");

		UUID doomed = insertEvent(type);
		OutboxRelay broken = new OutboxRelay(this.jdbc, List.of(handler(type, message -> {
			throw new IllegalStateException("always");
		})), this.clock);
		for (int attempt = 0; attempt < 12; attempt++) {
			broken.drain();
			this.clock.advance(Duration.ofMinutes(6));
		}
		assertThat(delivery(doomed)).isEqualTo("DEAD_LETTER");
		assertThat(eventStatus(doomed)).isEqualTo("DEAD_LETTER");
		assertThat(count("SELECT attempt_count FROM evt_outbox_delivery WHERE event_id = UUID_TO_BIN(?)",
				doomed.toString())).isEqualTo(10);
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder branchStream(Session staff,
			UUID branchId, String lastEventId) {
		var request = get("/api/backoffice/v1/branches/" + branchId + "/events").accept(MediaType.TEXT_EVENT_STREAM)
			.cookie(new Cookie("hy_b_at", staff.access()));
		return (lastEventId != null) ? request.header("Last-Event-ID", lastEventId) : request;
	}

	private org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder customerStream(Customer customer,
			String lastEventId) {
		var request = get("/api/customer/v1/events").accept(MediaType.TEXT_EVENT_STREAM)
			.cookie(new Cookie("hy_c_at", customer.access()));
		return (lastEventId != null) ? request.header("Last-Event-ID", lastEventId) : request;
	}

	private MvcResult open(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request)
			throws Exception {
		return this.mvc.perform(request).andExpect(request().asyncStarted()).andReturn();
	}

	/** Drains until the Order's {@code expected} events are dispatched (other tests may have left a backlog). */
	private void drainUntilDispatched(String orderId, int expected) {
		for (int pass = 0; pass < 200; pass++) {
			this.relay.drain();
			if (count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
					+ " AND event_type IN ('OrderCreated', 'OrderStatusChanged') AND status = 'DISPATCHED'",
					orderId) >= expected) {
				return;
			}
		}
		throw new AssertionError("Events of Order " + orderId + " were not dispatched");
	}

	private List<String> eventIds(String orderId) {
		return this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " ORDER BY occurred_at, id")
			.param(orderId)
			.query(String.class)
			.list();
	}

	private UUID insertEvent(String type) {
		UUID id = UuidV7.generate();
		this.jdbc.sql("""
				INSERT INTO evt_outbox_event (id, event_type, source_module, payload, status, occurred_at)
				VALUES (?, ?, 'test', '{}', 'PENDING', ?)
				""").params(UuidBinary.toBytes(id), type, Instant.EPOCH.plusSeconds(1)).update();
		return id;
	}

	private String delivery(UUID eventId) {
		return this.jdbc.sql("SELECT status FROM evt_outbox_delivery WHERE event_id = ?")
			.param(UuidBinary.toBytes(eventId))
			.query(String.class)
			.single();
	}

	private String eventStatus(UUID eventId) {
		return this.jdbc.sql("SELECT status FROM evt_outbox_event WHERE id = ?")
			.param(UuidBinary.toBytes(eventId))
			.query(String.class)
			.single();
	}

	private static OutboxHandler handler(String type, java.util.function.Consumer<OutboxMessage> body) {
		return new OutboxHandler() {

			@Override
			public String name() {
				return "test.Handler";
			}

			@Override
			public boolean handles(String eventType) {
				return type.equals(eventType);
			}

			@Override
			public void handle(OutboxMessage message) {
				body.accept(message);
			}

		};
	}

}
