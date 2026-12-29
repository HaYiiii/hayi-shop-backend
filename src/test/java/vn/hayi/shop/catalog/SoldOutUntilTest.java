package vn.hayi.shop.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.catalog.application.SoldOutReopenService;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.platform.outbox.OutboxRelay;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.platform.realtime.RealtimeHub;

/**
 * Timed sold-out: {@code SOLD_OUT_UNTIL}, {@code EXTEND} and the reopen job at all three levels (API 08 §3, Catalog
 * §5.6, Decision F, AD5, BE #217). The Customer's checkout through it: {@link SoldOutCheckoutTest}.
 */
class SoldOutUntilTest extends BranchMenuTestSupport {

	@Autowired
	SoldOutReopenService reopen;

	@Autowired
	OutboxRelay relay;

	@MockitoSpyBean
	RealtimeHub hub;

	// --- actions ------------------------------------------------------------------------------------------------

	@Test
	void soldOutUntilStopsTheTargetUntilThatTime() throws Exception {
		Session barista = staff("BARISTA");
		Product latte = listedProduct(30000);
		Instant until = in(Duration.ofHours(2));

		String body = timed(barista, "SOLD_OUT_UNTIL", product(latte), "Hết matcha", until);

		assertThat(JsonPath.<String>read(body, "$.state")).isEqualTo("SOLD_OUT");
		assertThat(Instant.parse(JsonPath.read(body, "$.soldOutUntil"))).isEqualTo(until);
		assertThat(JsonPath.<String>read(body, "$.reason")).isEqualTo("Hết matcha");
		assertThat(audits(listingId(latte), "SOLD_OUT_ACTION")).isEqualTo(1);
		String reopened = soldOutAction(barista, "REOPEN_NOW", product(latte), null);
		assertThat(JsonPath.<Object>read(reopened, "$.soldOutUntil")).as("REOPEN_NOW clears it").isNull();
	}

	@Test
	void untilMustBeInTheFutureAndOnlyWithTheTimedActions() throws Exception {
		Session barista = staff("BARISTA");
		Product latte = listedProduct(30000);

		assertProblem(postSoldOutAction(barista, "SOLD_OUT_UNTIL", product(latte), null, in(Duration.ofMinutes(-1))),
				422, "SOLD_OUT_UNTIL_IN_PAST");
		assertProblem(postSoldOutAction(barista, "SOLD_OUT_UNTIL", product(latte), null, this.clock.instant()), 422,
				"SOLD_OUT_UNTIL_IN_PAST");
		assertProblem(postSoldOutAction(barista, "SOLD_OUT_UNTIL", product(latte), null, null), 400,
				"VALIDATION_FAILED");
		assertProblem(postSoldOutAction(barista, "SOLD_OUT_NOW", product(latte), null, in(Duration.ofHours(1))), 400,
				"VALIDATION_FAILED");
		assertThat(state(latte)).isEqualTo("AVAILABLE");
		assertThat(audits(listingId(latte), "SOLD_OUT_ACTION")).isZero();
	}

	@Test
	void anUntilPastWhatCanBeStoredIsInvalid() throws Exception {
		Product latte = listedProduct(30000);

		MockHttpServletResponse response = postSoldOutAction(staff("BARISTA"), "SOLD_OUT_UNTIL", product(latte), null,
				Instant.parse("+12000-01-01T00:00:00Z"));

		assertProblem(response, 400, "VALIDATION_FAILED");
		assertThat(response.getContentAsString()).contains("until");
		assertThat(state(latte)).isEqualTo("AVAILABLE");
	}

	@Test
	void extendMovesTheEndAndKeepsTheReasonUnlessANewOneIsGiven() throws Exception {
		Session barista = staff("BARISTA");
		Product latte = listedProduct(30000);
		timed(barista, "SOLD_OUT_UNTIL", product(latte), "Hết matcha", in(Duration.ofHours(1)));
		Instant later = in(Duration.ofHours(3));

		String extended = timed(barista, "EXTEND", product(latte), null, later);

		assertThat(JsonPath.<String>read(extended, "$.state")).isEqualTo("SOLD_OUT");
		assertThat(Instant.parse(JsonPath.read(extended, "$.soldOutUntil"))).isEqualTo(later);
		assertThat(JsonPath.<String>read(extended, "$.reason")).isEqualTo("Hết matcha");
		String renamed = timed(barista, "EXTEND", product(latte), "Máy xay hỏng", in(Duration.ofHours(4)));
		assertThat(JsonPath.<String>read(renamed, "$.reason")).isEqualTo("Máy xay hỏng");
		assertProblem(postSoldOutAction(barista, "EXTEND", product(latte), null, in(Duration.ofMinutes(-5))), 422,
				"SOLD_OUT_UNTIL_IN_PAST");
	}

