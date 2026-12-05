package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.identity.BackofficeAuth.Session;
import vn.hayi.shop.shared.contact.PhoneMask;

/**
 * Staff place an order on a Customer's behalf (BE #142, API 04 §3.5 and its rules (a)–(g), API 07 §2): the same T1 as
 * Create Order, without a Cart. Over the fixture of {@link CustomerOrderTestSupport}.
 */
class OrderOnBehalfTest extends CustomerOrderTestSupport {

	@Test
	void staffFindTheCustomerByPhoneAndSeeTheFullPhoneOnlyWithPiiView() throws Exception {
		Session staff = staffAt(this.branch, "STAFF");

		MockHttpServletResponse found = perform(staff,
				get("/api/backoffice/v1/customers").param("phone", PhoneMask.national(this.customer.phone())));

		assertThat(found.getStatus()).as(found.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<Map<String, Object>>read(found.getContentAsString(), "$.items[0]"))
			.containsEntry("customerId", this.customer.customerId().toString())
			.containsEntry("displayName", "Ngọc Hà")
			.containsEntry("phoneMasked", PhoneMask.mask(this.customer.phone()))
			.containsEntry("phone", PhoneMask.national(this.customer.phone()));
		assertThat(JsonPath.<List<Object>>read(perform(staff,
				get("/api/backoffice/v1/customers").param("phone", "0399999999")).getContentAsString(), "$.items"))
			.isEmpty();
		assertProblem(perform(staff, get("/api/backoffice/v1/customers").param("phone", "abc")), 400,
				"VALIDATION_FAILED");
		assertProblem(perform(staffAt(this.branch, "BARISTA"),
				get("/api/backoffice/v1/customers").param("phone", this.customer.phone())), 403, "PERMISSION_DENIED");
	}

