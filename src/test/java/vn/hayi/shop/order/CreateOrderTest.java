package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
import vn.hayi.shop.promotion.domain.PromotionConfig.Limits;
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
	 * Create Order gives the preview's Promotions (BE #262): the same total, one snapshot per Promotion that a later
	 * edit never changes, and their usage consumed once, even when the create is replayed.
	 */
	@Test
	void theOrderGivesThePreviewsDiscountsKeepsThemAndConsumesTheirUsageOnce() throws Exception {
		Instant now = this.clock.instant();
		Promotion automatic = Promotion.draft(promotion(ActivationType.AUTOMATIC, null), now);
		automatic.schedule(now);
		this.promotions.save(automatic);
		Promotion coupon = Promotion.draft(promotion(ActivationType.COUPON, null), now);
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
		UUID key = UUID.randomUUID();
		String json = order(this.branch, preview, null);
		MockHttpServletResponse created = create(this.customer, json, key);
		MockHttpServletResponse replayed = create(this.customer, json, key);

		// 10% of 140,000, then 10% of the 126,000 left.
		assertThat(JsonPath.<List<?>>read(preview, "$.appliedPromotions")).hasSize(2);
		assertThat(JsonPath.<Integer>read(preview, "$.totals.grandTotal")).isEqualTo(113400);
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		assertThat(JsonPath.<Integer>read(created.getContentAsString(), "$.grandTotal")).isEqualTo(113400);
		assertThat(replayed.getContentAsString()).isEqualTo(created.getContentAsString());
		String orderId = JsonPath.read(created.getContentAsString(), "$.orderId");
		assertThat(row("SELECT order_discount_total, grand_total, coupon_code FROM ord_order WHERE id = UUID_TO_BIN(?)",
				orderId))
			.containsEntry("order_discount_total", 26600L).containsEntry("grand_total", 113400L)
			.containsEntry("coupon_code", code);
		assertThat(count("SELECT COUNT(*) FROM ord_order_discount WHERE order_id = UUID_TO_BIN(?)", orderId))
			.isEqualTo(2);
		assertThat(count("SELECT SUM(a.amount) FROM ord_order_discount_allocation a JOIN ord_order_discount d"
				+ " ON d.id = a.order_discount_id WHERE d.order_id = UUID_TO_BIN(?)", orderId)).isEqualTo(26600);
		assertThat(count("SELECT COUNT(*) FROM prm_promotion_usage WHERE order_id = UUID_TO_BIN(?)"
				+ " AND usage_action = 'CONSUME'", orderId)).as("consumed once, not again on replay").isEqualTo(2);
		assertThat(count("SELECT redeemed_count FROM prm_coupon_code WHERE code = ?", code)).isEqualTo(1);

		this.jdbc.sql("UPDATE prm_promotion SET name = 'Đổi tên sau' WHERE id = ?")
			.params(UuidBinary.toBytes(automatic.getId()))
			.update();
		MockHttpServletResponse detail = perform(this.customer, get("/api/customer/v1/orders/" + orderId));
		assertThat(detail.getStatus()).as(detail.getContentAsString()).isEqualTo(200);
		assertThat(JsonPath.<List<String>>read(detail.getContentAsString(), "$.discounts[*].promotionName"))
			.containsExactly("Giảm 10%", "Giảm 10%");
		assertThat(JsonPath.<List<Integer>>read(detail.getContentAsString(), "$.items[*].orderDiscountAllocated"))
			.containsExactly(26600);
	}

	@Test
	void twoCustomersRacingForTheLastUseGetOneOrderAndOneUsageExhausted() throws Exception {
		UUID branch = branchWithPickup(5);
		Instant now = this.clock.instant();
		Promotion once = Promotion.draft(new PromotionConfig(
				"O" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(), "Một lần", null,
				ActivationType.AUTOMATIC, 0, null, null, new Benefit(BenefitType.FIXED_AMOUNT, 5000, null),
				new Scope(ScopeType.ORDER, null), new Stacking(StackingMode.STACKABLE, StackingGroup.ORDER_DISCOUNT, null),
				new Eligibility(List.of(branch), null, null, null, null, null, false),
				new Limits(1, null, null, null), null, null), now);
		once.schedule(now);
		this.promotions.save(once);
		Customer other = signIn("Minh");
		add(this.customer, branch, 1);
		add(other, branch, 1);
		String mine = order(branch, preview(this.customer, branch), null);
		String theirs = order(branch, preview(other, branch), null);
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
		assertThat(JsonPath.<String>read(loser.getContentAsString(), "$.code")).isEqualTo("PROMOTION_USAGE_EXHAUSTED");
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE branch_id = UUID_TO_BIN(?)", branch.toString()))
			.as("the failed create consumed nothing and placed nothing").isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM prm_promotion_usage WHERE promotion_id = ?",
				UuidBinary.toBytes(once.getId()))).isEqualTo(1);
		assertThat(count("SELECT used_count FROM prm_usage_counter WHERE promotion_id = ? AND counter_scope = 'TOTAL'",
				UuidBinary.toBytes(once.getId()))).isEqualTo(1);
	}

	/** Decision BU8: a total above the one the Customer saw needs their ack, even when no price changed. */
	@Test
	void aPromotionLostSinceThePreviewNeedsAcknowledgingTheHigherTotal() throws Exception {
		Instant now = this.clock.instant();
		Promotion automatic = Promotion.draft(promotion(ActivationType.AUTOMATIC, null), now);
		automatic.schedule(now);
		this.promotions.save(automatic);
		add(this.customer, this.branch, 2);
		String preview = preview(this.customer, this.branch);
		assertThat(JsonPath.<Integer>read(preview, "$.totals.grandTotal")).isEqualTo(126000);
		this.jdbc.sql("UPDATE prm_promotion SET status = 'PAUSED' WHERE id = ?")
			.params(UuidBinary.toBytes(automatic.getId()))
			.update();

		MockHttpServletResponse refused = create(this.customer, expecting(order(this.branch, preview, null), 126000),
				UUID.randomUUID());

		assertProblem(refused, 422, "PRICING_ACK_REQUIRED");
		assertThat(JsonPath.<Integer>read(refused.getContentAsString(), "$.pricing.totals.grandTotal"))
			.isEqualTo(140000);
		assertThat(count("SELECT COUNT(*) FROM ord_order WHERE customer_id = UUID_TO_BIN(?)",
				this.customer.customerId().toString())).isZero();
		String fingerprint = JsonPath.read(refused.getContentAsString(), "$.pricing.fingerprint");
		MockHttpServletResponse agreed = create(this.customer,
				expecting(order(this.branch, preview, fingerprint), 126000), UUID.randomUUID());
		assertThat(agreed.getStatus()).as(agreed.getContentAsString()).isEqualTo(201);
		assertThat(JsonPath.<Integer>read(agreed.getContentAsString(), "$.grandTotal")).isEqualTo(140000);
	}

	@Test
	void aTotalNoHigherThanTheCustomerSawIsPlacedWithoutAck() throws Exception {
		add(this.customer, this.branch, 2);
		String preview = preview(this.customer, this.branch);

		MockHttpServletResponse created = create(this.customer, expecting(order(this.branch, preview, null), 140000),
				UUID.randomUUID());

		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
	}

	/** Decision BU7: a first order is one with no other Order but CANCELLED ones, in the preview and in T1. */
	@Test
	void onlyOneOfTwoFirstOrdersPlacedAtOnceGetsTheFirstOrderDiscount() throws Exception {
		UUID second = branchWithPickup(null);
		Instant now = this.clock.instant();
		Promotion first = Promotion.draft(new PromotionConfig(
				"O" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(), "Đơn đầu", null,
				ActivationType.AUTOMATIC, 0, null, null, new Benefit(BenefitType.FIXED_AMOUNT, 20000, null),
				new Scope(ScopeType.ORDER, null), new Stacking(StackingMode.STACKABLE, StackingGroup.ORDER_DISCOUNT, null),
				new Eligibility(List.of(this.branch, second), null, null, null, null, null, true), null, null, null),
				now);
		first.schedule(now);
		this.promotions.save(first);
		add(this.customer, this.branch, 1);
		add(this.customer, second, 1);
		String here = preview(this.customer, this.branch);
		String there = preview(this.customer, second);
		assertThat(JsonPath.<Integer>read(here, "$.totals.orderDiscountTotal")).isEqualTo(20000);
		assertThat(JsonPath.<Integer>read(there, "$.totals.orderDiscountTotal")).isEqualTo(20000);
		String mine = order(this.branch, here, null);
		String theirs = order(second, there, null);
		CountDownLatch start = new CountDownLatch(1);

		CompletableFuture<MockHttpServletResponse> one = CompletableFuture.supplyAsync(() -> {
			await(start);
			return createUnchecked(this.customer, mine);
		});
		CompletableFuture<MockHttpServletResponse> two = CompletableFuture.supplyAsync(() -> {
			await(start);
			return createUnchecked(this.customer, theirs);
		});
		start.countDown();
		List<MockHttpServletResponse> responses = List.of(one.get(30, TimeUnit.SECONDS), two.get(30, TimeUnit.SECONDS));

		// The later one either lost the race for the use (422) or was priced as a second order, without it.
		assertThat(responses).extracting(MockHttpServletResponse::getStatus).contains(201).isSubsetOf(201, 422);
		assertThat(count("SELECT COUNT(*) FROM ord_order_discount d JOIN ord_order o ON o.id = d.order_id"
				+ " WHERE o.customer_id = UUID_TO_BIN(?) AND d.promotion_id = ?",
				this.customer.customerId().toString(), UuidBinary.toBytes(first.getId()))).isEqualTo(1);
		String after = preview(this.customer, this.branch);
		assertThat(JsonPath.<List<?>>read(after, "$.appliedPromotions")).as("no longer a first order").isEmpty();
	}

	/**
	 * Review of PR #277: a cancelled first order used the first-order Promotion once; until its usage is restored
	 * (BE #263) the preview offers it no more, so Create Order never refuses what the preview showed.
	 */
	@Test
	void afterACancelledFirstOrderThePreviewAndTheOrderAgreeOnTheFirstOrderDiscount() throws Exception {
		Instant now = this.clock.instant();
		Promotion first = Promotion.draft(new PromotionConfig(
				"O" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(), "Đơn đầu", null,
				ActivationType.AUTOMATIC, 0, null, null, new Benefit(BenefitType.FIXED_AMOUNT, 20000, null),
				new Scope(ScopeType.ORDER, null), new Stacking(StackingMode.STACKABLE, StackingGroup.ORDER_DISCOUNT, null),
				new Eligibility(List.of(this.branch), null, null, null, null, null, true), null, null, null), now);
		first.schedule(now);
		this.promotions.save(first);
		add(this.customer, this.branch, 1);
		MockHttpServletResponse placed = create(this.customer, order(this.branch, preview(this.customer, this.branch),
				null), UUID.randomUUID());
		assertThat(JsonPath.<Integer>read(placed.getContentAsString(), "$.grandTotal")).isEqualTo(50000);
		String orderId = JsonPath.read(placed.getContentAsString(), "$.orderId");
		convertCart(orderId);
		this.jdbc.sql("UPDATE ord_order SET status = 'CANCELLED' WHERE id = UUID_TO_BIN(?)").params(orderId).update();

		add(this.customer, this.branch, 1);
		String again = preview(this.customer, this.branch);
		MockHttpServletResponse created = create(this.customer, order(this.branch, again, null), UUID.randomUUID());

		assertThat(JsonPath.<List<?>>read(again, "$.appliedPromotions")).isEmpty();
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		assertThat(JsonPath.<Integer>read(created.getContentAsString(), "$.grandTotal")).isEqualTo(70000);
	}

	/**
	 * Review of PR #277: Orders at different Branches (no shared slot row) creating the same new counter rows at once
	 * are serialized by the Promotion's row lock, never deadlocked.
	 */
	@Test
	void ordersAtDifferentBranchesUsingOneLimitedPromotionAtOnceAreAllPlaced() throws Exception {
		int n = 4;
		List<UUID> branches = new ArrayList<>();
		for (int i = 0; i < n; i++) {
			branches.add(branchWithPickup(null));
		}
		Instant now = this.clock.instant();
		Promotion limited = Promotion.draft(new PromotionConfig(
				"O" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(), "Có giới hạn", null,
				ActivationType.AUTOMATIC, 0, null, null, new Benefit(BenefitType.FIXED_AMOUNT, 5000, null),
				new Scope(ScopeType.ORDER, null), new Stacking(StackingMode.STACKABLE, StackingGroup.ORDER_DISCOUNT, null),
				new Eligibility(branches, null, null, null, null, null, false), new Limits(100, null, 100, null), null,
				null), now);
		limited.schedule(now);
		this.promotions.save(limited);
		List<Customer> customers = new ArrayList<>();
		List<String> bodies = new ArrayList<>();
		for (int i = 0; i < n; i++) {
			Customer customer = signIn("Khách " + i);
			add(customer, branches.get(i), 1);
			customers.add(customer);
			bodies.add(order(branches.get(i), preview(customer, branches.get(i)), null));
		}
		CountDownLatch start = new CountDownLatch(1);
		List<CompletableFuture<MockHttpServletResponse>> calls = new ArrayList<>();
		for (int i = 0; i < n; i++) {
			Customer customer = customers.get(i);
			String body = bodies.get(i);
			calls.add(CompletableFuture.supplyAsync(() -> {
				await(start);
				return createUnchecked(customer, body);
			}));
		}
		start.countDown();
		List<MockHttpServletResponse> responses = new ArrayList<>();
		for (CompletableFuture<MockHttpServletResponse> call : calls) {
			responses.add(call.get(30, TimeUnit.SECONDS));
		}

		assertThat(responses).extracting(MockHttpServletResponse::getStatus).containsOnly(201);
		assertThat(count("SELECT used_count FROM prm_usage_counter WHERE promotion_id = ? AND counter_scope = 'TOTAL'",
				UuidBinary.toBytes(limited.getId()))).isEqualTo(n);
		assertThat(count("SELECT used_count FROM prm_usage_counter WHERE promotion_id = ? AND counter_scope = 'DAILY'",
				UuidBinary.toBytes(limited.getId()))).isEqualTo(n);
	}

	private static String expecting(String json, long grandTotal) {
		return json.replace("}}", "}, \"expectedGrandTotal\": " + grandTotal + "}");
	}

	private PromotionConfig promotion(ActivationType activation, Limits limits) {
		return new PromotionConfig("O" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(),
				"Giảm 10%", null, activation, 0, null, null, new Benefit(BenefitType.PERCENTAGE, 1000, null),
				new Scope(ScopeType.ORDER, null), new Stacking(StackingMode.STACKABLE, StackingGroup.ORDER_DISCOUNT, null),
				new Eligibility(List.of(this.branch), null, null, null, null, null, false), limits, null, null);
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
