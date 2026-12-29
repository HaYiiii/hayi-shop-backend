package vn.hayi.shop.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.StatementCounterConfiguration;
import vn.hayi.shop.StatementCounterConfiguration.StatementCounter;
import vn.hayi.shop.identity.BackofficeAuth.Session;

/**
 * The Sold-out workspace of a Branch (API 08 §3 "Quy tắc đọc", Staff Ops §16.7, Decision F, AH3, BE #216): what is
 * itself sold out or paused at each level, who stopped it, and which Products on sale sizes or options leave
 * unsellable.
 */
@Import(StatementCounterConfiguration.class)
class SoldOutWorkspaceTest extends BranchMenuTestSupport {

	@Autowired
	StatementCounter statements;

	@Test
	void stoppedProductsAreListedWithWhoStoppedThem() throws Exception {
		Session barista = staff("BARISTA");
		Product matcha = listedProduct(30000);
		Product tea = listedProduct(25000);
		Product latte = listedProduct(35000);
		soldOutAction(barista, "SOLD_OUT_NOW", product(matcha), "Hết matcha");
		soldOutAction(barista, "PAUSE", product(tea), null);
		soldOutAction(barista, "SOLD_OUT_NOW", product(latte), null);
		soldOutAction(barista, "REOPEN_NOW", product(latte), null);

		String body = workspace(barista);

		assertThat(JsonPath.<List<String>>read(body, "$.products[*].productId")).containsExactlyInAnyOrder(matcha.id(),
				tea.id());
		Map<String, Object> stopped = only(body, "$.products[?(@.productId == '" + matcha.id() + "')]");
		assertThat(stopped).containsEntry("state", "SOLD_OUT")
			.containsEntry("reason", "Hết matcha")
			.containsEntry("stockShortage", false)
			.containsEntry("soldOutUntil", null)
			.containsEntry("changedBy", "Nhân viên test");
		assertThat(stopped.get("changedByUserId")).isNotNull();
		assertThat(stopped.get("changedAt")).isNotNull();
		assertThat(only(body, "$.products[?(@.productId == '" + tea.id() + "')]")).containsEntry("state", "PAUSED");
		assertThat(JsonPath.<List<Object>>read(body, "$.inventoryWarnings")).isEmpty();
	}

	@Test
	void aStopHeldWhileOffSaleOrOnAnArchivedProductIsNotListed() throws Exception {
		Product held = listedProduct(30000);
		Product archived = listedProduct(30000);
		seedListing(held.id(), "SOLD_OUT");
		unlist(held.id());
		seedListing(archived.id(), "SOLD_OUT");
		archive(archived);

		String body = workspace(this.admin);

		assertThat(JsonPath.<List<String>>read(body, "$.products[*].productId")).doesNotContain(held.id(),
				archived.id());
	}

	@Test
	void aStopOnAnArchivedSizeOptionOrOptionGroupIsNotListed() throws Exception {
		Product latte = listedProduct(30000, 40000);
		seedVariant(latte, latte.variants().get(1), "SOLD_OUT");
		archiveAt("/products/" + latte.id() + "/variants/" + latte.variants().get(1));
		Group milk = group(0, "SINGLE", 2);
		Group syrup = group(0, "SINGLE", 1);
		attach(latte.id(), milk.id());
		soldOutOption(milk.items().get(0));
		soldOutOption(milk.items().get(1));
		archiveAt("/option-groups/" + milk.id() + "/items/" + milk.items().get(0));
		soldOutOption(syrup.items().getFirst());
		archiveAt("/option-groups/" + syrup.id());

		String body = workspace(this.admin);

		assertThat(JsonPath.<List<String>>read(body, "$.variants[*].variantId"))
			.doesNotContain(latte.variants().get(1));
		assertThat(JsonPath.<List<String>>read(body, "$.optionItems[*].optionItemId"))
			.as("only the live item of a live group").containsExactly(milk.items().get(1));
	}

	@Test
	void stoppedSizesAreListedAndAProductWithNoSizeLeftIsDerived() throws Exception {
		Product milkTea = listedProduct(30000, 40000);
		Product coffee = listedProduct(30000, 40000);
		seedVariant(milkTea, milkTea.variants().get(1), "SOLD_OUT");
		seedVariant(coffee, coffee.variants().get(0), "PAUSED");
		seedVariant(coffee, coffee.variants().get(1), "SOLD_OUT");

		String body = workspace(this.admin);

		Map<String, Object> size = only(body, "$.variants[?(@.variantId == '" + milkTea.variants().get(1) + "')]");
		assertThat(size).containsEntry("productId", milkTea.id()).containsEntry("state", "SOLD_OUT");
		assertThat(size.get("productName")).isNotNull();
		assertThat(size.get("variantName")).isNotNull();
		assertThat(JsonPath.<List<String>>read(body, "$.variants[*].variantId")).hasSize(3);
		assertThat(JsonPath.<List<String>>read(body, "$.derivedUnavailableProducts[*].productId"))
			.containsExactly(coffee.id());
		assertThat(JsonPath.<List<String>>read(body, "$.derivedUnavailableProducts[*].cause"))
			.containsExactly("ALL_VARIANTS_UNAVAILABLE");
	}

