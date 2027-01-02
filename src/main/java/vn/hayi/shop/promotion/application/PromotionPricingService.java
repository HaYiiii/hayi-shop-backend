package vn.hayi.shop.promotion.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.json.JsonMapper;

import vn.hayi.shop.catalog.api.ProductCategories;
import vn.hayi.shop.promotion.api.CustomerOrderHistory;
import vn.hayi.shop.promotion.api.PromotionPricing;
import vn.hayi.shop.promotion.api.PromotionPricing.Line;
import vn.hayi.shop.promotion.domain.CouponCode;
import vn.hayi.shop.promotion.domain.CouponCodeRepository;
import vn.hayi.shop.promotion.domain.Promotion;
import vn.hayi.shop.promotion.domain.PromotionCalculator;
import vn.hayi.shop.promotion.domain.PromotionCalculator.Candidate;
import vn.hayi.shop.promotion.domain.PromotionConfig;
import vn.hayi.shop.promotion.domain.PromotionConfig.ActivationType;
import vn.hayi.shop.promotion.domain.PromotionRepository;
import vn.hayi.shop.promotion.domain.PromotionStatus;
import vn.hayi.shop.promotion.domain.PromotionUsages;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * Prices a checkout with the running Promotions (API 03 §2, Decision BT). Reads only. A Promotion runs when its stored
 * status is {@code SCHEDULED} or {@code ACTIVE} and the order's time is inside its window; a paused, draft or
 * archived one does not.
 */
@Service
class PromotionPricingService implements PromotionPricing {

	static final String COUPON_INVALID = "COUPON_INVALID";

	static final String COUPON_NOT_ELIGIBLE = "COUPON_NOT_ELIGIBLE";

	static final String COUPON_USAGE_EXHAUSTED = "COUPON_USAGE_EXHAUSTED";

	private static final Set<PromotionStatus> RUNNING = Set.of(PromotionStatus.SCHEDULED, PromotionStatus.ACTIVE);

	private final PromotionRepository promotions;

	private final CouponCodeRepository codes;

	private final PromotionUsages usages;

	private final ProductCategories categories;

	private final JsonMapper json;

	private final CustomerOrderHistory history;

	PromotionPricingService(PromotionRepository promotions, CouponCodeRepository codes, PromotionUsages usages,
			ProductCategories categories, JsonMapper json, CustomerOrderHistory history) {
		this.history = history;
		this.json = json;
		this.promotions = promotions;
		this.codes = codes;
		this.usages = usages;
		this.categories = categories;
	}

	@Override
	@Transactional(readOnly = true)
	public Result price(Basket request) {
		Map<UUID, Set<UUID>> categories = this.categories
			.categoriesOf(request.lines().stream().map(Line::productId).toList());
		PromotionCalculator.Basket basket = new PromotionCalculator.Basket(request.branchId(),
				ZonedDateTime.ofInstant(request.orderedAt(), BranchTime.DEFAULT_ZONE),
				ZonedDateTime.ofInstant(request.slotAt(), BranchTime.DEFAULT_ZONE),
				PromotionConfig.FulfillmentType.valueOf(request.fulfillmentType()),
				PromotionConfig.OrderType.valueOf(request.orderType()),
				request.lines()
					.stream()
					.map(line -> new PromotionCalculator.Line(line.ref(), line.productId(),
							categories.getOrDefault(line.productId(), Set.of()), line.quantity(), line.unitPrice(),
							line.grossLineTotal()))
					.toList(),
				// Without a Customer (a simulation) every order is a first one.
				request.customerId() == null || !this.history.hasOrdered(request.customerId()));

		List<Candidate> candidates = new ArrayList<>();
		for (Promotion promotion : this.promotions.findByStatusInAndActivationType(RUNNING,
				ActivationType.AUTOMATIC)) {
			PromotionConfig config = promotion.config();
			if (PromotionCalculator.eligible(config, basket) && withinLimits(promotion, config, request)) {
				candidates.add(new Candidate(promotion.getId(), config, false));
			}
		}

		String code = (request.couponCode() != null) ? CouponCode.normalize(request.couponCode()) : null;
		String couponProblem = null;
		Candidate couponCandidate = null;
		UUID couponCodeId = null;
		if (code != null) {
			CouponCode found = this.codes.findByCode(code).orElse(null);
			Promotion promotion = (found != null) ? this.promotions.findById(found.getPromotionId()).orElse(null)
					: null;
			if (found == null || found.getStatus() == CouponCode.Status.DISABLED || promotion == null
					|| !promotion.isCoupon() || !RUNNING.contains(promotion.getStoredStatus())
					|| (found.getValidUntil() != null && !found.getValidUntil().isAfter(request.orderedAt()))
					|| (found.getAssignedCustomerId() != null
							&& !found.getAssignedCustomerId().equals(request.customerId()))) {
				// Unknown, disabled, expired, another Customer's personal code, or its Promotion does not run:
				// nothing the basket could change.
				couponProblem = COUPON_INVALID;
			}
			else if (found.getStatus() == CouponCode.Status.EXHAUSTED
					|| (found.getMaxRedemptions() != null && found.getRedeemedCount() >= found.getMaxRedemptions())) {
				couponProblem = COUPON_USAGE_EXHAUSTED;
			}
			else {
				PromotionConfig config = promotion.config();
				if (!PromotionCalculator.eligible(config, basket)) {
					couponProblem = COUPON_NOT_ELIGIBLE;
				}
				else if (!withinLimits(promotion, config, request)) {
					couponProblem = COUPON_USAGE_EXHAUSTED;
				}
				else {
					couponCandidate = new Candidate(promotion.getId(), config, true);
					couponCodeId = found.getId();
					candidates.add(couponCandidate);
				}
			}
		}

		PromotionCalculator.Outcome outcome = PromotionCalculator.apply(candidates, basket);
		UUID activatingCode = couponCodeId;
		List<Applied> applied = outcome.applied()
			.stream()
			.map(one -> new Applied(one.candidate().promotionId(), one.candidate().config().name(),
					one.candidate().config().scope().type().name(), one.amount(), one.candidate().viaCoupon(),
					one.candidate().config().benefit().type().name(),
					one.candidate().viaCoupon() ? activatingCode : null, one.lines(),
					snapshot(one.candidate().config())))
			.toList();
		Coupon coupon = null;
		if (code != null) {
			if (couponProblem == null) {
				Candidate candidate = couponCandidate;
				boolean used = outcome.applied().stream().anyMatch(one -> one.candidate() == candidate);
				// Eligible, but not in the best set (stacking, BU2), or there was nothing left to take off.
				couponProblem = used ? null : COUPON_NOT_ELIGIBLE;
			}
			coupon = new Coupon(code, (couponProblem == null) ? CouponStatus.APPLIED : CouponStatus.NOT_APPLIED,
					couponProblem);
		}
		return new Result(applied, outcome.productDiscounts(), outcome.orderDiscounts(), coupon);
	}

