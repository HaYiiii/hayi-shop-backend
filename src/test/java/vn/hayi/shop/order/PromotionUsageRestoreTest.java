package vn.hayi.shop.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.support.TransactionTemplate;

import com.jayway.jsonpath.JsonPath;

import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.promotion.api.PromotionUsage;
import vn.hayi.shop.promotion.domain.CouponCode;
import vn.hayi.shop.promotion.domain.CouponCodeRepository;
import vn.hayi.shop.promotion.domain.Promotion;
import vn.hayi.shop.promotion.domain.PromotionConfig;
import vn.hayi.shop.promotion.domain.PromotionConfig.ActivationType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Benefit;
import vn.hayi.shop.promotion.domain.PromotionConfig.BenefitType;
import vn.hayi.shop.promotion.domain.PromotionConfig.CancellationUsagePolicy;
import vn.hayi.shop.promotion.domain.PromotionConfig.Eligibility;
import vn.hayi.shop.promotion.domain.PromotionConfig.Limits;
import vn.hayi.shop.promotion.domain.PromotionConfig.Scope;
import vn.hayi.shop.promotion.domain.PromotionConfig.ScopeType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Stacking;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingGroup;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingMode;
import vn.hayi.shop.promotion.domain.PromotionRepository;

/** T5 gives Promotion usage back by the cancellation policy (Promotion §10.9, BE #263). */
class PromotionUsageRestoreTest extends CustomerOrderTestSupport {

	@Autowired
	PromotionRepository promotions;

	@Autowired
	CouponCodeRepository couponCodes;

	@Autowired
	PromotionUsage usage;

	@Autowired
	TransactionTemplate transactions;

	@Test
	void cancellingUnderRestoreUsageGivesBackExactlyOneUseAndReplayingChangesNothing() throws Exception {
		Promotion limited = running(ActivationType.AUTOMATIC, new Limits(1, 1, 1, null), null);
		String orderId = placed(this.customer);
		assertThat(counters(limited)).as("TOTAL, DAILY, CUSTOMER").containsExactly(1L, 1L, 1L);

		cancel(orderId);
		// A second cancel is refused by the Order; a restore run again (a retried T5) changes nothing either.
		perform(this.customer, post("/api/customer/v1/orders/" + orderId + "/cancel")
			.contentType(MediaType.APPLICATION_JSON)
			.content("{\"reasonCode\": \"CHANGED_MIND\"}"));
		this.transactions.executeWithoutResult(
				status -> this.usage.restoreForCancellation(UUID.fromString(orderId), this.clock.instant()));

		assertThat(counters(limited)).as("TOTAL, DAILY, CUSTOMER").containsExactly(0L, 0L, 0L);
		assertThat(count("SELECT COUNT(*) FROM prm_promotion_usage WHERE order_id = UUID_TO_BIN(?)"
				+ " AND usage_action = 'RESTORE'", orderId)).isEqualTo(1);
		// The use is free again: another order gets the discount within the limit of 1.
		Customer other = signIn("Minh");
		add(other, this.branch, 1);
		String preview = preview(other, this.branch);
		assertThat(JsonPath.<Integer>read(preview, "$.totals.orderDiscountTotal")).isEqualTo(5000);
		MockHttpServletResponse created = create(other, order(this.branch, preview, null), UUID.randomUUID());
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		assertThat(JsonPath.<Integer>read(created.getContentAsString(), "$.grandTotal")).isEqualTo(65000);
	}

	@Test
	void cancellingUnderKeepUsageGivesNothingBack() throws Exception {
		Promotion kept = running(ActivationType.AUTOMATIC, new Limits(5, null, null, null),
				CancellationUsagePolicy.KEEP_USAGE);
		String orderId = placed(this.customer);

		cancel(orderId);

		assertThat(count("SELECT used_count FROM prm_usage_counter WHERE promotion_id = ? AND counter_scope = 'TOTAL'",
				UuidBinary.toBytes(kept.getId()))).isEqualTo(1);
		assertThat(count("SELECT COUNT(*) FROM prm_promotion_usage WHERE order_id = UUID_TO_BIN(?)"
				+ " AND usage_action = 'RESTORE'", orderId)).isZero();
	}

