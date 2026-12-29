package vn.hayi.shop.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.platform.outbox.OutboxRelay;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.platform.realtime.RealtimeHub;

/**
 * Staff mark a Product, a size or an option sold out, paused or back on sale at their Branch (API 08 §3, Staff Ops
 * §16.7, Decision F, AD5, AH3, G4, BE #215). How the menu, the detail and the cart see it: {@link PublicMenuTest}.
 */
class SoldOutActionTest extends BranchMenuTestSupport {

	@Autowired
	OutboxRelay relay;

	@MockitoSpyBean
	RealtimeHub hub;

	// --- each action on each target, audited and signalled ------------------------------------------------------

	@Test
	void aBaristaStopsAndReopensAProduct() throws Exception {
		UUID baristaId = staffAt(UUID.fromString(this.branch), "BARISTA");
		Session barista = this.fixtures.openSession(baristaId);
		Product latte = listedProduct(30000);

		String soldOut = soldOutAction(barista, "SOLD_OUT_NOW", product(latte), "Hết matcha");
		assertThat(JsonPath.<String>read(soldOut, "$.state")).isEqualTo("SOLD_OUT");
		assertThat(JsonPath.<String>read(soldOut, "$.reason")).isEqualTo("Hết matcha");
		assertThat(JsonPath.<String>read(soldOut, "$.changedByUserId")).isEqualTo(baristaId.toString());
		assertThat(JsonPath.<String>read(soldOut, "$.target.type")).isEqualTo("PRODUCT");
		assertThat(JsonPath.<List<Object>>read(soldOut, "$.affectedProducts")).as("a Product is affected directly")
			.isEmpty();
		assertThat(JsonPath.<String>read(soldOutAction(barista, "PAUSE", product(latte), null), "$.state"))
			.isEqualTo("PAUSED");
		String reopened = soldOutAction(barista, "REOPEN_NOW", product(latte), null);
		assertThat(JsonPath.<String>read(reopened, "$.state")).isEqualTo("AVAILABLE");
		assertThat(JsonPath.<Object>read(reopened, "$.reason")).isNull();

		assertThat(audits(listingId(latte), "SOLD_OUT_ACTION")).isEqualTo(3);
		assertThat(events(listingId(latte))).isEqualTo(3);
		Map<String, Object> audit = this.jdbc.sql("""
				SELECT BIN_TO_UUID(branch_id) AS branch, old_value, new_value FROM aud_audit_log
				WHERE entity_id = UUID_TO_BIN(?) AND action = 'SOLD_OUT_ACTION' ORDER BY occurred_at LIMIT 1
				""").param(listingId(latte)).query().singleRow();
		assertThat(audit.get("branch")).isEqualTo(this.branch);
		assertThat(audit.get("old_value").toString()).contains("\"state\": \"AVAILABLE\"");
		assertThat(audit.get("new_value").toString()).contains("\"action\": \"SOLD_OUT_NOW\"", "\"state\": \"SOLD_OUT\"",
				"Hết matcha");
	}

	@Test
	void aSizeWithoutAnOverrideGetsOneAndItsProductIsAffectedWhenNoSizeIsLeft() throws Exception {
		Session barista = staff("BARISTA");
		Product single = listedProduct(30000);
		Product two = listedProduct(30000, 40000);

		String body = soldOutAction(barista, "SOLD_OUT_NOW", variant(single, single.variants().getFirst()), null);

		assertThat(JsonPath.<String>read(body, "$.state")).isEqualTo("SOLD_OUT");
		assertThat(JsonPath.<String>read(body, "$.target.productId")).isEqualTo(single.id());
		assertThat(JsonPath.<List<String>>read(body, "$.affectedProducts[*].productId")).containsExactly(single.id());
		assertThat(JsonPath.<List<String>>read(body, "$.affectedProducts[*].cause"))
			.containsExactly("ALL_VARIANTS_UNAVAILABLE");
		String paused = soldOutAction(barista, "PAUSE", variant(two, two.variants().getFirst()), null);
		assertThat(JsonPath.<String>read(paused, "$.state")).isEqualTo("PAUSED");
		assertThat(JsonPath.<List<Object>>read(paused, "$.affectedProducts")).as("the other size is still on sale")
			.isEmpty();
		String reopened = soldOutAction(barista, "REOPEN_NOW", variant(two, two.variants().getFirst()), null);
		assertThat(JsonPath.<String>read(reopened, "$.state")).isEqualTo("AVAILABLE");
		assertThat(audits(listingId(single), "SOLD_OUT_ACTION")).isEqualTo(1);
		assertThat(audits(listingId(two), "SOLD_OUT_ACTION")).isEqualTo(2);
	}