	/** The rule as it was applied, for the Order's snapshot: Report never re-runs a Promotion (ERD 10). */
	private String snapshot(PromotionConfig config) {
		Map<String, Object> rule = new LinkedHashMap<>();
		rule.put("code", config.code());
		rule.put("name", config.name());
		rule.put("activationType", config.activationType().name());
		rule.put("priority", config.priority());
		rule.put("startsAt", (config.startsAt() != null) ? config.startsAt().toString() : null);
		rule.put("endsAt", (config.endsAt() != null) ? config.endsAt().toString() : null);
		Map<String, Object> benefit = new LinkedHashMap<>();
		benefit.put("type", config.benefit().type().name());
		benefit.put("value", config.benefit().value());
		benefit.put("maxDiscountAmount", config.benefit().maxDiscountAmount());
		rule.put("benefit", benefit);
		rule.put("scope", Map.of("type", config.scope().type().name(), "targets",
				config.scope()
					.targets()
					.stream()
					.map(target -> Map.of("type", target.type().name(), "id", target.id().toString(), "excluded",
							target.excluded()))
					.toList()));
		rule.put("stacking", Map.of("mode", config.stacking().mode().name(), "group",
				config.stacking().group().name()));
		return this.json.writeValueAsString(rule);
	}

	/**
	 * {@code total}, {@code perCustomer}, {@code perBranch} and {@code daily} (the order day in
	 * {@code Asia/Ho_Chi_Minh}, Decision BU1) against the net usage so far (BT4).
	 */
	private boolean withinLimits(Promotion promotion, PromotionConfig config, Basket request) {
		// The same limits the Order consumes against (BU7): never offer what Create Order then refuses.
		PromotionConfig.Limits limits = config.usageLimits();
		if (limits.total() == null && limits.perCustomer() == null && limits.perBranch() == null
				&& limits.daily() == null) {
			return true;
		}
		LocalDate today = LocalDate.ofInstant(request.orderedAt(), BranchTime.DEFAULT_ZONE);
		Instant dayStart = today.atStartOfDay(BranchTime.DEFAULT_ZONE).toInstant();
		Instant dayEnd = today.plusDays(1).atStartOfDay(BranchTime.DEFAULT_ZONE).toInstant();
		PromotionUsages.Counts counts = this.usages.counts(promotion.getId(), request.customerId(), request.branchId(),
				dayStart, dayEnd);
		return (limits.total() == null || counts.total() < limits.total())
				&& (limits.perCustomer() == null || request.customerId() == null
						|| counts.byCustomer() < limits.perCustomer())
				&& (limits.perBranch() == null || counts.atBranch() < limits.perBranch())
				&& (limits.daily() == null || counts.onDay() < limits.daily());
	}

}