	@Test
	void cancellingGivesTheLastRedemptionOfACouponBack() throws Exception {
		Promotion coupon = running(ActivationType.COUPON, Limits.NONE, null);
		String code = "R" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase();
		this.couponCodes.save(CouponCode.issue(coupon.getId(), code, this.clock.instant()));
		this.jdbc.sql("UPDATE prm_coupon_code SET max_redemptions = 1 WHERE code = ?").params(code).update();
		add(this.customer, this.branch, 1);
		MockHttpServletResponse attached = perform(this.customer,
				put("/api/customer/v1/branches/" + this.branch + "/cart/coupon").contentType(MediaType.APPLICATION_JSON)
					.content("{\"couponCode\": \"%s\"}".formatted(code)));
		assertThat(attached.getStatus()).as(attached.getContentAsString()).isEqualTo(200);
		MockHttpServletResponse created = create(this.customer,
				order(this.branch, preview(this.customer, this.branch), null), UUID.randomUUID());
		assertThat(JsonPath.<Integer>read(created.getContentAsString(), "$.grandTotal")).isEqualTo(65000);
		String orderId = JsonPath.read(created.getContentAsString(), "$.orderId");
		assertThat(row("SELECT status, redeemed_count FROM prm_coupon_code WHERE code = ?", code))
			.containsEntry("status", "EXHAUSTED").containsEntry("redeemed_count", 1);

		cancel(orderId);

		assertThat(row("SELECT status, redeemed_count FROM prm_coupon_code WHERE code = ?", code))
			.containsEntry("status", "ACTIVE").containsEntry("redeemed_count", 0);
	}

	// --- helpers --------------------------------------------------------------------------------------------------

	/** A 5,000 VND order Promotion running at {@link #branch}. */
	private Promotion running(ActivationType activation, Limits limits, CancellationUsagePolicy policy) {
		Instant now = this.clock.instant();
		Promotion promotion = Promotion.draft(new PromotionConfig(
				"R" + UUID.randomUUID().toString().replace("-", "").substring(0, 12).toUpperCase(), "Giảm 5k", null,
				activation, 0, null, null, new Benefit(BenefitType.FIXED_AMOUNT, 5000, null),
				new Scope(ScopeType.ORDER, null), new Stacking(StackingMode.STACKABLE, StackingGroup.ORDER_DISCOUNT, null),
				new Eligibility(List.of(this.branch), null, null, null, null, null, false), limits, policy, null), now);
		promotion.schedule(now);
		return this.promotions.save(promotion);
	}

	/** One 70,000 VND item placed with the running Promotion; its Cart converted, so the Customer can order again. */
	private String placed(Customer customer) throws Exception {
		add(customer, this.branch, 1);
		MockHttpServletResponse created = create(customer, order(this.branch, preview(customer, this.branch), null),
				UUID.randomUUID());
		assertThat(created.getStatus()).as(created.getContentAsString()).isEqualTo(201);
		assertThat(JsonPath.<Integer>read(created.getContentAsString(), "$.grandTotal")).isEqualTo(65000);
		String orderId = JsonPath.read(created.getContentAsString(), "$.orderId");
		convertCart(orderId);
		return orderId;
	}

	private void cancel(String orderId) throws Exception {
		MockHttpServletResponse cancelled = perform(this.customer,
				post("/api/customer/v1/orders/" + orderId + "/cancel").contentType(MediaType.APPLICATION_JSON)
					.content("{\"reasonCode\": \"CHANGED_MIND\"}"));
		assertThat(cancelled.getStatus()).as(cancelled.getContentAsString()).isBetween(200, 299);
	}

	/** {@code used_count} of TOTAL, DAILY, BRANCH and CUSTOMER, in that order. */
	private List<Long> counters(Promotion promotion) {
		return this.jdbc.sql("SELECT used_count FROM prm_usage_counter WHERE promotion_id = ?"
				+ " ORDER BY FIELD(counter_scope, 'TOTAL', 'DAILY', 'BRANCH', 'CUSTOMER')")
			.params(UuidBinary.toBytes(promotion.getId()))
			.query(Long.class)
			.list();
	}

}
