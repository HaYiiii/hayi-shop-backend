package vn.hayi.shop.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * Decision BN1 (BE #232): a {@code SOLD_OUT} with {@code soldOutUntil} blocks only pickups before it ends; a
 * {@code SOLD_OUT} without end time and {@code PAUSED} block every pickup. Checked at the Product, Variant and
 * OptionItem levels, with the indirect causes (every size out, a required option group with nothing left), in the
 * public menu, product detail and cart validation ({@code catalog/resolve}); checkout is in
 * {@link SoldOutCheckoutTest}. Every read passes the pickup time as {@code at} (AK2, D3g).
 */
class SoldOutPickupTimeTest extends BranchMenuTestSupport {

	/** Ends tomorrow at 14:00 Branch time. */
	Instant until;

	/** Tomorrow 13:30: before the end, blocked. */
	Instant before;

	/** Tomorrow 14:00: exactly at the end, allowed. */
	Instant atEnd;

	/** The day after tomorrow 10:00: another day, allowed. */
	Instant nextDay;

	@BeforeEach
	void pickupTimes() {
		LocalDate tomorrow = LocalDate.ofInstant(this.clock.instant(), BranchTime.DEFAULT_ZONE).plusDays(1);
		this.until = local(tomorrow, 14, 0);
		this.before = local(tomorrow, 13, 30);
		this.atEnd = this.until;
		this.nextDay = local(tomorrow.plusDays(1), 10, 0);
	}

	@Test
	void aProductSoldOutUntilATimeBlocksOnlyEarlierPickups() throws Exception {
		Product latte = product(category(null), 45000);
		list(latte.id());

		timed("PRODUCT", latte.id());

		assertThat(menuState(latte, this.before)).isEqualTo("SOLD_OUT");
		assertThat(this.<String>detail(latte, this.before, "$.availability")).isEqualTo("SOLD_OUT");
		assertThat(issuesAt(this.before, line("a", latte.id(), latte.variants().getFirst(), 1)))
			.contains("PRODUCT_SOLD_OUT");
		for (Instant later : List.of(this.atEnd, this.nextDay)) {
			assertThat(menuState(latte, later)).as(later.toString()).isEqualTo("AVAILABLE");
			assertThat(this.<String>detail(latte, later, "$.availability")).as(later.toString()).isEqualTo("AVAILABLE");
			assertThat(issuesAt(later, line("a", latte.id(), latte.variants().getFirst(), 1))).as(later.toString())
				.isEmpty();
		}
	}

	@Test
	void aSizeSoldOutUntilATimeBlocksOnlyEarlierPickups() throws Exception {
		Product latte = product(category(null), 45000, 55000);
		list(latte.id());
		String large = latte.variants().get(1);
		Product single = product(category(null), 30000);
		list(single.id());

		timed("VARIANT", large, latte.id());
		timed("VARIANT", single.variants().getFirst(), single.id());

		assertThat(issuesAt(this.before, line("a", latte.id(), large, 1))).containsExactly("VARIANT_SOLD_OUT");
		assertThat(this.<String>detail(latte, this.before, "$.variants[1].availability")).isEqualTo("SOLD_OUT");
		assertThat(menuState(single, this.before)).as("its only size out (AH3)").isEqualTo("SOLD_OUT");
		assertThat(issuesAt(this.before, line("b", single.id(), single.variants().getFirst(), 1)))
			.contains("VARIANT_SOLD_OUT");
		for (Instant later : List.of(this.atEnd, this.nextDay)) {
			assertThat(issuesAt(later, line("a", latte.id(), large, 1))).as(later.toString()).isEmpty();
			assertThat(this.<String>detail(latte, later, "$.variants[1].availability")).as(later.toString())
				.isEqualTo("AVAILABLE");
			assertThat(menuState(single, later)).as(later.toString()).isEqualTo("AVAILABLE");
			assertThat(issuesAt(later, line("b", single.id(), single.variants().getFirst(), 1))).as(later.toString())
				.isEmpty();
		}
	}

	@Test
	void anOptionSoldOutUntilATimeBlocksOnlyEarlierPickups() throws Exception {
		Product latte = product(category(null), 45000);
		list(latte.id());
		Group milk = group(1, "SINGLE", 1);
		attach(latte.id(), milk.id());
		String oat = milk.items().getFirst();

		timed("OPTION_ITEM", oat);

		assertThat(issuesAt(this.before, line("a", latte.id(), latte.variants().getFirst(), 1, oat)))
			.contains("OPTION_ITEM_SOLD_OUT", "REQUIRED_OPTION_GROUP_UNSATISFIABLE");
		assertThat(this.<String>detail(latte, this.before, "$.optionGroups[0].items[0].availability"))
			.isEqualTo("SOLD_OUT");
		assertThat(menuState(latte, this.before)).as("required group with nothing left (AH3)").isEqualTo("SOLD_OUT");
		for (Instant later : List.of(this.atEnd, this.nextDay)) {
			assertThat(issuesAt(later, line("a", latte.id(), latte.variants().getFirst(), 1, oat))).as(later.toString())
				.isEmpty();
			assertThat(this.<String>detail(latte, later, "$.optionGroups[0].items[0].availability"))
				.as(later.toString())
				.isEqualTo("AVAILABLE");
			assertThat(menuState(latte, later)).as(later.toString()).isEqualTo("AVAILABLE");
		}
	}

	@Test
	void soldOutNowAndPausedBlockEveryPickupAtEachLevel() throws Exception {
		for (String action : List.of("SOLD_OUT_NOW", "PAUSE")) {
			Product product = product(category(null), 45000);
			list(product.id());
			Product sized = product(category(null), 45000, 55000);
			list(sized.id());
			Product optioned = product(category(null), 45000);
			list(optioned.id());
			Group milk = group(1, "SINGLE", 1);
			attach(optioned.id(), milk.id());
			String item = milk.items().getFirst();

			soldOutAction(this.admin, action, target("PRODUCT", product.id(), null), null);
			soldOutAction(this.admin, action, target("VARIANT", sized.variants().get(1), sized.id()), null);
			soldOutAction(this.admin, action, target("OPTION_ITEM", item, null), null);

			for (Instant pickup : List.of(this.before, this.atEnd, this.nextDay)) {
				String when = action + " at " + pickup;
				assertThat(issuesAt(pickup, line("a", product.id(), product.variants().getFirst(), 1))).as(when)
					.containsAnyOf("PRODUCT_SOLD_OUT", "PRODUCT_PAUSED");
				assertThat(issuesAt(pickup, line("b", sized.id(), sized.variants().get(1), 1))).as(when)
					.contains("VARIANT_SOLD_OUT");
				assertThat(issuesAt(pickup, line("c", optioned.id(), optioned.variants().getFirst(), 1, item))).as(when)
					.contains("OPTION_ITEM_SOLD_OUT");
				assertThat(menuState(product, pickup)).as(when).isIn("SOLD_OUT", "PAUSED");
			}
		}
	}

	// --- helpers ------------------------------------------------------------------------------------------------

	private static Instant local(LocalDate day, int hour, int minute) {
		return BranchTime.toInstant(day, LocalTime.of(hour, minute), BranchTime.DEFAULT_ZONE);
	}

	/** SOLD_OUT_UNTIL {@link #until} on the target; {@code productId} for a Variant. */
	private void timed(String type, String id, String... productId) throws Exception {
		MockHttpServletResponse response = postSoldOutAction(this.admin, "SOLD_OUT_UNTIL",
				target(type, id, (productId.length > 0) ? productId[0] : null), null, this.until);
		assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(200);
	}

	private static String target(String type, String id, String productId) {
		String product = (productId != null) ? ", \"productId\": \"" + productId + "\"" : "";
		return "{\"type\": \"" + type + "\", \"id\": \"" + id + "\"" + product + "}";
	}

	private String menuState(Product product, Instant at) throws Exception {
		MockHttpServletResponse menu = menu("?at=" + at);
		assertThat(menu.getStatus()).as(menu.getContentAsString()).isEqualTo(200);
		List<String> states = JsonPath.read(menu.getContentAsString(),
				"$..products[?(@.productId == '" + product.id() + "')].availability");
		assertThat(states).as("on the menu").hasSize(1);
		return states.getFirst();
	}

	private <T> T detail(Product product, Instant at, String path) throws Exception {
		MockHttpServletResponse detail = productDetail(product.id() + "?at=" + at);
		assertThat(detail.getStatus()).as(detail.getContentAsString()).isEqualTo(200);
		return JsonPath.read(detail.getContentAsString(), path);
	}

	/** The issue codes of the one line, resolved for a pickup at {@code at}. */
	private List<String> issuesAt(Instant at, String line) throws Exception {
		MockHttpServletResponse resolved = this.mvc
			.perform(post("/api/public/v1/branches/" + this.branch + "/catalog/resolve")
				.contentType(MediaType.APPLICATION_JSON)
				.content("{\"lines\": [" + line + "], \"at\": \"" + at + "\"}"))
			.andReturn()
			.getResponse();
		assertThat(resolved.getStatus()).as(resolved.getContentAsString()).isEqualTo(200);
		Map<String, Object> first = JsonPath.read(resolved.getContentAsString(), "$.lines[0]");
		assertThat(first).isNotNull();
		return JsonPath.read(resolved.getContentAsString(), "$.lines[0].issues[*].code");
	}

}
