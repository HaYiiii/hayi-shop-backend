package vn.hayi.shop.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.catalog.api.CatalogSelectionResolver;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Customers read a Branch's menu without signing in (API 02 §2, Catalog §5.6, Decision F, W3, W6, AH). Sold-out and
 * paused states are set through the Sold-out workspace action (API 08 §3, BE #215), so every derived-availability
 * test here also shows the action reaching the menu, the detail and the cart's line check.
 */
class PublicMenuTest extends BranchMenuTestSupport {

	// --- shape and visibility (AH1, AH4) ------------------------------------------------------------------------

	@Test
	void theMenuListsSellableProductsUnderTheirCategoriesWithBranchPrices() throws Exception {
		String root = category(null);
		String child = category(root);
		Product latte = product(root, 45000, 55000);
		Product tea = product(child, 30000);
		list(latte.id());
		list(tea.id());
		listVariant(latte, latte.variants().get(1), "{\"price\": 40000, \"availabilityState\": \"AVAILABLE\"}");

		MockHttpServletResponse menu = menu("?at=2030-01-07T02:00:00Z");

		assertThat(menu.getStatus()).as(menu.getContentAsString()).isEqualTo(200);
		assertThat(menu.getHeader("Cache-Control")).isEqualTo("max-age=30, public");
		String body = menu.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.branchId")).isEqualTo(this.branch);
		assertThat(JsonPath.<String>read(body, "$.evaluatedAt")).isEqualTo("2030-01-07T02:00:00Z");
		assertThat(JsonPath.<List<Object>>read(body, "$.collections")).isEmpty();
		Map<String, Object> rootNode = node(body, root);
		assertThat(JsonPath.<List<String>>read(rootNode, "$.products[*].productId")).containsExactly(latte.id());
		assertThat(JsonPath.<List<Integer>>read(rootNode, "$.products[*].fromPrice")).as("Branch price applied")
			.containsExactly(40000);
		assertThat(JsonPath.<List<String>>read(rootNode, "$.products[*].availability")).containsExactly("AVAILABLE");
		assertThat(JsonPath.<List<Object>>read(rootNode, "$.products[*].primaryImageUrl")).containsExactly((Object) null);
		assertThat(JsonPath.<List<Object>>read(rootNode, "$.products[0].tags")).isEmpty();
		assertThat(JsonPath.<List<String>>read(rootNode, "$.children[*].categoryId")).containsExactly(child);
		assertThat(JsonPath.<List<String>>read(rootNode, "$.children[0].products[*].productId"))
			.containsExactly(tea.id());
	}

	@Test
	void draftUnlistedAndFullyUnlistedProductsAndEmptyCategoriesAreHidden() throws Exception {
		String shown = category(null);
		String empty = category(null);
		Product active = product(shown, 10000);
		Product draft = draft(shown, 10000);
		Product unlisted = product(shown, 10000);
		Product sizesOff = product(shown, 10000);
		list(active.id());
		list(draft.id());
		list(unlisted.id());
		unlist(unlisted.id());
		list(sizesOff.id());
		listVariant(sizesOff, sizesOff.variants().getFirst(), "{\"price\": null, \"availabilityState\": \"NOT_AVAILABLE\"}");

		String body = menu("").getContentAsString();

		assertThat(JsonPath.<List<String>>read(node(body, shown), "$.products[*].productId"))
			.containsExactly(active.id());
		assertThat(JsonPath.<List<String>>read(body, "$.categories[*].categoryId")).doesNotContain(empty);
	}

	@Test
	void anUnknownOrInactiveBranchIsNotFound() throws Exception {
		String draftBranch = branch(false);

		assertProblem(menuOf(UUID.randomUUID().toString(), ""), 404, "BRANCH_NOT_FOUND");
		assertProblem(menuOf(draftBranch, ""), 404, "BRANCH_NOT_FOUND");
		assertThat(menu("?at=not-a-time").getStatus()).isEqualTo(400);
	}

	@Test
	void thePrimaryImageIsShown() throws Exception {
		String category = category(null);
		Product product = product(category, 10000);
		list(product.id());
		UUID object = UuidV7.generate();
		this.jdbc.sql("""
				INSERT INTO sto_stored_object (id, provider, bucket, object_key, purpose, status, visibility, created_at,
				                               updated_at)
				VALUES (?, 'S3', 'hayi-public', ?, 'PRODUCT_IMAGE', 'ACTIVE', 'PUBLIC', NOW(6), NOW(6))
				""").params(UuidBinary.toBytes(object), "product/2030/01/" + object + ".png").update();
		this.jdbc.sql("""
				INSERT INTO cat_product_image (id, product_id, stored_object_id, sort_order, is_primary, created_at)
				VALUES (?, ?, ?, 0, 1, NOW(6))
				""").params(UuidBinary.toBytes(UuidV7.generate()), UuidBinary.toBytes(UUID.fromString(product.id())),
					UuidBinary.toBytes(object)).update();

		String url = JsonPath.<List<String>>read(node(menu("").getContentAsString(), category),
				"$.products[*].primaryImageUrl").getFirst();

		assertThat(url).endsWith("/hayi-public/product/2030/01/" + object + ".png");
	}

	// --- derived availability (AH2, AH3) ------------------------------------------------------------------------

	@Test
	void aManualStateOfTheListingIsShown() throws Exception {
		String category = category(null);
		Product soldOut = product(category, 10000);
		Product paused = product(category, 10000);
		list(soldOut.id());
		list(paused.id());
		seedListing(soldOut.id(), "SOLD_OUT");
		seedListing(paused.id(), "PAUSED");

		Map<String, Object> node = node(menu("").getContentAsString(), category);

		assertThat(availability(node, soldOut.id())).isEqualTo("SOLD_OUT");
		assertThat(availability(node, paused.id())).isEqualTo("PAUSED");
	}

	@Test
	void everySizeSoldOutMakesTheProductSoldOutAtItsLowestSoldOutPrice() throws Exception {
		String category = category(null);
		Product all = product(category, 30000, 40000);
		Product one = product(category, 30000, 40000);
		list(all.id());
		list(one.id());
		// a Branch price (same as the base) creates the Variant row the seed then marks
		listVariant(all, all.variants().get(0), "{\"price\": 30000, \"availabilityState\": \"AVAILABLE\"}");
		listVariant(all, all.variants().get(1), "{\"price\": 40000, \"availabilityState\": \"AVAILABLE\"}");
		seedVariant(all, all.variants().get(0), "SOLD_OUT");
		seedVariant(all, all.variants().get(1), "PAUSED");
		listVariant(one, one.variants().get(0), "{\"price\": 30000, \"availabilityState\": \"AVAILABLE\"}");
		seedVariant(one, one.variants().get(0), "SOLD_OUT");

		Map<String, Object> node = node(menu("").getContentAsString(), category);

		assertThat(availability(node, all.id())).isEqualTo("SOLD_OUT");
		assertThat(fromPrice(node, all.id())).isEqualTo(30000);
		assertThat(availability(node, one.id())).isEqualTo("AVAILABLE");
		assertThat(fromPrice(node, one.id())).as("only the AVAILABLE size counts").isEqualTo(40000);
	}

	@Test
	void aRequiredOptionGroupWithNothingLeftMakesTheProductSoldOut() throws Exception {
		String category = category(null);
		Group required = group(1, "SINGLE", 1);
		Group optional = group(0, "SINGLE", 1);
		Product needsMilk = product(category, 10000);
		Product optionalOnly = product(category, 10000);
		attach(needsMilk.id(), required.id());
		attach(optionalOnly.id(), optional.id());
		list(needsMilk.id());
		list(optionalOnly.id());
		soldOutOption(required.items().getFirst());
		soldOutOption(optional.items().getFirst());

		Map<String, Object> node = node(menu("").getContentAsString(), category);

		assertThat(availability(node, needsMilk.id())).isEqualTo("SOLD_OUT");
		assertThat(availability(node, optionalOnly.id())).as("an optional group never blocks").isEqualTo("AVAILABLE");
	}

	@Test
	void hiddenAndArchivedItemsAreNotSellable() throws Exception {
		String category = category(null);
		Group milk = group(1, "SINGLE", 2);
		Group ice = group(1, "SINGLE", 2);
		Product hiding = product(category, 10000);
		Product archiving = product(category, 10000);
		attach(hiding.id(), milk.id());
		attach(archiving.id(), ice.id());
		list(hiding.id());
		list(archiving.id());
		overrides(hiding.id(), "{\"overrides\": [{\"optionItemId\": \"" + milk.items().get(0) + "\", \"isHidden\": true}]}");
		soldOutOption(milk.items().get(1));
		assertThat(this.auth.perform(post("/api/backoffice/v1/option-groups/" + ice.id() + "/items/" + ice.items().get(0)
				+ "/archive"), this.admin, true).getStatus()).isEqualTo(200);
		soldOutOption(ice.items().get(1));

		Map<String, Object> node = node(menu("").getContentAsString(), category);
		assertThat(availability(node, hiding.id())).as("one item hidden, the other sold out").isEqualTo("SOLD_OUT");
		assertThat(availability(node, archiving.id())).as("one item archived, the other sold out").isEqualTo("SOLD_OUT");

		overrides(hiding.id(), "{\"overrides\": []}");
		assertThat(availability(node(menu("").getContentAsString(), category), hiding.id()))
			.as("unhidden again")
			.isEqualTo("AVAILABLE");
	}

	@Test
	void aRequiredGroupArchivedAfterAttachingMakesTheProductSoldOut() throws Exception {
		String category = category(null);
		Group required = group(1, "SINGLE", 2);
		Product product = product(category, 10000);
		attach(product.id(), required.id());
		list(product.id());
		assertThat(this.auth.perform(post("/api/backoffice/v1/option-groups/" + required.id() + "/archive"), this.admin,
				true).getStatus()).isEqualTo(200);

		assertThat(availability(node(menu("").getContentAsString(), category), product.id())).isEqualTo("SOLD_OUT");
	}

	// --- product detail (AI) ------------------------------------------------------------------------------------

	@Test
	void theDetailShowsSizesAndOptionsWithTheirPriceLayers() throws Exception {
		String category = category(null);
		Product product = product(category, 45000, 55000);
		list(product.id());
		listVariant(product, product.variants().get(1), "{\"price\": 52000, \"availabilityState\": \"AVAILABLE\"}");
		MockHttpServletResponse created = this.auth.perform(post("/api/backoffice/v1/option-groups")
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"code": "%s", "name": "Sữa", "selectionType": "SINGLE", "minSelect": 1, "maxSelect": 1,
					 "items": [{"code": "TUOI", "name": "Sữa tươi", "defaultExtraPrice": 0, "isDefaultSelected": true},
					           {"code": "OAT", "name": "Yến mạch", "defaultExtraPrice": 10000},
					           {"code": "HAT", "name": "Hạnh nhân", "defaultExtraPrice": 12000},
					           {"code": "AN", "name": "Ẩn", "defaultExtraPrice": 1}]}
					""".formatted(("mnd-" + UUID.randomUUID().toString().substring(0, 8)).toUpperCase())), this.admin,
				true);
		String groupId = JsonPath.read(created.getContentAsString(), "$.optionGroupId");
		List<String> items = JsonPath.read(created.getContentAsString(), "$.items[*].optionItemId");
		attach(product.id(), groupId);
		overrides(product.id(), """
				{"overrides": [{"optionItemId": "%s", "extraPriceOverride": 8000, "isHidden": false},
				               {"optionItemId": "%s", "extraPriceOverride": 11000, "isHidden": false},
				               {"optionItemId": "%s", "isHidden": true}]}
				""".formatted(items.get(1), items.get(2), items.get(3)));
		MockHttpServletResponse branchPrice = this.auth.perform(put("/api/backoffice/v1/branches/" + this.branch
				+ "/option-item-listings/" + items.get(2))
			.contentType(MediaType.APPLICATION_JSON)
			.header("If-Match", "\"v0\"")
			.content("{\"extraPrice\": 9000}"), this.admin, true);
		assertThat(branchPrice.getStatus()).as(branchPrice.getContentAsString()).isEqualTo(200);
		soldOutOption(items.get(0));

		MockHttpServletResponse detail = productDetail(product.id());

		assertThat(detail.getStatus()).as(detail.getContentAsString()).isEqualTo(200);
		assertThat(detail.getHeader("Cache-Control")).isEqualTo("max-age=30, public");
		String body = detail.getContentAsString();
		assertThat(JsonPath.<String>read(body, "$.availability")).isEqualTo("AVAILABLE");
		assertThat(JsonPath.<List<Integer>>read(body, "$.variants[*].price")).containsExactly(45000, 52000);
		assertThat(JsonPath.<List<Boolean>>read(body, "$.variants[*].isDefault")).containsExactly(true, false);
		assertThat(JsonPath.<List<String>>read(body, "$.optionGroups[0].items[*].optionItemId"))
			.as("the hidden item is not shown")
			.containsExactly(items.get(0), items.get(1), items.get(2));
		assertThat(JsonPath.<List<Integer>>read(body, "$.optionGroups[0].items[*].extraPrice"))
			.as("library, Product override, Branch price")
			.containsExactly(0, 8000, 9000);
		assertThat(JsonPath.<Boolean>read(body, "$.optionGroups[0].items[0].isDefaultSelected")).isTrue();
		assertThat(JsonPath.<String>read(body, "$.optionGroups[0].items[0].availability"))
			.as("the default is out but stays the default")
			.isEqualTo("SOLD_OUT");
		assertThat(JsonPath.<Integer>read(body, "$.optionGroups[0].minSelect")).isEqualTo(1);
		assertThat(JsonPath.<Object>read(body, "$.sellingSchedule")).isNull();

		String slug = JsonPath.read(body, "$.slug");
		assertThat(JsonPath.<String>read(productDetail(slug).getContentAsString(), "$.productId"))
			.isEqualTo(product.id());
	}

	@Test
	void aStoppedProductStopsEverySizeAndUnlistedSizesAreHidden() throws Exception {
		String category = category(null);
		Product product = product(category, 30000, 40000, 50000);
		list(product.id());
		listVariant(product, product.variants().get(2), "{\"price\": null, \"availabilityState\": \"NOT_AVAILABLE\"}");
		seedListing(product.id(), "PAUSED");

		String body = productDetail(product.id()).getContentAsString();

		assertThat(JsonPath.<String>read(body, "$.availability")).isEqualTo("PAUSED");
		assertThat(JsonPath.<List<String>>read(body, "$.variants[*].variantId"))
			.containsExactly(product.variants().get(0), product.variants().get(1));
		assertThat(JsonPath.<List<String>>read(body, "$.variants[*].availability")).containsExactly("PAUSED", "PAUSED");
	}

	@Test
	void aDerivedSoldOutStopsEverySizeAndArchivedItemsAreHidden() throws Exception {
		String category = category(null);
		Group required = group(1, "SINGLE", 2);
		Product product = product(category, 30000, 40000);
		attach(product.id(), required.id());
		list(product.id());
		assertThat(this.auth.perform(post("/api/backoffice/v1/option-groups/" + required.id() + "/items/"
				+ required.items().get(0) + "/archive"), this.admin, true).getStatus()).isEqualTo(200);
		soldOutOption(required.items().get(1));

		String body = productDetail(product.id()).getContentAsString();

		assertThat(JsonPath.<String>read(body, "$.availability")).isEqualTo("SOLD_OUT");
		assertThat(JsonPath.<List<String>>read(body, "$.variants[*].availability"))
			.as("the required group has nothing left, so no size can be ordered")
			.containsExactly("SOLD_OUT", "SOLD_OUT");
		assertThat(JsonPath.<List<String>>read(body, "$.optionGroups[0].items[*].optionItemId"))
			.as("the archived item is hidden")
			.containsExactly(required.items().get(1));
	}

	@Test
	void anArchivedGroupIsNotShown() throws Exception {
		String category = category(null);
		Group optional = group(0, "SINGLE", 1);
		Product product = product(category, 10000);
		attach(product.id(), optional.id());
		list(product.id());
		assertThat(this.auth.perform(post("/api/backoffice/v1/option-groups/" + optional.id() + "/archive"), this.admin,
				true).getStatus()).isEqualTo(200);

		String body = productDetail(product.id()).getContentAsString();

		assertThat(JsonPath.<List<Object>>read(body, "$.optionGroups")).isEmpty();
		assertThat(JsonPath.<String>read(body, "$.availability")).as("the group was optional").isEqualTo("AVAILABLE");
	}

	@Test
	void aProductNotOnTheMenuIsNotFound() throws Exception {
		String category = category(null);
		Product unlisted = product(category, 10000);
		Product draft = draft(category, 10000);
		list(draft.id());
		Product listed = product(category, 10000);
		list(listed.id());

		assertProblem(productDetail(unlisted.id()), 404, "CATALOG_PRODUCT_NOT_FOUND");
		assertProblem(productDetail(draft.id()), 404, "CATALOG_PRODUCT_NOT_FOUND");
		assertProblem(productDetail("khong-co-mon-nay"), 404, "CATALOG_PRODUCT_NOT_FOUND");
		assertProblem(productDetail(UUID.randomUUID().toString()), 404, "CATALOG_PRODUCT_NOT_FOUND");
		assertProblem(this.mvc.perform(get("/api/public/v1/branches/" + branch(false) + "/products/" + listed.id()))
			.andReturn()
			.getResponse(), 404, "BRANCH_NOT_FOUND");
	}

	// --- resolve (AJ) ------------------------------------------------------------------------------------------

	@Test
	void aValidLineIsPricedServerSideWithItsNormalizedSelection() throws Exception {
		String category = category(null);
		Product product = product(category, 40000, 50000);
		list(product.id());
		listVariant(product, product.variants().get(0), "{\"price\": 42000, \"availabilityState\": \"AVAILABLE\"}");
		Group milk = group(1, "SINGLE", 2);
		attach(product.id(), milk.id());
		overrides(product.id(), "{\"overrides\": [{\"optionItemId\": \"" + milk.items().get(1)
				+ "\", \"extraPriceOverride\": 8000, \"isHidden\": false}]}");

		MockHttpServletResponse response = resolve(line("a", product.id(), product.variants().get(0), 2, milk.items().get(1),
				milk.items().get(1)));

		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
		assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
		String body = response.getContentAsString();
		assertThat(JsonPath.<Boolean>read(body, "$.lines[0].valid")).isTrue();
		assertThat(JsonPath.<String>read(body, "$.lines[0].ref")).isEqualTo("a");
		assertThat(JsonPath.<List<String>>read(body, "$.lines[0].normalizedOptionItemIds"))
			.as("repeats dropped")
			.containsExactly(milk.items().get(1));
		assertThat(JsonPath.<Integer>read(body, "$.lines[0].unitPrice")).as("Branch size price + Product override")
			.isEqualTo(50000);
		assertThat(JsonPath.<Integer>read(body, "$.lines[0].lineTotal")).isEqualTo(100000);
		assertThat(JsonPath.<List<Object>>read(body, "$.lines[0].issues")).isEmpty();
		assertThat(JsonPath.<String>read(body, "$.fingerprint")).hasSize(64);
	}

	@Test
	void everyIssueOfALineIsReportedWithoutSubstitution() throws Exception {
		String category = category(null);
		Product product = product(category, 40000, 50000);
		Product other = product(category, 10000);
		list(product.id());
		Group milk = group(1, "SINGLE", 2);
		Group stray = group(0, "SINGLE", 1);
		attach(product.id(), milk.id());
		listVariant(product, product.variants().get(1), "{\"price\": 50000, \"availabilityState\": \"AVAILABLE\"}");
		seedVariant(product, product.variants().get(1), "SOLD_OUT");
		soldOutOption(milk.items().get(0));

		String body = resolve(
				line("unknown", UUID.randomUUID().toString(), UUID.randomUUID().toString(), 1),
				line("none", product.id(), product.variants().get(0), 1),
				line("two", product.id(), product.variants().get(0), 1, milk.items().get(0), milk.items().get(1)),
				line("out", product.id(), product.variants().get(0), 1, milk.items().get(0)),
				line("stray", product.id(), product.variants().get(0), 1, milk.items().get(1), stray.items().get(0)),
				line("size", product.id(), other.variants().get(0), 1, milk.items().get(1)),
				line("sizeOut", product.id(), product.variants().get(1), 1, milk.items().get(1)))
			.getContentAsString();

		assertThat(issues(body, "unknown")).containsExactly("PRODUCT_NOT_FOUND");
		assertThat(JsonPath.<List<Object>>read(body, "$.lines[0].unitPrice")).isNull();
		assertThat(issues(body, "none")).as("no default is added").containsExactly("OPTION_SELECTION_INVALID");
		assertThat(issueTargets(body, "none", "optionGroupId")).containsExactly(milk.id());
		assertThat(issues(body, "two")).containsExactly("OPTION_ITEM_SOLD_OUT", "OPTION_SELECTION_INVALID");
		assertThat(issues(body, "out")).containsExactly("OPTION_ITEM_SOLD_OUT");
		assertThat(issueTargets(body, "out", "optionItemId")).containsExactly(milk.items().get(0));
		assertThat(issues(body, "stray")).containsExactly("OPTION_SELECTION_INVALID");
		assertThat(issueTargets(body, "stray", "optionItemId")).containsExactly(stray.items().get(0));
		assertThat(issues(body, "size")).containsExactly("VARIANT_NOT_AVAILABLE");
		assertThat(JsonPath.<List<Object>>read(body, "$.lines[?(@.ref == 'size')].unitPrice")).containsExactly(
				(Object) null);
		assertThat(issues(body, "sizeOut")).containsExactly("VARIANT_SOLD_OUT");
		assertThat(JsonPath.<List<Boolean>>read(body, "$.lines[*].valid")).containsOnly(false);
	}

	@Test
	void stoppedProductsAndUnsatisfiableGroupsAreReported() throws Exception {
		String category = category(null);
		Product paused = product(category, 10000);
		Product soldOut = product(category, 10000);
		Product unsatisfiable = product(category, 10000);
		Group required = group(1, "SINGLE", 1);
		attach(unsatisfiable.id(), required.id());
		list(paused.id());
		list(soldOut.id());
		list(unsatisfiable.id());
		seedListing(paused.id(), "PAUSED");
		seedListing(soldOut.id(), "SOLD_OUT");
		soldOutOption(required.items().getFirst());

		Product sizesOut = product(category, 20000);
		list(sizesOut.id());
		listVariant(sizesOut, sizesOut.variants().getFirst(), "{\"price\": 20000, \"availabilityState\": \"AVAILABLE\"}");
		seedVariant(sizesOut, sizesOut.variants().getFirst(), "SOLD_OUT");

		String body = resolve(line("p", paused.id(), paused.variants().getFirst(), 1),
				line("s", soldOut.id(), soldOut.variants().getFirst(), 1),
				line("u", unsatisfiable.id(), unsatisfiable.variants().getFirst(), 1, required.items().getFirst()),
				line("d", sizesOut.id(), sizesOut.variants().getFirst(), 1))
			.getContentAsString();

		assertThat(issues(body, "p")).containsExactly("PRODUCT_PAUSED");
		assertThat(issues(body, "s")).containsExactly("PRODUCT_SOLD_OUT");
		assertThat(issues(body, "d")).as("every shown size stopped, listing still AVAILABLE")
			.containsExactly("PRODUCT_SOLD_OUT", "VARIANT_SOLD_OUT");
		assertThat(JsonPath.<List<Integer>>read(body, "$.lines[?(@.ref == 'd')].unitPrice")).containsExactly(20000);
		assertThat(issues(body, "u")).containsExactly("REQUIRED_OPTION_GROUP_UNSATISFIABLE", "OPTION_ITEM_SOLD_OUT");
		assertThat(issueTargets(body, "u", "optionGroupId")).contains(required.id());
		assertThat(JsonPath.<List<Integer>>read(body, "$.lines[?(@.ref == 'p')].unitPrice")).as("still priced")
			.containsExactly(10000);
	}

	@Test
	void theFingerprintChangesWhenAPriceChanges() throws Exception {
		String category = category(null);
		Product product = product(category, 10000);
		list(product.id());
		String request = line("a", product.id(), product.variants().getFirst(), 1);

		String before = JsonPath.read(resolve(request).getContentAsString(), "$.fingerprint");
		String same = JsonPath.read(resolve(request).getContentAsString(), "$.fingerprint");
		listVariant(product, product.variants().getFirst(), "{\"price\": 11000, \"availabilityState\": \"AVAILABLE\"}");
		String after = JsonPath.read(resolve(request).getContentAsString(), "$.fingerprint");

		assertThat(same).isEqualTo(before);
		assertThat(after).isNotEqualTo(before);
	}

	@Test
	void theRequestIsBoundedAndTheBranchMustBeActive() throws Exception {
		String one = line("a", UUID.randomUUID().toString(), UUID.randomUUID().toString(), 1);
		String[] fiftyOne = new String[51];
		Arrays.fill(fiftyOne, one);

		assertThat(resolve(fiftyOne).getStatus()).isEqualTo(400);
		assertThat(resolve(line("a", UUID.randomUUID().toString(), UUID.randomUUID().toString(), 0)).getStatus())
			.isEqualTo(400);
		assertThat(resolve().getStatus()).as("at least one line").isEqualTo(400);
		assertProblem(this.mvc.perform(post("/api/public/v1/branches/" + branch(false) + "/catalog/resolve")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"lines\": [" + one + "]}")).andReturn().getResponse(), 404, "BRANCH_NOT_FOUND");
	}

	@Autowired
	CatalogSelectionResolver resolver;

	@Test
	void thePortReportsAvailabilityAtEveryLevel() throws Exception {
		String category = category(null);
		Product product = product(category, 10000);
		list(product.id());
		Group milk = group(0, "MULTIPLE", 2);
		attach(product.id(), milk.id());
		soldOutOption(milk.items().get(1));

		var resolved = this.resolver.resolve(UUID.fromString(this.branch),
				List.of(new CatalogSelectionResolver.SelectionRequest("a",
						UUID.fromString(product.id()), UUID.fromString(product.variants().getFirst()),
						List.of(UUID.fromString(milk.items().get(1))), 1)),
				null);

		var line = resolved.lines().getFirst();
		assertThat(line.productAvailability())
			.isEqualTo(CatalogSelectionResolver.Availability.AVAILABLE);
		assertThat(line.variantAvailability())
			.isEqualTo(CatalogSelectionResolver.Availability.AVAILABLE);
		assertThat(line.optionAvailability()).containsEntry(UUID.fromString(milk.items().get(1)),
				CatalogSelectionResolver.Availability.SOLD_OUT);
		assertThat(line.valid()).isFalse();
	}

	@Test
	void thePortNamesTheProductItsSizeAndTheChosenOptionsWithTheirPrices() throws Exception {
		String category = category(null);
		Product product = product(category, 10000, 15000);
		list(product.id());
		Group milk = group(0, "MULTIPLE", 2);
		attach(product.id(), milk.id());
		UUID unknown = UuidV7.generate();

		var resolved = this.resolver.resolve(UUID.fromString(this.branch),
				List.of(new CatalogSelectionResolver.SelectionRequest("a", UUID.fromString(product.id()),
						UUID.fromString(product.variants().get(1)), List.of(UUID.fromString(milk.items().get(0))), 1),
						new CatalogSelectionResolver.SelectionRequest("b", unknown, unknown, List.of(), 1)),
				null);

		var named = resolved.lines().getFirst();
		assertThat(named.productName()).startsWith("Món ");
		assertThat(named.variantName()).isEqualTo("S1");
		assertThat(named.options()).singleElement().satisfies(option -> {
			assertThat(option.optionItemId()).isEqualTo(UUID.fromString(milk.items().get(0)));
			assertThat(option.optionGroupId()).isEqualTo(UUID.fromString(milk.id()));
			assertThat(option.optionGroupName()).isEqualTo("Nhóm");
			assertThat(option.optionItemName()).isEqualTo("Item");
			assertThat(option.extraPrice()).isZero();
		});
		var unnamed = resolved.lines().get(1);
		assertThat(unnamed.productName()).isNull();
		assertThat(unnamed.variantName()).isNull();
		assertThat(unnamed.options()).isEmpty();
	}
}