	@Test
	void aStoppedOptionCountsTheProductsOnSaleThatOfferItAndDerivesThoseItLeavesUnsatisfiable() throws Exception {
		Group milk = group(1, "SINGLE", 1);
		Product oatLatte = listedProduct(35000);
		Product flatWhite = listedProduct(35000);
		Product hidesIt = listedProduct(35000);
		Product offSale = listedProduct(35000);
		Product stopped = listedProduct(35000);
		for (Product product : List.of(oatLatte, flatWhite, hidesIt, offSale, stopped)) {
			attach(product.id(), milk.id());
		}
		overrides(hidesIt.id(), "{\"overrides\": [{\"optionItemId\": \"" + milk.items().get(0) + "\", \"isHidden\": true}]}");
		unlist(offSale.id());
		seedListing(stopped.id(), "SOLD_OUT");
		soldOutAction(this.admin, "SOLD_OUT_NOW", option(milk.items().get(0)), "Hết sữa");

		String body = workspace(this.admin);

		Map<String, Object> item = only(body, "$.optionItems[?(@.optionItemId == '" + milk.items().get(0) + "')]");
		assertThat(item).containsEntry("optionGroupId", milk.id())
			.containsEntry("state", "SOLD_OUT")
			.containsEntry("reason", "Hết sữa")
			.containsEntry("affectedProductCount", 3);
		assertThat(JsonPath.<List<String>>read(body, "$.derivedUnavailableProducts[*].productId"))
			.containsExactlyInAnyOrder(oatLatte.id(), flatWhite.id(), hidesIt.id());
		assertThat(JsonPath.<List<String>>read(body, "$.derivedUnavailableProducts[*].cause")).containsOnly(
				"REQUIRED_OPTION_GROUP_UNSATISFIABLE");
	}

	@Test
	void eachBranchSeesOnlyItsOwnStops() throws Exception {
		Product here = listedProduct(30000);
		seedListing(here.id(), "SOLD_OUT");
		String other = branch(true);

		MockHttpServletResponse response = this.auth.perform(
				get("/api/backoffice/v1/branches/" + other + "/sold-out"), this.admin, false);

		assertThat(response.getStatus()).isEqualTo(200);
		assertThat(JsonPath.<List<String>>read(response.getContentAsString(), "$.products")).isEmpty();
	}

	@Test
	void onlyStaffOfTheBranchMayRead() throws Exception {
		Session elsewhere = this.fixtures.openSession(staffAt(UUID.fromString(branch(true)), "MANAGER"));

		assertThat(this.auth.perform(get("/api/backoffice/v1/branches/" + this.branch + "/sold-out"), elsewhere, false)
			.getStatus()).isEqualTo(403);
		assertProblem(this.auth.perform(get("/api/backoffice/v1/branches/" + UUID.randomUUID() + "/sold-out"),
				this.admin, false), 404, "BRANCH_NOT_FOUND");
	}

	@Test
	void theQueryCountDoesNotGrowWithTheNumberOfStops() throws Exception {
		Group milk = group(1, "SINGLE", 2);
		Product first = listedProduct(30000, 40000);
		attach(first.id(), milk.id());
		seedVariant(first, first.variants().get(0), "SOLD_OUT");
		soldOutOption(milk.items().get(0));
		Product stoppedFirst = listedProduct(30000);
		seedListing(stoppedFirst.id(), "PAUSED");
		Session barista = staff("BARISTA");
		workspace(barista); // the first request of a session reads a few things once
		int before = queries(barista);

		for (int i = 0; i < 4; i++) {
			Group group = group(1, "SINGLE", 2);
			Product product = listedProduct(30000, 40000);
			attach(product.id(), group.id());
			seedVariant(product, product.variants().get(0), "SOLD_OUT");
			soldOutAction(barista, "SOLD_OUT_NOW", option(group.items().get(0)), null);
			Product stopped = listedProduct(30000);
			soldOutAction(barista, "PAUSE", product(stopped), null);
		}
		int after = queries(barista);

		assertThat(after).as("queries after 4 more of each stop (before: %d)", before).isEqualTo(before);
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	private String workspace(Session staff) throws Exception {
		MockHttpServletResponse response = this.auth
			.perform(get("/api/backoffice/v1/branches/" + this.branch + "/sold-out"), staff, false);
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
		return response.getContentAsString();
	}

	private int queries(Session staff) throws Exception {
		this.statements.reset();
		workspace(staff);
		return this.statements.count();
	}

	private static Map<String, Object> only(String body, String path) {
		List<Map<String, Object>> found = JsonPath.read(body, path);
		assertThat(found).as(path).hasSize(1);
		return found.getFirst();
	}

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

	private void archiveAt(String path) throws Exception {
		MockHttpServletResponse archived = this.auth.perform(post("/api/backoffice/v1" + path + "/archive"),
				this.admin, true);
		assertThat(archived.getStatus()).as(archived.getContentAsString()).isEqualTo(200);
	}

	private void archive(Product product) throws Exception {
		MockHttpServletResponse archived = this.auth
			.perform(post("/api/backoffice/v1/products/" + product.id() + "/archive"), this.admin, true);
		assertThat(archived.getStatus()).as(archived.getContentAsString()).isEqualTo(200);
	}

	private static String product(Product product) {
		return "{\"type\": \"PRODUCT\", \"id\": \"" + product.id() + "\"}";
	}

	private static String option(String itemId) {
		return "{\"type\": \"OPTION_ITEM\", \"id\": \"" + itemId + "\"}";
	}

}
