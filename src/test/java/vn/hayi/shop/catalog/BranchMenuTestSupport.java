package vn.hayi.shop.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.MutableClock;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.identity.BackofficeAuth;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.identity.IdentityFixtures;
import vn.hayi.shop.platform.persistence.UuidBinary;

/**
 * A Branch with a real catalog, built through the Backoffice API as an admin, and the customer-facing reads of it:
 * menu, product detail and the cart's line check (API 02 §2, API 03). Sold-out states are set through the Sold-out
 * workspace action (API 08 §3, BE #215), as Staff set them.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class, IdentityFixtures.class })
abstract class BranchMenuTestSupport {

	@Autowired
	MockMvc mvc;

	@Autowired
	IdentityFixtures fixtures;

	@Autowired
	MutableClock clock;

	@Autowired
	JdbcClient jdbc;

	BackofficeAuth auth;

	Session admin;

	String branch;

	@BeforeEach
	void setUpBranchAndAdmin() throws Exception {
		this.auth = new BackofficeAuth(this.mvc, this.clock);
		this.admin = this.fixtures.openSession(this.fixtures.storeAdmin(IdentityFixtures.uniqueEmail()));
		this.branch = branch(true);
	}

	record Product(String id, List<String> variants) {
	}

	record Group(String id, List<String> items) {
	}

	// --- customer reads -----------------------------------------------------------------------------------------

	static String line(String ref, String productId, String variantId, int quantity, String... items) {
		StringBuilder ids = new StringBuilder();
		for (int i = 0; i < items.length; i++) {
			ids.append((i > 0) ? ", " : "").append('"').append(items[i]).append('"');
		}
		return "{\"ref\": \"%s\", \"productId\": \"%s\", \"variantId\": \"%s\", \"optionItemIds\": [%s], \"quantity\": %d}"
			.formatted(ref, productId, variantId, ids, quantity);
	}

	MockHttpServletResponse resolve(String... lines) throws Exception {
		return this.mvc.perform(post("/api/public/v1/branches/" + this.branch + "/catalog/resolve")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"lines\": [" + String.join(", ", lines) + "]}")).andReturn().getResponse();
	}

	static List<String> issues(String body, String ref) {
		return JsonPath.read(body, "$.lines[?(@.ref == '" + ref + "')].issues[*].code");
	}

	static List<String> issueTargets(String body, String ref, String field) {
		List<String> targets = JsonPath.read(body, "$.lines[?(@.ref == '" + ref + "')].issues[*]." + field);
		return targets.stream().filter(Objects::nonNull).toList();
	}

	MockHttpServletResponse productDetail(String idOrSlug) throws Exception {
		return this.mvc.perform(get("/api/public/v1/branches/" + this.branch + "/products/" + idOrSlug))
			.andReturn()
			.getResponse();
	}

	MockHttpServletResponse menu(String query) throws Exception {
		return menuOf(this.branch, query);
	}

	MockHttpServletResponse menuOf(String branchId, String query) throws Exception {
		return this.mvc.perform(get("/api/public/v1/branches/" + branchId + "/menu" + query)).andReturn().getResponse();
	}

	static Map<String, Object> node(String body, String categoryId) {
		List<Map<String, Object>> roots = JsonPath.read(body, "$.categories[?(@.categoryId == '" + categoryId + "')]");
		assertThat(roots).as(body).hasSize(1);
		return roots.getFirst();
	}

	static String availability(Map<String, Object> node, String productId) {
		return JsonPath.<List<String>>read(node, "$.products[?(@.productId == '" + productId + "')].availability")
			.getFirst();
	}

	static int fromPrice(Map<String, Object> node, String productId) {
		return JsonPath.<List<Integer>>read(node, "$.products[?(@.productId == '" + productId + "')].fromPrice")
			.getFirst();
	}

	// --- catalog set-up -----------------------------------------------------------------------------------------

	String branch(boolean active) throws Exception {
		String code = "M-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
		MockHttpServletResponse created = this.auth.perform(post("/api/backoffice/v1/branches")
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"branchCode": "%s", "name": "HaYi menu", "address": {"line": "1 Lê Lợi", "province": "TP.HCM"}}
					""".formatted(code)), this.admin, true);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		String id = JsonPath.read(created.getContentAsString(), "$.branchId");
		if (active) {
			this.jdbc.sql("UPDATE brn_branch SET status = 'ACTIVE' WHERE id = ?")
				.param(UuidBinary.toBytes(UUID.fromString(id)))
				.update();
		}
		return id;
	}

	String category(String parentId) throws Exception {
		String parent = (parentId != null) ? ", \"parentId\": \"" + parentId + "\"" : "";
		MockHttpServletResponse created = this.auth.perform(post("/api/backoffice/v1/categories")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"slug\": \"mn-" + UUID.randomUUID().toString().substring(0, 8) + "\", \"name\": \"Menu\""
					+ parent + "}"), this.admin, true);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		return JsonPath.read(created.getContentAsString(), "$.categoryId");
	}

	/** An {@code ACTIVE} Product in {@code categoryId} with one Variant per price, the first one the default. */
	Product product(String categoryId, long... prices) throws Exception {
		Product product = draft(categoryId, prices);
		MockHttpServletResponse activated = this.auth.perform(
				post("/api/backoffice/v1/products/" + product.id + "/activate"), this.admin, true);
		assertThat(activated.getStatus()).as(activated.getContentAsString()).isEqualTo(200);
		return product;
	}

	Product draft(String categoryId, long... prices) throws Exception {
		String code = ("mn-" + UUID.randomUUID().toString().substring(0, 8)).toUpperCase();
		StringBuilder variants = new StringBuilder();
		for (int i = 0; i < prices.length; i++) {
			variants.append((i > 0) ? ", " : "")
				.append("{\"sku\": \"%s-%d\", \"name\": \"S%d\", \"basePrice\": %d, \"isDefault\": %b}".formatted(code, i,
						i, prices[i], i == 0));
		}
		MockHttpServletResponse created = this.auth.perform(post("/api/backoffice/v1/products")
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"productCode": "%s", "name": "Món %s", "slug": "%s", "primaryCategoryId": "%s", "variants": [%s]}
					""".formatted(code, code, code.toLowerCase(), categoryId, variants)), this.admin, true);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		String body = created.getContentAsString();
		return new Product(JsonPath.read(body, "$.productId"), JsonPath.read(body, "$.variants[*].variantId"));
	}

	Group group(int min, String type, int items) throws Exception {
		String code = ("mng-" + UUID.randomUUID().toString().substring(0, 8)).toUpperCase();
		StringBuilder list = new StringBuilder();
		for (int i = 0; i < items; i++) {
			list.append((i > 0) ? ", " : "").append("{\"code\": \"I").append(i).append("\", \"name\": \"Item\"}");
		}
		MockHttpServletResponse created = this.auth.perform(post("/api/backoffice/v1/option-groups")
			.contentType(MediaType.APPLICATION_JSON)
			.content("""
					{"code": "%s", "name": "Nhóm", "selectionType": "%s", "minSelect": %d, "maxSelect": 1, "items": [%s]}
					""".formatted(code, type, min, list)), this.admin, true);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		String body = created.getContentAsString();
		return new Group(JsonPath.read(body, "$.optionGroupId"), JsonPath.read(body, "$.items[*].optionItemId"));
	}

	void attach(String productId, String groupId) throws Exception {
		String etag = this.auth.perform(get("/api/backoffice/v1/products/" + productId), this.admin, false)
			.getHeader("ETag");
		MockHttpServletResponse attached = this.auth.perform(put("/api/backoffice/v1/products/" + productId
				+ "/option-groups")
			.contentType(MediaType.APPLICATION_JSON)
			.header("If-Match", etag)
			.content("{\"groups\": [{\"optionGroupId\": \"" + groupId + "\"}]}"), this.admin, true);
		assertThat(attached.getStatus()).as(attached.getContentAsString()).isEqualTo(200);
	}

	void overrides(String productId, String json) throws Exception {
		String etag = this.auth.perform(get("/api/backoffice/v1/products/" + productId), this.admin, false)
			.getHeader("ETag");
		MockHttpServletResponse put = this.auth.perform(put("/api/backoffice/v1/products/" + productId
				+ "/option-item-overrides")
			.contentType(MediaType.APPLICATION_JSON)
			.header("If-Match", etag)
			.content(json), this.admin, true);
		assertThat(put.getStatus()).as(put.getContentAsString()).isEqualTo(200);
	}

	void list(String productId) throws Exception {
		MockHttpServletResponse listed = this.auth.perform(put("/api/backoffice/v1/branches/" + this.branch
				+ "/listings/" + productId)
			.contentType(MediaType.APPLICATION_JSON)
			.header("If-Match", "\"v0\"")
			.content("{\"availabilityState\": \"AVAILABLE\"}"), this.admin, true);
		assertThat(listed.getStatus()).as(listed.getContentAsString()).isEqualTo(200);
	}

	void unlist(String productId) throws Exception {
		assertThat(this.auth.perform(post("/api/backoffice/v1/branches/" + this.branch + "/listings/" + productId
				+ "/unlist"), this.admin, true).getStatus()).isEqualTo(200);
	}

	void listVariant(Product product, String variantId, String json) throws Exception {
		long version = this.jdbc.sql("SELECT version FROM cat_branch_product_listing WHERE branch_id = ? AND product_id = ?")
			.params(UuidBinary.toBytes(UUID.fromString(this.branch)), UuidBinary.toBytes(UUID.fromString(product.id)))
			.query(Long.class)
			.single();
		MockHttpServletResponse put = this.auth.perform(put("/api/backoffice/v1/branches/" + this.branch
				+ "/listings/" + product.id + "/variants/" + variantId)
			.contentType(MediaType.APPLICATION_JSON)
			.header("If-Match", "\"v" + version + "\"")
			.content(json), this.admin, true);
		assertThat(put.getStatus()).as(put.getContentAsString()).isEqualTo(200);
	}

	// --- Sold-out workspace (API 08 §3) -------------------------------------------------------------------------

	/** Sets the listing's state ({@code SOLD_OUT}, {@code PAUSED} or {@code AVAILABLE}) through the action. */
	void seedListing(String productId, String state) throws Exception {
		soldOutAction(this.admin, actionFor(state), "{\"type\": \"PRODUCT\", \"id\": \"" + productId + "\"}", null);
	}

	void seedVariant(Product product, String variantId, String state) throws Exception {
		soldOutAction(this.admin, actionFor(state),
				"{\"type\": \"VARIANT\", \"id\": \"" + variantId + "\", \"productId\": \"" + product.id + "\"}", null);
	}

	void soldOutOption(String itemId) throws Exception {
		soldOutAction(this.admin, "SOLD_OUT_NOW", "{\"type\": \"OPTION_ITEM\", \"id\": \"" + itemId + "\"}", null);
	}

	/** Runs the action and expects {@code 200}; returns the body. */
	String soldOutAction(Session staff, String action, String target, String reason) throws Exception {
		MockHttpServletResponse response = postSoldOutAction(staff, action, target, reason);
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
		return response.getContentAsString();
	}

	MockHttpServletResponse postSoldOutAction(Session staff, String action, String target, String reason)
			throws Exception {
		return postSoldOutAction(staff, action, target, reason, null);
	}

	/** With {@code until} for {@code SOLD_OUT_UNTIL} / {@code EXTEND} ({@code null}: not sent). */
	MockHttpServletResponse postSoldOutAction(Session staff, String action, String target, String reason,
			java.time.Instant until) throws Exception {
		String why = (reason != null) ? ", \"reason\": \"" + reason + "\"" : "";
		String end = (until != null) ? ", \"until\": \"" + until + "\"" : "";
		return this.auth.perform(post("/api/backoffice/v1/branches/" + this.branch + "/sold-out/actions")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"action\": \"" + action + "\", \"target\": " + target + why + end + "}"), staff, true);
	}

	private static String actionFor(String state) {
		return switch (state) {
			case "SOLD_OUT" -> "SOLD_OUT_NOW";
			case "PAUSED" -> "PAUSE";
			case "AVAILABLE" -> "REOPEN_NOW";
			default -> throw new IllegalArgumentException(state);
		};
	}

	static void assertProblem(MockHttpServletResponse response, int status, String code) throws Exception {
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(status);
		assertThat(JsonPath.<String>read(response.getContentAsString(), "$.code")).isEqualTo(code);
	}

}