	@Test
	void onlyATargetSoldOutUntilATimeCanBeExtended() throws Exception {
		Session barista = staff("BARISTA");
		Product available = listedProduct(30000);
		Product soldOutNow = listedProduct(30000);
		Product paused = listedProduct(30000);
		seedListing(soldOutNow.id(), "SOLD_OUT");
		seedListing(paused.id(), "PAUSED");

		for (Product target : new Product[] { available, soldOutNow, paused }) {
			assertProblem(postSoldOutAction(barista, "EXTEND", product(target), null, in(Duration.ofHours(1))), 422,
					"SOLD_OUT_TARGET_INVALID");
		}
	}

	@Test
	void aSizeAndAnOptionCanBeSoldOutUntilATime() throws Exception {
		Session barista = staff("BARISTA");
		Product latte = listedProduct(30000, 40000);
		Group milk = group(1, "SINGLE", 2);
		attach(latte.id(), milk.id());
		Instant until = in(Duration.ofMinutes(30));

		String size = timed(barista, "SOLD_OUT_UNTIL", variant(latte, latte.variants().get(1)), null, until);
		String option = timed(barista, "SOLD_OUT_UNTIL", option(milk.items().getFirst()), null, until);

		assertThat(Instant.parse(JsonPath.read(size, "$.soldOutUntil"))).isEqualTo(until);
		assertThat(Instant.parse(JsonPath.read(option, "$.soldOutUntil"))).isEqualTo(until);
		assertThat(JsonPath.<String>read(option, "$.state")).isEqualTo("SOLD_OUT");
	}

	// --- reopen job ---------------------------------------------------------------------------------------------

	@Test
	void theJobReopensDueStopsAtAllThreeLevelsAsTheJob() throws Exception {
		Session barista = staff("BARISTA");
		Product latte = listedProduct(30000, 40000);
		Product later = listedProduct(30000);
		Group milk = group(1, "SINGLE", 2);
		attach(latte.id(), milk.id());
		String size = latte.variants().get(1);
		String item = milk.items().getFirst();
		timed(barista, "SOLD_OUT_UNTIL", product(latte), "Hết matcha", in(Duration.ofMinutes(2)));
		timed(barista, "SOLD_OUT_UNTIL", variant(latte, size), null, in(Duration.ofMinutes(2)));
		timed(barista, "SOLD_OUT_UNTIL", option(item), null, in(Duration.ofMinutes(2)));
		timed(barista, "SOLD_OUT_UNTIL", product(later), null, in(Duration.ofHours(2)));
		this.reopen.run();
		assertThat(state(latte)).as("not due yet").isEqualTo("SOLD_OUT");

		this.clock.advance(Duration.ofMinutes(3));
		SoldOutReopenService.Result result = this.reopen.run();

		assertThat(result.products()).isGreaterThanOrEqualTo(1);
		assertThat(result.variants()).isGreaterThanOrEqualTo(1);
		assertThat(result.optionItems()).isGreaterThanOrEqualTo(1);
		assertThat(state(latte)).isEqualTo("AVAILABLE");
		assertThat(column(latte, "sold_out_until")).isNull();
		assertThat(column(latte, "state_reason")).as("the stop's reason ends with it").isNull();
		assertThat(variantState(latte, size)).isEqualTo("AVAILABLE");
		assertThat(optionState(item)).isEqualTo("AVAILABLE");
		assertThat(state(later)).as("still before its time").isEqualTo("SOLD_OUT");
		assertThat(jobAudits(listingId(latte))).as("product and size, as the job").isEqualTo(2);
		assertThat(jobAudits(item)).isEqualTo(1);
		assertThat(events(listingId(latte))).as("two actions, then product and size").isEqualTo(4);
		assertThat(events(item)).isEqualTo(2);
		assertThat(this.reopen.run().optionItems()).as("nothing left to do for this option").isZero();
		assertThat(jobAudits(item)).isEqualTo(1);
	}