	@Test
	void anOptionStopsEveryProductWhoseRequiredGroupItLeavesUnsatisfiable() throws Exception {
		Session barista = staff("BARISTA");
		Group milk = group(1, "SINGLE", 1);
		Product onMenu = listedProduct(30000);
		Product alreadyOut = listedProduct(30000);
		Product elsewhere = product(category(null), 30000);
		attach(onMenu.id(), milk.id());
		attach(alreadyOut.id(), milk.id());
		attach(elsewhere.id(), milk.id());
		seedListing(alreadyOut.id(), "SOLD_OUT");
		String item = milk.items().getFirst();

		String body = soldOutAction(barista, "SOLD_OUT_NOW", option(item), "Hết sữa yến mạch");

		assertThat(JsonPath.<String>read(body, "$.state")).isEqualTo("SOLD_OUT");
		assertThat(JsonPath.<List<String>>read(body, "$.affectedProducts[*].productId"))
			.as("on the menu and not already stopped by its own listing").containsExactly(onMenu.id());
		assertThat(JsonPath.<List<String>>read(body, "$.affectedProducts[*].cause"))
			.containsExactly("REQUIRED_OPTION_GROUP_UNSATISFIABLE");
		assertThat(JsonPath.<String>read(soldOutAction(barista, "PAUSE", option(item), null), "$.state"))
			.isEqualTo("PAUSED");
		String reopened = soldOutAction(barista, "REOPEN_NOW", option(item), null);
		assertThat(JsonPath.<String>read(reopened, "$.state")).isEqualTo("AVAILABLE");
		assertThat(JsonPath.<List<Object>>read(reopened, "$.affectedProducts")).isEmpty();
		assertThat(audits(item, "SOLD_OUT_ACTION")).isEqualTo(3);
		assertThat(events(item)).isEqualTo(3);
	}

	@Test
	void reopeningASizeWithoutAnOverrideWritesNothing() throws Exception {
		Product latte = listedProduct(30000, 40000);
		long version = listingVersion(latte);

		String body = soldOutAction(staff("BARISTA"), "REOPEN_NOW", variant(latte, latte.variants().get(1)), null);

		assertThat(JsonPath.<String>read(body, "$.state")).isEqualTo("AVAILABLE");
		assertThat(listingVersion(latte)).isEqualTo(version);
		assertThat(this.jdbc.sql("SELECT COUNT(*) FROM cat_branch_variant_listing WHERE listing_id = UUID_TO_BIN(?)")
			.param(listingId(latte))
			.query(Long.class)
			.single()).as("no override created").isZero();
		assertThat(audits(listingId(latte), "SOLD_OUT_ACTION")).isZero();
		assertThat(events(listingId(latte))).isZero();
	}

	@Test
	void theSameActionAgainWritesNothing() throws Exception {
		Session barista = staff("BARISTA");
		Product latte = listedProduct(30000);
		soldOutAction(barista, "SOLD_OUT_NOW", product(latte), "Hết");
		long version = listingVersion(latte);

		soldOutAction(barista, "SOLD_OUT_NOW", product(latte), "Hết");

		assertThat(listingVersion(latte)).isEqualTo(version);
		assertThat(audits(listingId(latte), "SOLD_OUT_ACTION")).isEqualTo(1);
		assertThat(events(listingId(latte))).isEqualTo(1);
		soldOutAction(barista, "SOLD_OUT_NOW", product(latte), "Hết matcha");
		assertThat(audits(listingId(latte), "SOLD_OUT_ACTION")).as("a new reason is a change").isEqualTo(2);
	}

