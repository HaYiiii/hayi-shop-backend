package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;

import com.jayway.jsonpath.JsonPath;
import vn.hayi.shop.cart.api.CheckoutForOrders;
import vn.hayi.shop.payment.PaymentConfigFixtures;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.promotion.domain.CouponCode;
import vn.hayi.shop.promotion.domain.CouponCodeRepository;
import vn.hayi.shop.promotion.domain.Promotion;
import vn.hayi.shop.promotion.domain.PromotionConfig;
import vn.hayi.shop.promotion.domain.PromotionConfig.ActivationType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Benefit;
import vn.hayi.shop.promotion.domain.PromotionConfig.BenefitType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Eligibility;
import vn.hayi.shop.promotion.domain.PromotionConfig.Scope;
import vn.hayi.shop.promotion.domain.PromotionConfig.ScopeType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Stacking;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingGroup;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingMode;
import vn.hayi.shop.promotion.domain.PromotionRepository;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * Create Order of a PICKUP order paid at the store (BE #123, API 03 §3, AGGREGATE-MAP T1, Decision BA), over the
 * fixture of {@link CustomerOrderTestSupport}.
 */
class CreateOrderTest extends CustomerOrderTestSupport {

	@Autowired
	CheckoutForOrders checkoutForOrders;

	@Autowired
	PromotionRepository promotions;

	@Autowired
	CouponCodeRepository couponCodes;

	@Test
	void anOrderIsPendingWithItsPaymentOutboxEventAndTheCartConverted() throws Exception {
		add(this.customer, this.branch, 2);
		String preview = preview(this.customer, this.branch);

		MockHttpServletResponse created = create(this.customer, order(this.branch, preview, null), UUID.randomUUID());

		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		String body = created.getContentAsString();
		String orderId = JsonPath.read(body, "$.orderId");
		assertThat(created.getHeader("Location")).isEqualTo("/api/customer/v1/orders/" + orderId);
		assertThat(JsonPath.<String>read(body, "$.orderCode")).matches("HY\\d{6}[0-9A-HJKMNP-TV-Z]{5}");
		assertThat(JsonPath.<String>read(body, "$.status")).isEqualTo("PENDING");
		assertThat(JsonPath.<Integer>read(body, "$.grandTotal")).isEqualTo(140000);
		assertThat(JsonPath.<String>read(body, "$.payment.method")).isEqualTo("PAY_AT_STORE");
		assertThat(JsonPath.<String>read(body, "$.payment.settlementStatus")).isEqualTo("UNPAID");
		assertThat(JsonPath.<Integer>read(body, "$.payment.requiredPrepaymentAmount")).isZero();
		assertThat(body).contains("\"paymentDueAt\":null", "\"nextAction\":null");

		Map<String, Object> order = row("SELECT status, grand_total, recipient_name, recipient_phone, slot_start_time,"
				+ " CAST(slot_end_time AS CHAR) AS slot_end, self_cancel_deadline, requested_start_at, capacity_claim_id"
				+ " FROM ord_order WHERE id = UUID_TO_BIN(?)", orderId);
		assertThat(order).containsEntry("status", "PENDING").containsEntry("grand_total", 140000L)
			.containsEntry("recipient_name", "Ngọc Hà").containsEntry("recipient_phone", this.customer.phone())
			.containsEntry("slot_end", "10:00:00");
		Instant slotStart = ZonedDateTime.of(DAY, LocalTime.of(9, 30), BranchTime.DEFAULT_ZONE).toInstant();
		assertThat(((java.time.LocalDateTime) order.get("self_cancel_deadline")).toInstant(java.time.ZoneOffset.UTC))
			.as("slot start − 60 min (Decision BA1)")
			.isEqualTo(slotStart.minusSeconds(3600));
		Map<String, Object> item = row("SELECT line_no, product_name_snapshot, variant_name_snapshot, quantity,"
				+ " unit_base_price, unit_options_price, unit_price, gross_line_total FROM ord_order_item"
				+ " WHERE order_id = UUID_TO_BIN(?)", orderId);
		assertThat(item).containsEntry("product_name_snapshot", "Matcha Latte").containsEntry("quantity", 2)
			.containsEntry("unit_base_price", 60000L).containsEntry("unit_options_price", 10000L)
			.containsEntry("unit_price", 70000L).containsEntry("gross_line_total", 140000L);
		assertThat(count("SELECT COUNT(*) FROM ord_order_item_option o JOIN ord_order_item i ON i.id = o.order_item_id"
				+ " WHERE i.order_id = UUID_TO_BIN(?) AND o.option_item_name_snapshot = 'Sữa yến mạch'", orderId))
			.isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM ord_order_status_history WHERE order_id = UUID_TO_BIN(?)"
				+ " AND to_status = 'PENDING' AND command = 'CreateOrder'", orderId)).isEqualTo(1);
		assertThat(row("SELECT payment_method, settlement_status, payable_amount, required_prepayment_amount"
				+ " FROM pay_payment WHERE order_id = UUID_TO_BIN(?)", orderId))
			.containsEntry("payment_method", "PAY_AT_STORE").containsEntry("settlement_status", "UNPAID")
			.containsEntry("payable_amount", 140000L).containsEntry("required_prepayment_amount", 0L);
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_event WHERE aggregate_id = UUID_TO_BIN(?)"
				+ " AND event_type = 'OrderCreated' AND status = 'PENDING'", orderId)).isEqualTo(1);
		assertThat(row("SELECT used_orders, used_items FROM ful_slot_capacity WHERE branch_id = UUID_TO_BIN(?)"
				+ " AND slot_date = ? AND slot_start_time = '09:30:00'", this.branch.toString(), DAY))
			.containsEntry("used_orders", 1).containsEntry("used_items", 2);
		assertThat(count("SELECT COUNT(*) FROM ful_capacity_claim WHERE order_id = UUID_TO_BIN(?)"
				+ " AND status = 'ACTIVE' AND id = ?", orderId, order.get("capacity_claim_id"))).isEqualTo(1);
		assertThat(row("SELECT status FROM crt_cart WHERE customer_id = UUID_TO_BIN(?) ORDER BY created_at DESC"
				+ " LIMIT 1", this.customer.customerId().toString()))
			.as("still ACTIVE until the relay delivers OrderCreated (BA4)")
			.containsEntry("status", "ACTIVE");

		convertCart(orderId);
		assertThat(row("SELECT status, BIN_TO_UUID(converted_order_id) AS converted FROM crt_cart"
				+ " WHERE customer_id = (SELECT customer_id FROM ord_order WHERE id = UUID_TO_BIN(?))", orderId))
			.containsEntry("status", "CONVERTED").containsEntry("converted", orderId);
		assertThat(cartItems(this.customer, this.branch)).as("no ACTIVE Cart any more").isZero();
	}

	/**
	 * Until Create Order gives Promotions (BE #262), the preview shows none either: the Order is never placed at a
	 * total higher than the preview showed (API 03, Decision BT2).
	 */
	@Test
	void thePreviewNeverShowsADiscountTheOrderDoesNotGive() throws Exception {
		Instant now = this.clock.instant();
		Promotion automatic = Promotion.draft(promotion(ActivationType.AUTOMATIC), now);
		automatic.schedule(now);
		this.promotions.save(automatic);
		Promotion coupon = Promotion.draft(promotion(ActivationType.COUPON), now);
		coupon.schedule(now);
		this.promotions.save(coupon);
		String code = "O" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
		this.couponCodes.save(CouponCode.issue(coupon.getId(), code, now));
		add(this.customer, this.branch, 2);
		MockHttpServletResponse attached = perform(this.customer,
				put("/api/customer/v1/branches/" + this.branch + "/cart/coupon").contentType(MediaType.APPLICATION_JSON)
					.content("{\"couponCode\": \"%s\"}".formatted(code)));
		assertThat(attached.getStatus()).as(attached.getContentAsString()).isEqualTo(200);

		String preview = preview(this.customer, this.branch);
		MockHttpServletResponse created = create(this.customer, order(this.branch, preview, null), UUID.randomUUID());

		assertThat(JsonPath.<List<?>>read(preview, "$.appliedPromotions")).isEmpty();
		assertThat(JsonPath.<Integer>read(preview, "$.totals.grandTotal")).isEqualTo(140000);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		assertThat(JsonPath.<Integer>read(created.getContentAsString(), "$.grandTotal"))
			.isEqualTo(JsonPath.<Integer>read(preview, "$.totals.grandTotal"));
	}

	private PromotionConfig promotion(ActivationType activation) {
		return new PromotionConfig("O" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(),
				"Giảm 10%", null, activation, 0, null, null, new Benefit(BenefitType.PERCENTAGE, 1000, null),
				new Scope(ScopeType.ORDER, null), new Stacking(StackingMode.STACKABLE, StackingGroup.ORDER_DISCOUNT, null),
				new Eligibility(List.of(this.branch), null, null, null, null, null, false), null, null, null);
	}

	@Test
	void aQrOrderOwesItsDepositByTheDueTime() throws Exception {
		PaymentConfigFixtures.offerQr(this.jdbc, this.branch, "PARTIAL_PREPAYMENT_REQUIRED", "FIXED", 50_000L);
		add(this.customer, this.branch, 2);
		String preview = preview(this.customer, this.branch);
		this.clock.freeze();
		try {
			Instant placedAt = this.clock.instant();

			MockHttpServletResponse created = create(this.customer, byQr(order(this.branch, preview, null)),
					UUID.randomUUID());

			assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
			String body = created.getContentAsString();
			String orderId = JsonPath.read(body, "$.orderId");
			assertThat(JsonPath.<String>read(body, "$.payment.method")).isEqualTo("MANUAL_QR_TRANSFER");
			assertThat(JsonPath.<String>read(body, "$.payment.settlementStatus")).isEqualTo("UNPAID");
			assertThat(JsonPath.<Integer>read(body, "$.payment.requiredPrepaymentAmount")).isEqualTo(50_000);
			assertThat(Instant.parse(JsonPath.read(body, "$.payment.paymentDueAt")))
				.isEqualTo(placedAt.plusSeconds(15 * 60));
			assertThat(JsonPath.<String>read(body, "$.payment.nextAction")).isEqualTo("PAY_BY_QR");
			assertThat(row("SELECT payment_method, prepayment_requirement, payable_amount, required_prepayment_amount"
					+ " FROM pay_payment WHERE order_id = UUID_TO_BIN(?)", orderId))
				.containsEntry("payment_method", "MANUAL_QR_TRANSFER")
				.containsEntry("prepayment_requirement", "PARTIAL_PREPAYMENT_REQUIRED")
				.containsEntry("payable_amount", 140000L)
				.containsEntry("required_prepayment_amount", 50000L);
		}
		finally {
			this.clock.reset();
		}
	}

	@Test
	void aBranchOfferingNoMethodPlacesNoOrder() throws Exception {
		PaymentConfigFixtures.stopPayAtStore(this.jdbc, this.branch);
		add(this.customer, this.branch, 1);
		String preview = preview(this.customer, this.branch);

		MockHttpServletResponse refused = create(this.customer, order(this.branch, preview, null), UUID.randomUUID());

		assertProblem(refused, 422, "CHECKOUT_BLOCKED");
		assertThat(JsonPath.<List<String>>read(refused.getContentAsString(), "$.issues[*].code"))
			.containsExactly("PAYMENT_METHOD_NOT_AVAILABLE");
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE customer_id = UUID_TO_BIN(?)",
				this.customer.customerId().toString())).isZero();
	}

	private static String byQr(String json) {
		return json.replace("}}", "}, \"paymentMethod\": \"MANUAL_QR_TRANSFER\"}");
	}

	@Test
	void theSameIdempotencyKeyTwiceMakesOneOrderAndReplaysTheFirstAnswer() throws Exception {
		add(this.customer, this.branch, 1);
		String json = order(this.branch, preview(this.customer, this.branch), null);
		UUID key = UUID.randomUUID();

		MockHttpServletResponse first = create(this.customer, json, key);
		MockHttpServletResponse second = create(this.customer, json, key);

		assertThat(first.getStatus()).as(first.getContentAsString()).isEqualTo(201);
		assertThat(second.getStatus()).as(second.getContentAsString()).isEqualTo(201);
		assertThat(second.getHeader("Idempotent-Replayed")).isEqualTo("true");
		assertThat(second.getContentAsString()).isEqualTo(first.getContentAsString());
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE customer_id = UUID_TO_BIN(?)",
				this.customer.customerId().toString())).isEqualTo(1);
	}

	@Test
	void aPriceRaisedAfterThePreviewNeedsAcknowledgingAndLeavesTheCartUnchanged() throws Exception {
		add(this.customer, this.branch, 1);
		String before = preview(this.customer, this.branch);
		this.prices.put(this.latte, 65000L);

		MockHttpServletResponse refused = create(this.customer, order(this.branch, before, null), UUID.randomUUID());

		assertProblem(refused, 422, "PRICING_ACK_REQUIRED");
		String fingerprint = JsonPath.read(refused.getContentAsString(), "$.pricing.fingerprint");
		assertThat(JsonPath.<String>read(refused.getContentAsString(), "$.pricing.pricingResult"))
			.isEqualTo("REQUIRES_ACKNOWLEDGMENT");
		assertThat(JsonPath.<List<String>>read(refused.getContentAsString(), "$.pricing.issues[*].code"))
			.containsExactly("PRICE_INCREASED");
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE customer_id = UUID_TO_BIN(?)",
				this.customer.customerId().toString())).isZero();
		assertThat(cartItems(this.customer, this.branch)).as("the Cart is unchanged").isEqualTo(1);
		assertThat(usedOrders()).as("no slot kept").isZero();

		MockHttpServletResponse agreed = create(this.customer, order(this.branch, before, fingerprint),
				UUID.randomUUID());
		assertThat(agreed.getStatus()).as(agreed.getContentAsString()).isEqualTo(201);
		assertThat(JsonPath.<Integer>read(agreed.getContentAsString(), "$.grandTotal")).isEqualTo(75000);
	}

	@Test
	void twoCustomersRacingForTheLastPlaceGetOneOrderAndOneSlotFull() throws Exception {
		UUID small = branchWithPickup(1);
		Customer other = signIn("Minh");
		add(this.customer, small, 1);
		add(other, small, 1);
		String mine = order(small, preview(this.customer, small), null);
		String theirs = order(small, preview(other, small), null);
		CountDownLatch start = new CountDownLatch(1);

		CompletableFuture<MockHttpServletResponse> one = CompletableFuture.supplyAsync(() -> {
			await(start);
			return createUnchecked(this.customer, mine);
		});
		CompletableFuture<MockHttpServletResponse> two = CompletableFuture.supplyAsync(() -> {
			await(start);
			return createUnchecked(other, theirs);
		});
		start.countDown();
		List<MockHttpServletResponse> responses = new ArrayList<>(
				List.of(one.get(30, TimeUnit.SECONDS), two.get(30, TimeUnit.SECONDS)));

		assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsExactlyInAnyOrder(201, 422);
		MockHttpServletResponse loser = responses.stream().filter(response -> response.getStatus() == 422)
			.findFirst().orElseThrow();
		assertThat(JsonPath.<String>read(loser.getContentAsString(), "$.code")).isEqualTo("SLOT_FULL");
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE branch_id = UUID_TO_BIN(?)", small.toString()))
			.isEqualTo(1);
		assertThat(count("SELECT used_orders FROM ful_slot_capacity WHERE branch_id = UUID_TO_BIN(?)"
				+ " AND slot_date = ? AND slot_start_time = '09:30:00'", small.toString(), DAY)).isEqualTo(1);
	}

	/** Review of PR #131: one Cart sent twice at once with two keys is placed once; the other sees CART_CHANGED. */
	@Test
	void oneCartPlacedTwiceAtOnceWithTwoKeysMakesOneOrder() throws Exception {
		for (int round = 0; round < 3; round++) {
			add(this.customer, this.branch, 1);
			String json = order(this.branch, preview(this.customer, this.branch), null);
			CountDownLatch start = new CountDownLatch(1);
			CompletableFuture<MockHttpServletResponse> one = CompletableFuture.supplyAsync(() -> {
				await(start);
				return createUnchecked(this.customer, json);
			});
			CompletableFuture<MockHttpServletResponse> two = CompletableFuture.supplyAsync(() -> {
				await(start);
				return createUnchecked(this.customer, json);
			});
			start.countDown();
			List<MockHttpServletResponse> responses = List.of(one.get(30, TimeUnit.SECONDS),
					two.get(30, TimeUnit.SECONDS));

			assertThat(responses).as("round %d", round)
				.extracting(MockHttpServletResponse::getStatus)
				.containsExactlyInAnyOrder(201, 409);
			MockHttpServletResponse loser = responses.stream().filter(response -> response.getStatus() == 409)
				.findFirst().orElseThrow();
			assertThat(JsonPath.<String>read(loser.getContentAsString(), "$.code")).isEqualTo("CART_CHANGED");
			assertThat(count("SELECT COUNT(*) FROM ord_order WHERE customer_id = UUID_TO_BIN(?)",
					this.customer.customerId().toString())).as("round %d", round).isEqualTo(round + 1);
		}
	}

	/** BE #149: the relay converts the Cart; a redelivery of OrderCreated, or a second convert, changes nothing. */
	@Test
	void convertingACartTwiceChangesNothingTheSecondTime() throws Exception {
		add(this.customer, this.branch, 1);
		String orderId = JsonPath.read(create(this.customer, order(this.branch, preview(this.customer, this.branch),
				null), UUID.randomUUID()).getContentAsString(), "$.orderId");
		convertCart(orderId);
		Map<String, Object> converted = row("SELECT id, version FROM crt_cart WHERE converted_order_id = UUID_TO_BIN(?)",
				orderId);
		assertThat(count("SELECT COUNT(*) FROM evt_outbox_delivery d JOIN evt_outbox_event e ON e.id = d.event_id"
				+ " WHERE e.aggregate_id = UUID_TO_BIN(?) AND d.handler_name = 'cart.ConvertOnOrderCreated'"
				+ " AND d.status = 'PROCESSED'", orderId)).isEqualTo(1);

		// At least once: the same event handed over again.
		this.jdbc.sql("UPDATE evt_outbox_delivery d JOIN evt_outbox_event e ON e.id = d.event_id"
				+ " SET d.status = 'PENDING', e.status = 'PENDING' WHERE e.aggregate_id = UUID_TO_BIN(?)"
				+ " AND d.handler_name = 'cart.ConvertOnOrderCreated'")
			.param(orderId)
			.update();
		convertCart(orderId);
		this.checkoutForOrders.convert(UuidBinary.fromBytes((byte[]) converted.get("id")), UUID.randomUUID());

		assertThat(row("SELECT BIN_TO_UUID(converted_order_id) AS converted, version, status FROM crt_cart WHERE id = ?",
				converted.get("id")))
			.containsEntry("converted", orderId)
			.containsEntry("version", converted.get("version"))
			.containsEntry("status", "CONVERTED");
	}

	@Test
	void withoutAKeyOrWithAStaleCartOrABlockedCheckoutNoOrderIsMade() throws Exception {
		add(this.customer, this.branch, 1);
		String preview = preview(this.customer, this.branch);
		String json = order(this.branch, preview, null);

		assertProblem(create(this.customer, json, null), 428, "IDEMPOTENCY_KEY_REQUIRED");
		add(this.customer, this.branch, 1);
		assertProblem(create(this.customer, json, UUID.randomUUID()), 409, "CART_CHANGED");
		String fresh = preview(this.customer, this.branch);
		MockHttpServletResponse qr = create(this.customer,
				order(this.branch, fresh, null).replace("}}", "}, \"paymentMethod\": \"MANUAL_QR_TRANSFER\"}"),
				UUID.randomUUID());
		assertProblem(qr, 422, "CHECKOUT_BLOCKED");
		assertThat(JsonPath.<List<String>>read(qr.getContentAsString(), "$.issues[*].code"))
			.containsExactly("PAYMENT_METHOD_NOT_AVAILABLE");
		MockHttpServletResponse coupon = create(this.customer,
				order(this.branch, fresh, null).replace("}}", "}, \"couponCode\": \"HAYI10\"}"), UUID.randomUUID());
		assertProblem(coupon, 400, "VALIDATION_FAILED");
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE customer_id = UUID_TO_BIN(?)",
				this.customer.customerId().toString())).isZero();
		assertThat(usedOrders()).isZero();
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	private MockHttpServletResponse createUnchecked(Customer customer, String json) {
		try {
			return create(customer, json, UUID.randomUUID());
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private long usedOrders() {
		return count("SELECT COALESCE(SUM(used_orders), 0) FROM ful_slot_capacity WHERE branch_id = UUID_TO_BIN(?)",
				this.branch.toString());
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

}