	@Test
	void theReopenOfASizeAndAnOptionIsSignalledWithTheStateAtRelayTime() throws Exception {
		Session barista = staff("BARISTA");
		Product latte = listedProduct(30000, 40000);
		Group milk = group(1, "SINGLE", 2);
		attach(latte.id(), milk.id());
		String size = latte.variants().get(1);
		String item = milk.items().getFirst();
		timed(barista, "SOLD_OUT_UNTIL", variant(latte, size), null, in(Duration.ofMinutes(5)));
		timed(barista, "SOLD_OUT_UNTIL", option(item), null, in(Duration.ofMinutes(5)));
		this.clock.advance(Duration.ofMinutes(6));
		this.reopen.run();

		this.relay.deliver(UUID.fromString(lastEvent(listingId(latte))));
		this.relay.deliver(UUID.fromString(lastEvent(item)));

		RealtimeHub.Channel channel = RealtimeHub.Channel.branch(UUID.fromString(this.branch));
		verify(this.hub).publish(eq(channel),
				argThat(event -> event.name().equals("soldout.changed") && event.data().toString().contains(size)
						&& event.data().toString().contains("targetType=VARIANT")
						&& event.data().toString().contains("state=AVAILABLE")));
		verify(this.hub).publish(eq(channel),
				argThat(event -> event.name().equals("soldout.changed") && event.data().toString().contains(item)
						&& event.data().toString().contains("targetType=OPTION_ITEM")
						&& event.data().toString().contains("state=AVAILABLE")));
	}

	@Test
	void aDueStopOffSaleIsNoLongerHeldSoListingItAgainPutsItOnSale() throws Exception {
		Session barista = staff("BARISTA");
		Product latte = listedProduct(30000);
		timed(barista, "SOLD_OUT_UNTIL", product(latte), null, in(Duration.ofMinutes(2)));
		unlist(latte.id());
		assertThat(column(latte, "held_state")).isEqualTo("SOLD_OUT");

		this.clock.advance(Duration.ofMinutes(3));
		this.reopen.run();

		assertThat(state(latte)).isEqualTo("NOT_AVAILABLE");
		assertThat(column(latte, "held_state")).isNull();
		assertThat(column(latte, "sold_out_until")).isNull();
		relist(latte);
		assertThat(state(latte)).isEqualTo("AVAILABLE");
	}

	@Test
	void aRowThatFailsIsSkippedAndTheOthersStillReopen() throws Exception {
		Session barista = staff("BARISTA");
		Product broken = listedProduct(30000);
		Group milk = group(0, "SINGLE", 1);
		String item = milk.items().getFirst();
		timed(barista, "SOLD_OUT_UNTIL", product(broken), null, in(Duration.ofMinutes(2)));
		timed(barista, "SOLD_OUT_UNTIL", option(item), null, in(Duration.ofMinutes(2)));
		this.jdbc.sql("UPDATE cat_branch_product_listing SET availability_state = 'BROKEN' WHERE id = UUID_TO_BIN(?)")
			.param(listingId(broken))
			.update();
		this.clock.advance(Duration.ofMinutes(3));

		try {
			this.reopen.run();

			assertThat(optionState(item)).as("options come after listings and still reopen").isEqualTo("AVAILABLE");
			assertThat(state(broken)).isEqualTo("BROKEN");
		}
		finally {
			this.jdbc.sql("UPDATE cat_branch_product_listing SET availability_state = 'AVAILABLE', sold_out_until = NULL"
					+ " WHERE id = UUID_TO_BIN(?)").param(listingId(broken)).update();
		}
	}