	@Test
	void theChangeIsSignalledOnTheBranchStreamWithTheStateAtRelayTime() throws Exception {
		Session barista = staff("BARISTA");
		Product latte = listedProduct(30000);
		soldOutAction(barista, "SOLD_OUT_NOW", product(latte), null);
		String eventId = this.jdbc.sql("SELECT BIN_TO_UUID(id) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'SoldOutChanged'").param(listingId(latte)).query(String.class).single();
		soldOutAction(barista, "PAUSE", product(latte), null);
		long version = listingVersion(latte);

		this.relay.deliver(UUID.fromString(eventId));

		verify(this.hub).publish(eq(RealtimeHub.Channel.branch(UUID.fromString(this.branch))),
				argThat(event -> event.id().equals(eventId) && event.name().equals("soldout.changed")
						&& event.data().toString().contains(latte.id())
						&& event.data().toString().contains("state=PAUSED")
						&& event.data().toString().contains("version=" + version)));
	}

	// --- off sale, stock shortage (AD5, F) ----------------------------------------------------------------------

	@Test
	void aTargetOffSaleHoldsTheNewStateUntilItIsBackOnSale() throws Exception {
		Session barista = staff("BARISTA");
		Product latte = listedProduct(30000, 40000);
		unlist(latte.id());

		String body = soldOutAction(barista, "SOLD_OUT_NOW", product(latte), null);
		assertThat(JsonPath.<String>read(body, "$.state")).isEqualTo("NOT_AVAILABLE");
		assertThat(JsonPath.<String>read(body, "$.heldState")).isEqualTo("SOLD_OUT");
		relist(latte);
		assertThat(state(latte)).as("back on sale, sold out as held").isEqualTo("SOLD_OUT");

		listVariant(latte, latte.variants().get(1), "{\"price\": null, \"availabilityState\": \"NOT_AVAILABLE\"}");
		String size = soldOutAction(barista, "PAUSE", variant(latte, latte.variants().get(1)), null);
		assertThat(JsonPath.<String>read(size, "$.state")).isEqualTo("NOT_AVAILABLE");
		assertThat(JsonPath.<String>read(size, "$.heldState")).isEqualTo("PAUSED");
		String reopened = soldOutAction(barista, "REOPEN_NOW", variant(latte, latte.variants().get(1)), null);
		assertThat(JsonPath.<Object>read(reopened, "$.heldState")).isNull();
		assertThat(JsonPath.<String>read(reopened, "$.state")).isEqualTo("NOT_AVAILABLE");
	}

	@Test
	void reopeningLeavesTheStockShortageSignal() throws Exception {
		Session barista = staff("BARISTA");
		Product latte = listedProduct(30000);
		soldOutAction(barista, "SOLD_OUT_NOW", product(latte), null);
		this.jdbc.sql("UPDATE cat_branch_product_listing SET stock_shortage_since = NOW(6) WHERE id = UUID_TO_BIN(?)")
			.param(listingId(latte))
			.update();

		String reopened = soldOutAction(barista, "REOPEN_NOW", product(latte), null);

		assertThat(JsonPath.<String>read(reopened, "$.state")).isEqualTo("AVAILABLE");
		assertThat(JsonPath.<Boolean>read(reopened, "$.stockShortage")).isTrue();
		assertThat(this.jdbc.sql("SELECT stock_shortage_since IS NOT NULL FROM cat_branch_product_listing"
				+ " WHERE id = UUID_TO_BIN(?)").param(listingId(latte)).query(Boolean.class).single()).isTrue();
	}

	// --- refused ------------------------------------------------------------------------------------------------