	@Test
	void anOrderOnBehalfGoesThroughT1WithoutTouchingTheCustomersCart() throws Exception {
		Session staff = staffAt(this.branch, "STAFF");
		add(this.customer, this.branch, 1);
		String preview = previewOnBehalf(staff, this.branch, onBehalf(2, null));

		MockHttpServletResponse created = createOnBehalf(staff, this.branch,
				onBehalf(2, JsonPath.read(preview, "$.fingerprint")), UUID.randomUUID());

		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		String orderId = JsonPath.read(created.getContentAsString(), "$.orderId");
		assertThat(created.getHeader("Location"))
			.isEqualTo("/api/backoffice/v1/branches/" + this.branch + "/orders/" + orderId);
		assertThat(JsonPath.<Integer>read(created.getContentAsString(), "$.grandTotal")).isEqualTo(140000);
		assertThat(JsonPath.<String>read(created.getContentAsString(), "$.payment.method")).isEqualTo("PAY_AT_STORE");
		assertThat(row("SELECT source, BIN_TO_UUID(customer_id) AS customer, recipient_name, self_cancel_deadline"
				+ " IS NOT NULL AS deadline FROM ord_order WHERE id = UUID_TO_BIN(?)", orderId))
			.containsEntry("source", "STAFF")
			.containsEntry("customer", this.customer.customerId().toString())
			.containsEntry("recipient_name", "Chị Lan")
			.containsEntry("deadline", 1L);
		assertThat(row("SELECT actor_persona, actor_user_id IS NOT NULL AS actor FROM ord_order_status_history"
				+ " WHERE order_id = UUID_TO_BIN(?)", orderId))
			.containsEntry("actor_persona", "STAFF")
			.containsEntry("actor", 1L);
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'OrderCreated'", orderId)).isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM ful_capacity_claim WHERE order_id = UUID_TO_BIN(?)"
				+ " AND status = 'ACTIVE' AND items_count = 2", orderId)).isEqualTo(1);
		convertCart(orderId);
		assertThat(cartItems(this.customer, this.branch)).as("the Customer's own Cart is left alone, also by the relay")
			.isEqualTo(1);

		MockHttpServletResponse mine = perform(this.customer, get("/api/customer/v1/orders/" + orderId));
		assertThat(JsonPath.<List<String>>read(mine.getContentAsString(), "$.allowedActions"))
			.as("the Customer may self-cancel it like their own (rule (f))")
			.containsExactly("CANCEL");
	}

	@Test
	void aStoreWideCallerPlacesItAsAdmin() throws Exception {
		Session admin = storeAdmin();
		String preview = previewOnBehalf(admin, this.branch, onBehalf(1, null));

		MockHttpServletResponse created = createOnBehalf(admin, this.branch,
				onBehalf(1, JsonPath.read(preview, "$.fingerprint")), UUID.randomUUID());

		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		assertThat(row("SELECT source FROM ord_order WHERE id = UUID_TO_BIN(?)",
				JsonPath.<String>read(created.getContentAsString(), "$.orderId")))
			.containsEntry("source", "ADMIN");
	}

	@Test
	void anyChangeSinceThePreviewNeedsTheNewFingerprint() throws Exception {
		Session staff = staffAt(this.branch, "STAFF");
		String before = previewOnBehalf(staff, this.branch, onBehalf(1, null));
		this.prices.put(this.latte, 65000L);

		MockHttpServletResponse refused = createOnBehalf(staff, this.branch,
				onBehalf(1, JsonPath.read(before, "$.fingerprint")), UUID.randomUUID());

		assertProblem(refused, 422, "PRICING_ACK_REQUIRED");
		String fresh = JsonPath.read(refused.getContentAsString(), "$.pricing.fingerprint");
		assertThat(fresh).isNotEqualTo(JsonPath.read(before, "$.fingerprint"));
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE customer_id = UUID_TO_BIN(?)",
				this.customer.customerId().toString())).isZero();

		MockHttpServletResponse agreed = createOnBehalf(staff, this.branch, onBehalf(1, fresh), UUID.randomUUID());
		assertThat(agreed.getStatus()).as(agreed.getContentAsString()).isEqualTo(201);
		assertThat(JsonPath.<Integer>read(agreed.getContentAsString(), "$.grandTotal")).isEqualTo(75000);
	}

	/** Review of PR #143: the fingerprint names the Customer, so a preview for one cannot place an order for another. */
	@Test
	void aPreviewForOneCustomerCannotPlaceAnOrderForAnother() throws Exception {
		Session staff = staffAt(this.branch, "STAFF");
		Customer other = signIn("Minh");
		String fingerprint = JsonPath.read(previewOnBehalf(staff, this.branch, onBehalf(1, null)), "$.fingerprint");

		MockHttpServletResponse refused = createOnBehalf(staff, this.branch,
				onBehalf(1, fingerprint).replace(this.customer.customerId().toString(), other.customerId().toString()),
				UUID.randomUUID());

		assertProblem(refused, 422, "PRICING_ACK_REQUIRED");
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE customer_id = UUID_TO_BIN(?)",
				other.customerId().toString())).isZero();
	}

	@Test
	void theSameErrorsAsCreateOrder() throws Exception {
		Session staff = staffAt(this.branch, "STAFF");
		UUID small = branchWithPickup(1);
		Session smallStaff = staffAt(small, "STAFF");
		placeOrder(signIn("Minh"), small, 1);
		String full = previewOnBehalf(smallStaff, small, onBehalf(1, null));
		assertThat(JsonPath.<String>read(full, "$.pricingResult")).isEqualTo("BLOCKED");

		assertProblem(createOnBehalf(smallStaff, small, onBehalf(1, JsonPath.read(full, "$.fingerprint")),
				UUID.randomUUID()), 422, "CHECKOUT_BLOCKED");
		String fingerprint = JsonPath.read(previewOnBehalf(staff, this.branch, onBehalf(1, null)), "$.fingerprint");
		assertProblem(createOnBehalf(staff, this.branch, onBehalf(1, fingerprint), null), 428,
				"IDEMPOTENCY_KEY_REQUIRED");
		assertProblem(createOnBehalf(staff, this.branch,
				onBehalf(1, fingerprint).replace(this.customer.customerId().toString(), UUID.randomUUID().toString()),
				UUID.randomUUID()), 404, "CUSTOMER_PROFILE_NOT_FOUND");
		assertProblem(createOnBehalf(staff, this.branch, onBehalf(1, null), UUID.randomUUID()), 400,
				"VALIDATION_FAILED");
		assertProblem(createOnBehalf(staff, this.branch,
				onBehalf(1, fingerprint).replace("\"recipient\"", "\"couponCode\": \"HAYI10\", \"recipient\""),
				UUID.randomUUID()), 400, "VALIDATION_FAILED");
		assertProblem(createOnBehalf(staff, this.branch,
				onBehalf(1, fingerprint).replace("\"0912345678\"", "\"12\""), UUID.randomUUID()), 400,
				"VALIDATION_FAILED");
		assertProblem(createOnBehalf(staffAt(small, "STAFF"), this.branch, onBehalf(1, fingerprint),
				UUID.randomUUID()), 403, "BRANCH_SCOPE_DENIED");
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE customer_id = UUID_TO_BIN(?)",
				this.customer.customerId().toString())).isZero();
	}

	@Test
	void theSameIdempotencyKeyReplaysTheOrder() throws Exception {
		Session staff = staffAt(this.branch, "STAFF");
		String json = onBehalf(1, JsonPath.read(previewOnBehalf(staff, this.branch, onBehalf(1, null)), "$.fingerprint"));
		UUID key = UUID.randomUUID();

		MockHttpServletResponse first = createOnBehalf(staff, this.branch, json, key);
		MockHttpServletResponse second = createOnBehalf(staff, this.branch, json, key);

		assertThat(first.getStatus()).as(first.getContentAsString()).isEqualTo(201);
		assertThat(second.getHeader("Idempotent-Replayed")).isEqualTo("true");
		assertThat(second.getContentAsString()).isEqualTo(first.getContentAsString());
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE customer_id = UUID_TO_BIN(?)",
				this.customer.customerId().toString())).isEqualTo(1);
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	/** One line of {@code quantity} lattes with oat milk for the fixture Customer, picked up by "Chị Lan". */
	private String onBehalf(int quantity, String fingerprint) {
		return ("{\"customerId\": \"%s\", \"lines\": [{\"productId\": \"%s\", \"variantId\": \"%s\", "
				+ "\"optionItemIds\": [\"%s\"], \"quantity\": %d}], \"fulfillment\": {\"type\": \"PICKUP\", "
				+ "\"timing\": \"SCHEDULED\", \"requestedDate\": \"%s\", \"slotStart\": \"09:30\"}, "
				+ "\"recipient\": {\"name\": \"Chị Lan\", \"phone\": \"0912345678\"}%s}")
			.formatted(this.customer.customerId(), this.latte, this.variant, this.oatMilk, quantity, DAY,
					(fingerprint != null) ? ", \"acknowledgedFingerprint\": \"" + fingerprint + "\"" : "");
	}

	private String previewOnBehalf(Session staff, UUID branchId, String json) throws Exception {
		MockHttpServletResponse preview = perform(staff,
				post("/api/backoffice/v1/branches/" + branchId + "/orders/preview")
					.contentType(MediaType.APPLICATION_JSON)
					.content(json));
		assertThat(preview.getStatus()).as(preview.getContentAsString()).isEqualTo(200);
		return preview.getContentAsString();
	}

	private MockHttpServletResponse createOnBehalf(Session staff, UUID branchId, String json, UUID key)
			throws Exception {
		MockHttpServletRequestBuilder request = post("/api/backoffice/v1/branches/" + branchId + "/orders")
			.contentType(MediaType.APPLICATION_JSON)
			.content(json);
		if (key != null) {
			request = request.header("Idempotency-Key", key.toString());
		}
		return perform(staff, request);
	}

}