	@Test
	void aStaffActionAfterTheTimedStopIsKept() throws Exception {
		Session barista = staff("BARISTA");
		Product latte = listedProduct(30000);
		timed(barista, "SOLD_OUT_UNTIL", product(latte), null, in(Duration.ofMinutes(2)));
		soldOutAction(barista, "PAUSE", product(latte), "Bảo trì");

		this.clock.advance(Duration.ofMinutes(3));
		this.reopen.run();

		assertThat(state(latte)).isEqualTo("PAUSED");
		assertThat(jobAudits(listingId(latte))).isZero();
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	@AfterEach
	void resetClock() {
		this.clock.reset();
	}

	private String timed(Session staff, String action, String target, String reason, Instant until)
			throws Exception {
		MockHttpServletResponse response = postSoldOutAction(staff, action, target, reason, until);
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
		return response.getContentAsString();
	}

	/** A time from the app clock, in whole milliseconds so it reads back equal. */
	private Instant in(Duration duration) {
		return this.clock.instant().plus(duration).truncatedTo(ChronoUnit.MILLIS);
	}

	private Session staff(String role) {
		UUID userId = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(userId, UUID.fromString(this.branch), role);
		return this.fixtures.openSession(userId);
	}

	private Product listedProduct(long... prices) throws Exception {
		Product product = product(category(null), prices);
		list(product.id());
		return product;
	}

	private void relist(Product product) throws Exception {
		MockHttpServletResponse listed = this.auth.perform(
				put("/api/backoffice/v1/branches/" + this.branch + "/listings/" + product.id())
					.contentType(MediaType.APPLICATION_JSON)
					.header("If-Match", "\"v" + column(product, "version") + "\"")
					.content("{\"availabilityState\": \"AVAILABLE\"}"),
				this.admin, true);
		assertThat(listed.getStatus()).as(listed.getContentAsString()).isEqualTo(200);
	}

	private static String product(Product product) {
		return "{\"type\": \"PRODUCT\", \"id\": \"" + product.id() + "\"}";
	}

	private static String variant(Product product, String variantId) {
		return "{\"type\": \"VARIANT\", \"id\": \"" + variantId + "\", \"productId\": \"" + product.id() + "\"}";
	}

	private static String option(String itemId) {
		return "{\"type\": \"OPTION_ITEM\", \"id\": \"" + itemId + "\"}";
	}

	private String listingId(Product product) {
		return this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM cat_branch_product_listing WHERE branch_id = ?"
				+ " AND product_id = UUID_TO_BIN(?)")
			.params(UuidBinary.toBytes(UUID.fromString(this.branch)), product.id())
			.query(String.class)
			.single();
	}

	private String state(Product product) {
		return column(product, "availability_state");
	}

	private String column(Product product, String column) {
		return this.jdbc.sql("SELECT CAST(" + column + " AS CHAR) FROM cat_branch_product_listing WHERE id = UUID_TO_BIN(?)")
			.param(listingId(product))
			.query(String.class)
			.optional()
			.orElse(null);
	}

	private String variantState(Product product, String variantId) {
		return this.jdbc.sql("SELECT availability_state FROM cat_branch_variant_listing WHERE listing_id = UUID_TO_BIN(?)"
				+ " AND variant_id = UUID_TO_BIN(?)").params(listingId(product), variantId).query(String.class).single();
	}

	private String optionState(String itemId) {
		return this.jdbc.sql("SELECT availability_state FROM cat_branch_option_item_listing WHERE branch_id = ?"
				+ " AND option_item_id = UUID_TO_BIN(?)")
			.params(UuidBinary.toBytes(UUID.fromString(this.branch)), itemId)
			.query(String.class)
			.single();
	}

	private long audits(String entityId, String action) {
		return this.jdbc.sql("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?) AND action = ?")
			.params(entityId, action)
			.query(Long.class)
			.single();
	}

	private long jobAudits(String entityId) {
		return this.jdbc.sql("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?)"
				+ " AND action = 'SOLD_OUT_EXPIRED' AND actor_type = 'JOB' AND actor_job_name = 'sold-out-reopen'"
				+ " AND source = 'JOB'").param(entityId).query(Long.class).single();
	}

	private long events(String aggregateId) {
		return this.jdbc.sql("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'SoldOutChanged'").param(aggregateId).query(Long.class).single();
	}

	private String lastEvent(String aggregateId) {
		return this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'SoldOutChanged' ORDER BY id DESC LIMIT 1")
			.param(aggregateId)
			.query(String.class)
			.single();
	}

}