	@Test
	void aTargetThatIsNotSoldHereIsInvalid() throws Exception {
		Session barista = staff("BARISTA");
		Product notListed = product(category(null), 30000);
		Product archived = listedProduct(30000);
		assertThat(this.auth.perform(post("/api/backoffice/v1/products/" + archived.id() + "/archive"), this.admin,
				true).getStatus()).isEqualTo(200);
		Product listed = listedProduct(30000);
		Group archivedGroup = group(0, "SINGLE", 1);
		assertThat(this.auth.perform(post("/api/backoffice/v1/option-groups/" + archivedGroup.id() + "/archive"),
				this.admin, true).getStatus()).isEqualTo(200);

		assertProblem(postSoldOutAction(barista, "SOLD_OUT_NOW", product(notListed), null), 422,
				"SOLD_OUT_TARGET_INVALID");
		assertProblem(postSoldOutAction(barista, "SOLD_OUT_NOW", product(archived), null), 422,
				"SOLD_OUT_TARGET_INVALID");
		assertProblem(postSoldOutAction(barista, "SOLD_OUT_NOW", variant(listed, notListed.variants().getFirst()), null),
				422, "SOLD_OUT_TARGET_INVALID");
		assertProblem(postSoldOutAction(barista, "SOLD_OUT_NOW", option(archivedGroup.items().getFirst()), null), 422,
				"SOLD_OUT_TARGET_INVALID");
		assertProblem(postSoldOutAction(barista, "SOLD_OUT_NOW", option(UUID.randomUUID().toString()), null), 422,
				"SOLD_OUT_TARGET_INVALID");
		assertProblem(postSoldOutAction(barista, "SOLD_OUT_NOW",
				"{\"type\": \"VARIANT\", \"id\": \"" + listed.variants().getFirst() + "\"}", null), 400,
				"VALIDATION_FAILED");
		assertProblem(postSoldOutAction(barista, "SOLD_OUT_UNTIL", product(listed), null), 400, "VALIDATION_FAILED");
	}

	@Test
	void onlyStaffOfAnOpenBranchMayAct() throws Exception {
		Product latte = listedProduct(30000);
		Session elsewhere = this.fixtures.openSession(staffAt(UUID.fromString(branch(true)), "MANAGER"));

		assertThat(postSoldOutAction(elsewhere, "SOLD_OUT_NOW", product(latte), null).getStatus()).isEqualTo(403);
		this.jdbc.sql("UPDATE brn_branch SET status = 'CLOSED' WHERE id = UUID_TO_BIN(?)").param(this.branch).update();
		assertProblem(postSoldOutAction(this.admin, "SOLD_OUT_NOW", product(latte), null), 409,
				"BRANCH_INVALID_TRANSITION");
		assertThat(audits(listingId(latte), "SOLD_OUT_ACTION")).isZero();
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	private Session staff(String role) {
		return this.fixtures.openSession(staffAt(UUID.fromString(this.branch), role));
	}

	private UUID staffAt(UUID branchId, String role) {
		UUID userId = this.fixtures.branchStaff();
		this.fixtures.assignToBranch(userId, branchId, role);
		return userId;
	}

	private Product listedProduct(long... prices) throws Exception {
		Product product = product(category(null), prices);
		list(product.id());
		return product;
	}

	/** Back on sale after {@link #unlist}: the listing exists, so {@code PUT} needs its version. */
	private void relist(Product product) throws Exception {
		MockHttpServletResponse listed = this.auth.perform(
				put("/api/backoffice/v1/branches/" + this.branch + "/listings/" + product.id())
					.contentType(MediaType.APPLICATION_JSON)
					.header("If-Match", "\"v" + listingVersion(product) + "\"")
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

	private long listingVersion(Product product) {
		return this.jdbc.sql("SELECT version FROM cat_branch_product_listing WHERE id = UUID_TO_BIN(?)")
			.param(listingId(product))
			.query(Long.class)
			.single();
	}

	private String state(Product product) {
		return this.jdbc.sql("SELECT availability_state FROM cat_branch_product_listing WHERE id = UUID_TO_BIN(?)")
			.param(listingId(product))
			.query(String.class)
			.single();
	}

	private long audits(String entityId, String action) {
		return this.jdbc.sql("SELECT COUNT(*) FROM aud_audit_log WHERE entity_id = UUID_TO_BIN(?) AND action = ?")
			.params(entityId, action)
			.query(Long.class)
			.single();
	}

	private long events(String aggregateId) {
		return this.jdbc.sql("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'SoldOutChanged'").param(aggregateId).query(Long.class).single();
	}

}
