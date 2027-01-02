package vn.hayi.shop.promotion.web.backoffice;

import java.net.URI;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validator;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import vn.hayi.shop.platform.idempotency.IdempotentCommands;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.security.ClientInfo;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.platform.security.PermissionEvaluator;
import vn.hayi.shop.platform.security.PermissionScope;
import vn.hayi.shop.platform.security.RequiresPermission;
import vn.hayi.shop.platform.security.RequiresStepUp;
import vn.hayi.shop.platform.web.InvalidFieldsException;
import vn.hayi.shop.platform.web.MergePatch;
import vn.hayi.shop.platform.web.VersionTags;
import vn.hayi.shop.platform.web.spec.backoffice.api.PromotionsApi;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionUsageEntryBranchDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionUsageEntryDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionUsageEntryOrderDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionUsageEntryRestoredByDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionUsagePageDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionUsageRestoreRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CouponCodeBatchDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CouponCodeCreateRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CouponCodeDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CouponCodeGenerateDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CouponCodePageDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.CouponCodeStatusDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ProductPagePageDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionActivationTypeDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionBenefitDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionCreateRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionEligibilityDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionLimitsDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionPageDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionSimulateRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionSimulatedCouponDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionSimulatedLineDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionSimulatedPromotionDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionSimulatedTotalsDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionSimulationDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionScopeDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionStackingDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionStackingGroupDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionStatusDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionTargetDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionTimeWindowDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.PromotionUsageDto;
import vn.hayi.shop.promotion.api.PromotionPricing;
import vn.hayi.shop.promotion.application.PromotionUsageLog;
import vn.hayi.shop.promotion.application.CouponCodeService;
import vn.hayi.shop.promotion.application.PromotionAdminService;
import vn.hayi.shop.promotion.application.PromotionAdminService.PromotionView;
import vn.hayi.shop.promotion.application.PromotionSettings;
import vn.hayi.shop.promotion.application.PromotionSimulationService;
import vn.hayi.shop.promotion.application.PromotionSettings.Benefit;
import vn.hayi.shop.promotion.application.PromotionSettings.Eligibility;
import vn.hayi.shop.promotion.application.PromotionSettings.Limits;
import vn.hayi.shop.promotion.application.PromotionSettings.Scope;
import vn.hayi.shop.promotion.application.PromotionSettings.Stacking;
import vn.hayi.shop.promotion.application.PromotionSettings.Target;
import vn.hayi.shop.promotion.application.PromotionSettings.TimeWindow;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.patch.Change;

/** Backoffice Promotion endpoints (API 11 §1–3). */
@RestController
class BackofficePromotionController implements PromotionsApi {

	private static final String PROMOTIONS = "/api/backoffice/v1/promotions/";

	private final PromotionAdminService promotions;

	private final IdempotentCommands idempotent;

	private final HttpServletRequest request;

	private final JsonMapper json;

	private final Validator validator;

	private final CouponCodeService coupons;

	private final PromotionSimulationService simulations;

	private final PermissionEvaluator permissions;

	private final PromotionUsageLog usages;

	BackofficePromotionController(PromotionAdminService promotions, IdempotentCommands idempotent,
			HttpServletRequest request, JsonMapper json, Validator validator, CouponCodeService coupons,
			PromotionSimulationService simulations, PermissionEvaluator permissions, PromotionUsageLog usages) {
		this.usages = usages;
		this.promotions = promotions;
		this.simulations = simulations;
		this.permissions = permissions;
		this.coupons = coupons;
		this.idempotent = idempotent;
		this.request = request;
		this.json = json;
		this.validator = validator;
	}

	@Override
	@RequiresPermission(Permission.PROMOTION_VIEW)
	public ResponseEntity<PromotionPageDto> listPromotions(PromotionStatusDto status,
			PromotionActivationTypeDto activationType, UUID branchId, OffsetDateTime activeAt, Integer page,
			Integer size) {
		PromotionAdminService.PromotionPage found = this.promotions.list(new PromotionAdminService.Filter(
				(status != null) ? status.getValue() : null,
				(activationType != null) ? activationType.getValue() : null, branchId,
				(activeAt != null) ? activeAt.toInstant() : null), page, size);
		return ResponseEntity.ok(new PromotionPageDto(
				found.items().stream().map(BackofficePromotionController::toDto).toList(), new ProductPagePageDto(
						found.number(), found.size(), found.totalElements(), found.totalPages())));
	}

	@Override
	@RequiresPermission(Permission.PROMOTION_VIEW)
	public ResponseEntity<PromotionUsagePageDto> listPromotionUsages(UUID promotionId, UUID orderId, Integer page,
			Integer size) {
		// The log names recipients and Orders: a Branch role sees only its Branches' rows (API README §3.1).
		PermissionScope scope = this.permissions.scopeOf(AuthenticatedSession.require().userId(),
				Permission.PROMOTION_VIEW);
		PromotionUsageLog.Page found = this.usages.list(promotionId, orderId,
				scope.everyBranch() ? null : scope.branchIds(), (page != null) ? page : 0, (size != null) ? size : 20);
		return ResponseEntity.ok(new PromotionUsagePageDto(
				found.items().stream().map(BackofficePromotionController::toDto).toList(), new ProductPagePageDto(
						found.number(), found.size(), found.totalElements(), found.totalPages())));
	}

	@Override
	@RequiresPermission(Permission.PROMOTION_OVERRIDE)
	@RequiresStepUp
	public ResponseEntity<PromotionUsageEntryDto> restorePromotionUsage(UUID promotionId, UUID orderId,
			PromotionUsageRestoreRequestDto body, String xCsrfToken) {
		ClientInfo client = ClientInfo.from(this.request);
		return ResponseEntity.ok(toDto(this.usages.restore(promotionId, orderId, body.getReason(),
				new PromotionUsageLog.Actor(AuthenticatedSession.require().userId(), client.ipAddress(),
						client.userAgent()))));
	}

	private static PromotionUsageEntryDto toDto(PromotionUsageLog.Entry entry) {
		return new PromotionUsageEntryDto(entry.usageId(), entry.occurredAt().atOffset(ZoneOffset.UTC),
				PromotionUsageEntryDto.ActionEnum.fromValue(entry.action()),
				(entry.source() != null) ? PromotionUsageEntryDto.SourceEnum.fromValue(entry.source()) : null,
				entry.discountAmount(), entry.couponCode(),
				new PromotionUsageEntryOrderDto(entry.orderId(), entry.orderCode()),
				entry.recipientName(), entry.recipientPhoneMasked(),
				new PromotionUsageEntryBranchDto(entry.branchId(), entry.branchName()),
				(entry.restoredById() != null)
						? new PromotionUsageEntryRestoredByDto(entry.restoredById(), entry.restoredByName()) : null,
				entry.reason(), entry.restorable());
	}

	@Override
	@RequiresPermission(Permission.PROMOTION_VIEW)
	public ResponseEntity<PromotionDto> getPromotion(UUID promotionId) {
		return withETag(this.promotions.get(promotionId));
	}

	@Override
	@RequiresPermission(Permission.PROMOTION_MANAGE)
	public ResponseEntity<PromotionDto> createPromotion(PromotionCreateRequestDto body, String xCsrfToken,
			String idempotencyKey) {
		PromotionAdminService.Actor actor = actor();
		List<InvalidFieldsException.Violation> nulls = new ArrayList<>();
		requireListsWithoutNulls(body.getScope(), body.getStacking(), body.getEligibility(), nulls);
		if (!nulls.isEmpty()) {
			throw new InvalidFieldsException(nulls);
		}
		PromotionSettings config = new PromotionSettings(body.getCode().strip(), body.getName().strip(),
				blankToNull(body.getDescription()), body.getActivationType().getValue(), body.getPriority(),
				instant(body.getStartsAt()), instant(body.getEndsAt()), benefit(body.getBenefit()),
				scope(body.getScope()), stacking(body.getStacking()), eligibility(body.getEligibility()),
				limits(body.getLimits()), body.getCancellationUsagePolicy().getValue(),
				body.getRiskPolicy().getValue());
		return this.idempotent.optional("PROMOTION_CREATE", idempotencyKey, body, PromotionDto.class, () -> {
			PromotionView promotion = this.promotions.create(config, actor);
			return ResponseEntity.created(URI.create(PROMOTIONS + promotion.promotionId()))
				.eTag(VersionTags.of(promotion.version()))
				.body(toDto(promotion));
		});
	}

	@Override
	@RequiresPermission(Permission.PROMOTION_MANAGE)
	public ResponseEntity<PromotionDto> updatePromotion(UUID promotionId, JsonNode body, String ifMatch,
			String xCsrfToken) {
		var expected = VersionTags.require(ifMatch);
		return withETag(this.promotions.update(promotionId, toPatch(body), expected, actor()));
	}

	@Override
	@RequiresPermission(Permission.PROMOTION_MANAGE)
	public ResponseEntity<PromotionDto> schedulePromotion(UUID promotionId, String ifMatch, String xCsrfToken) {
		return withETag(this.promotions.schedule(promotionId, VersionTags.require(ifMatch), actor()));
	}

	@Override
	@RequiresPermission(Permission.PROMOTION_MANAGE)
	public ResponseEntity<PromotionDto> pausePromotion(UUID promotionId, String ifMatch, String xCsrfToken) {
		return withETag(this.promotions.pause(promotionId, VersionTags.require(ifMatch), actor()));
	}

	@Override
	@RequiresPermission(Permission.PROMOTION_MANAGE)
	public ResponseEntity<PromotionDto> resumePromotion(UUID promotionId, String ifMatch, String xCsrfToken) {
		return withETag(this.promotions.resume(promotionId, VersionTags.require(ifMatch), actor()));
	}

	@Override
	@RequiresPermission(Permission.PROMOTION_MANAGE)
	public ResponseEntity<PromotionDto> archivePromotion(UUID promotionId, String ifMatch, String xCsrfToken) {
		return withETag(this.promotions.archive(promotionId, VersionTags.require(ifMatch), actor()));
	}

	/**
	 * Field limits follow the {@code PromotionPatch} schema; a nested object is bound and validated like the same
	 * object of a create. Anything else in the body is refused.
	 */
	private UnaryOperator<PromotionSettings> toPatch(JsonNode body) {
		MergePatch patch = MergePatch.of(body);
		Change<String> code = patch.requiredText("code", 64);
		Change<String> name = patch.requiredText("name", 160);
		Change<String> description = patch.optionalText("description", 1000);
		Change<String> activationType = patch.requiredEnum("activationType", values(PromotionActivationTypeDto.values(),
				PromotionActivationTypeDto::getValue));
		Change<Integer> priority = patch.requiredInt("priority");
		Change<Instant> startsAt = patch.optionalInstant("startsAt");
		Change<Instant> endsAt = patch.optionalInstant("endsAt");
		Change<JsonNode> benefit = patch.requiredObjectNode("benefit");
		Change<JsonNode> scope = patch.requiredObjectNode("scope");
		Change<JsonNode> stacking = patch.requiredObjectNode("stacking");
		Change<JsonNode> eligibility = patch.requiredObjectNode("eligibility");
		Change<JsonNode> limits = patch.requiredObjectNode("limits");
		Change<String> cancellationUsagePolicy = patch.requiredEnum("cancellationUsagePolicy",
				values(PromotionCreateRequestDto.CancellationUsagePolicyEnum.values(),
						PromotionCreateRequestDto.CancellationUsagePolicyEnum::getValue));
		Change<String> riskPolicy = patch.requiredEnum("riskPolicy",
				values(PromotionCreateRequestDto.RiskPolicyEnum.values(),
						PromotionCreateRequestDto.RiskPolicyEnum::getValue));
		patch.validate();
		List<InvalidFieldsException.Violation> violations = new ArrayList<>();
		Change<PromotionBenefitDto> benefitDto = bind(benefit, "benefit", PromotionBenefitDto.class, violations);
		Change<PromotionScopeDto> scopeDto = bind(scope, "scope", PromotionScopeDto.class, violations);
		Change<PromotionStackingDto> stackingDto = bind(stacking, "stacking", PromotionStackingDto.class,
				violations);
		Change<PromotionEligibilityDto> eligibilityDto = bind(eligibility, "eligibility",
				PromotionEligibilityDto.class, violations);
		Change<PromotionLimitsDto> limitsDto = bind(limits, "limits", PromotionLimitsDto.class, violations);
		requireListsWithoutNulls(scopeDto.applyTo(null), stackingDto.applyTo(null), eligibilityDto.applyTo(null),
				violations);
		if (!violations.isEmpty()) {
			throw new InvalidFieldsException(violations);
		}
		Change<Benefit> newBenefit = benefitDto.map(BackofficePromotionController::benefit);
		Change<Scope> newScope = scopeDto.map(BackofficePromotionController::scope);
		Change<Stacking> newStacking = stackingDto.map(BackofficePromotionController::stacking);
		Change<Eligibility> newEligibility = eligibilityDto.map(BackofficePromotionController::eligibility);
		Change<Limits> newLimits = limitsDto.map(BackofficePromotionController::limits);
		return current -> new PromotionSettings(code.map(String::strip).applyTo(current.code()),
				name.map(String::strip).applyTo(current.name()),
				description.map(BackofficePromotionController::blankToNull).applyTo(current.description()),
				activationType.applyTo(current.activationType()),
				priority.applyTo(current.priority()), startsAt.applyTo(current.startsAt()),
				endsAt.applyTo(current.endsAt()), newBenefit.applyTo(current.benefit()),
				newScope.applyTo(current.scope()), newStacking.applyTo(current.stacking()),
				newEligibility.applyTo(current.eligibility()), newLimits.applyTo(current.limits()),
				cancellationUsagePolicy.applyTo(current.cancellationUsagePolicy()),
				riskPolicy.applyTo(current.riskPolicy()));
	}

	/** Binds a nested object to its DTO and checks its constraints, naming fields by their dotted path. */
	private <T> Change<T> bind(Change<JsonNode> node, String field, Class<T> type,
			List<InvalidFieldsException.Violation> violations) {
		if (!(node instanceof Change.Set<JsonNode>(JsonNode value))) {
			return Change.keep();
		}
		T dto;
		try {
			dto = this.json.treeToValue(value, type);
		}
		catch (JacksonException ex) {
			violations.add(new InvalidFieldsException.Violation(field, "INVALID_TYPE"));
			return Change.keep();
		}
		List<InvalidFieldsException.Violation> found = this.validator.validate(dto)
			.stream()
			.map(violation -> new InvalidFieldsException.Violation(field + "." + violation.getPropertyPath(),
					constraintCode(violation)))
			.sorted(Comparator.comparing(InvalidFieldsException.Violation::field))
			.toList();
		violations.addAll(found);
		return found.isEmpty() ? Change.set(dto) : Change.keep();
	}

	/**
	 * A list sent as {@code null}, or with a {@code null} item, is refused ({@code NOT_NULL}); Bean Validation does
	 * not check list items of the generated DTOs. A missing list is empty. {@code null} arguments are skipped.
	 */
	private static void requireListsWithoutNulls(PromotionScopeDto scope, PromotionStackingDto stacking,
			PromotionEligibilityDto eligibility, List<InvalidFieldsException.Violation> violations) {
		if (scope != null) {
			requireWithoutNulls("scope.targets", scope.getTargets(), violations);
		}
		if (stacking != null) {
			requireWithoutNulls("stacking.compatibleGroups", stacking.getCompatibleGroups(), violations);
		}
		if (eligibility != null) {
			requireWithoutNulls("eligibility.branchIds", eligibility.getBranchIds(), violations);
			requireWithoutNulls("eligibility.fulfillmentTypes", eligibility.getFulfillmentTypes(), violations);
			requireWithoutNulls("eligibility.orderTypes", eligibility.getOrderTypes(), violations);
			requireWithoutNulls("eligibility.weekdays", eligibility.getWeekdays(), violations);
			requireWithoutNulls("eligibility.timeWindows", eligibility.getTimeWindows(), violations);
		}
	}

	private static void requireWithoutNulls(String field, List<?> list,
			List<InvalidFieldsException.Violation> violations) {
		if (list == null) {
			violations.add(new InvalidFieldsException.Violation(field, "NOT_NULL"));
			return;
		}
		for (int i = 0; i < list.size(); i++) {
			if (list.get(i) == null) {
				violations.add(new InvalidFieldsException.Violation(field + "[" + i + "]", "NOT_NULL"));
			}
		}
	}

	private static String constraintCode(ConstraintViolation<?> violation) {
		return violation.getConstraintDescriptor()
			.getAnnotation()
			.annotationType()
			.getSimpleName()
			.replaceAll("([a-z0-9])([A-Z])", "$1_$2")
			.toUpperCase(Locale.ROOT);
	}

	private static <E> Set<String> values(E[] constants, Function<E, String> value) {
		return Arrays.stream(constants).map(value).collect(Collectors.toSet());
	}

	private static Benefit benefit(PromotionBenefitDto dto) {
		return new Benefit(dto.getType().getValue(), dto.getValue(), dto.getMaxDiscountAmount());
	}

	private static Scope scope(PromotionScopeDto dto) {
		return new Scope(dto.getType().getValue(),
				dto.getTargets()
					.stream()
					.map(target -> new Target(target.getType().getValue(), target.getId(),
							Boolean.TRUE.equals(target.getExcluded())))
					.toList());
	}

	private static Stacking stacking(PromotionStackingDto dto) {
		return new Stacking(dto.getMode().getValue(), dto.getGroup().getValue(),
				dto.getCompatibleGroups().stream().map(PromotionStackingGroupDto::getValue).toList());
	}

	/** {@code null}: no condition. */
	private static Eligibility eligibility(PromotionEligibilityDto dto) {
		if (dto == null) {
			return null;
		}
		return new Eligibility(dto.getBranchIds(),
				dto.getFulfillmentTypes().stream().map(PromotionEligibilityDto.FulfillmentTypesEnum::getValue).toList(),
				dto.getOrderTypes().stream().map(PromotionEligibilityDto.OrderTypesEnum::getValue).toList(),
				dto.getWeekdays(),
				dto.getTimeWindows()
					.stream()
					.map(window -> new TimeWindow(LocalTime.parse(window.getStart()), LocalTime.parse(window.getEnd())))
					.toList(),
				dto.getMinEligibleSubtotal(), Boolean.TRUE.equals(dto.getFirstOrderOnly()));
	}

	/** {@code null}: no limit. */
	private static Limits limits(PromotionLimitsDto dto) {
		return (dto != null) ? new Limits(dto.getTotal(), dto.getPerCustomer(), dto.getDaily(), dto.getPerBranch())
				: null;
	}

	@Override
	@RequiresPermission(Permission.PROMOTION_MANAGE)
	public ResponseEntity<CouponCodeBatchDto> createCouponCodes(UUID promotionId, CouponCodeCreateRequestDto body,
			String xCsrfToken, String idempotencyKey) {
		PromotionAdminService.Actor actor = actor();
		CouponCodeService.NewCodes request = newCodes(body);
		// Outside a transaction: add() opens its own, to retry after a deadlock. The path is in the fingerprint,
		// so the same key on another Promotion is another request.
		return this.idempotent.optionalOutsideTransaction("COUPON_CODES_CREATE", idempotencyKey, body,
				CouponCodeBatchDto.class,
				() -> ResponseEntity.status(HttpStatus.CREATED)
					.body(new CouponCodeBatchDto(this.coupons.add(promotionId, request, actor)
						.stream()
						.map(BackofficePromotionController::toDto)
						.toList())));
	}

	@Override
	@RequiresPermission(Permission.PROMOTION_VIEW)
	public ResponseEntity<CouponCodePageDto> listCouponCodes(UUID promotionId, CouponCodeStatusDto status,
			String q, Integer page, Integer size) {
		CouponCodeService.CouponCodePage found = this.coupons.list(promotionId,
				(status != null) ? status.getValue() : null, q, page, size);
		return ResponseEntity.ok(new CouponCodePageDto(
				found.items().stream().map(BackofficePromotionController::toDto).toList(), new ProductPagePageDto(
						found.number(), found.size(), found.totalElements(), found.totalPages())));
	}

	@Override
	@RequiresPermission(Permission.PROMOTION_MANAGE)
	public ResponseEntity<CouponCodeDto> disableCouponCode(UUID promotionId, UUID codeId, String xCsrfToken) {
		return ResponseEntity.ok(toDto(this.coupons.disable(promotionId, codeId, actor())));
	}

	/** Exactly one of {@code codes} and {@code generate}; typed codes without nulls or repeats (case ignored). */
	private static CouponCodeService.NewCodes newCodes(CouponCodeCreateRequestDto body) {
		List<String> codes = (body.getCodes() != null) ? body.getCodes() : List.of();
		boolean typed = !codes.isEmpty();
		if (typed == (body.getGenerate() != null)) {
			throw new InvalidFieldsException(List.of(new InvalidFieldsException.Violation("codes", "ONE_OF_REQUIRED"),
					new InvalidFieldsException.Violation("generate", "ONE_OF_REQUIRED")));
		}
		if (!typed) {
			CouponCodeGenerateDto generate = body.getGenerate();
			return new CouponCodeService.NewCodes.Generate(generate.getCount(),
					(generate.getPrefix() != null) ? generate.getPrefix() : "", generate.getLength());
		}
		List<InvalidFieldsException.Violation> violations = new ArrayList<>();
		Set<String> seen = new HashSet<>();
		for (int i = 0; i < codes.size(); i++) {
			String code = codes.get(i);
			if (code == null) {
				violations.add(new InvalidFieldsException.Violation("codes[" + i + "]", "NOT_NULL"));
			}
			else if (!seen.add(code.toUpperCase(Locale.ROOT))) {
				violations.add(new InvalidFieldsException.Violation("codes[" + i + "]", "DUPLICATE"));
			}
		}
		if (!violations.isEmpty()) {
			throw new InvalidFieldsException(violations);
		}
		return new CouponCodeService.NewCodes.Manual(codes);
	}

	private static CouponCodeDto toDto(CouponCodeService.CouponCodeView code) {
		return new CouponCodeDto(code.codeId(), code.promotionId(), code.code(),
				CouponCodeStatusDto.fromValue(code.status()), code.assignedCustomerId(), code.maxRedemptions(),
				code.redeemedCount(), (code.validUntil() != null) ? utc(code.validUntil()) : null,
				utc(code.createdAt()), utc(code.updatedAt()));
	}

	@Override
	@RequiresPermission(Permission.PROMOTION_VIEW)
	public ResponseEntity<PromotionSimulationDto> simulatePromotions(PromotionSimulateRequestDto body,
			String xCsrfToken) {
		List<InvalidFieldsException.Violation> nulls = new ArrayList<>();
		requireWithoutNulls("lines", body.getLines(), nulls);
		if (body.getLines() != null) {
			for (int i = 0; i < body.getLines().size(); i++) {
				if (body.getLines().get(i) != null) {
					requireWithoutNulls("lines[" + i + "].optionItemIds", body.getLines().get(i).getOptionItemIds(),
							nulls);
				}
			}
		}
		if (!nulls.isEmpty()) {
			throw new InvalidFieldsException(nulls);
		}
		// The Branch is in the body, not the path: the handler checks the scope (API README §3.1).
		PermissionScope scope = this.permissions.scopeOf(AuthenticatedSession.require().userId(),
				Permission.PROMOTION_VIEW);
		if (!scope.everyBranch() && !scope.branchIds().contains(body.getBranchId())) {
			throw new DomainException(CommonErrorCode.BRANCH_SCOPE_DENIED,
					"Branch " + body.getBranchId() + " is outside the caller's scope");
		}
		PromotionSimulationService.Simulation simulation = this.simulations
			.simulate(new PromotionSimulationService.Request(body.getBranchId(),
					body.getLines()
						.stream()
						.map(line -> new PromotionSimulationService.Item(line.getProductId(), line.getVariantId(),
								line.getOptionItemIds(), line.getQuantity()))
						.toList(),
					body.getFulfillment().getRequestedDate(), LocalTime.parse(body.getFulfillment().getSlotStart()),
					body.getOrderType().getValue(), body.getCustomerId(),
					body.getCouponCode(), (body.getAt() != null) ? body.getAt().toInstant() : null));
		PromotionPricing.Result result = simulation.result();
		PromotionSimulatedCouponDto coupon = (result.coupon() != null)
				? new PromotionSimulatedCouponDto(result.coupon().code(),
						PromotionSimulatedCouponDto.StatusEnum.fromValue(result.coupon().status().name()),
						(result.coupon().reason() != null)
								? PromotionSimulatedCouponDto.ReasonEnum.fromValue(result.coupon().reason()) : null)
				: null;
		return ResponseEntity.ok(new PromotionSimulationDto(simulation.lines()
			.stream()
			.map(line -> new PromotionSimulatedLineDto(line.index(), line.productId(), line.quantity(),
					line.unitPrice(), line.grossLineTotal(), line.productDiscountAmount(),
					line.orderDiscountAllocated(), line.netLineTotal(), line.issues()))
			.toList(),
				result.applied()
					.stream()
					.map(one -> new PromotionSimulatedPromotionDto(one.promotionId(), one.name(),
							PromotionSimulatedPromotionDto.ScopeEnum.fromValue(one.scope()), one.amount(),
							one.viaCoupon()))
					.toList(),
				coupon, new PromotionSimulatedTotalsDto(simulation.grossProductSubtotal(),
						result.productDiscountTotal(), result.orderDiscountTotal(), simulation.total())));
	}

	private PromotionAdminService.Actor actor() {
		ClientInfo client = ClientInfo.from(this.request);
		return new PromotionAdminService.Actor(AuthenticatedSession.require().userId(), client.ipAddress(),
				client.userAgent());
	}

	private static ResponseEntity<PromotionDto> withETag(PromotionView promotion) {
		return ResponseEntity.ok().eTag(VersionTags.of(promotion.version())).body(toDto(promotion));
	}

	private static PromotionDto toDto(PromotionView view) {
		PromotionSettings config = view.settings();
		Eligibility eligibility = config.eligibility();
		return new PromotionDto(view.promotionId(), config.code(), config.name(), config.description(),
				PromotionActivationTypeDto.fromValue(config.activationType()),
				PromotionStatusDto.fromValue(view.status()), config.priority(), utc(config.startsAt()),
				utc(config.endsAt()),
				new PromotionBenefitDto(PromotionBenefitDto.TypeEnum.fromValue(config.benefit().type()),
						config.benefit().value())
					.maxDiscountAmount(config.benefit().maxDiscountAmount()),
				new PromotionScopeDto(PromotionScopeDto.TypeEnum.fromValue(config.scope().type()))
					.targets(config.scope()
						.targets()
						.stream()
						.map(target -> new PromotionTargetDto(PromotionTargetDto.TypeEnum.fromValue(target.type()),
								target.id())
							.excluded(target.excluded()))
						.toList()),
				new PromotionStackingDto(PromotionStackingDto.ModeEnum.fromValue(config.stacking().mode()),
						PromotionStackingGroupDto.fromValue(config.stacking().group()))
					.compatibleGroups(config.stacking()
						.compatibleGroups()
						.stream()
						.map(PromotionStackingGroupDto::fromValue)
						.toList()),
				new PromotionEligibilityDto().branchIds(eligibility.branchIds())
					.fulfillmentTypes(eligibility.fulfillmentTypes()
						.stream()
						.map(PromotionEligibilityDto.FulfillmentTypesEnum::fromValue)
						.toList())
					.orderTypes(eligibility.orderTypes()
						.stream()
						.map(PromotionEligibilityDto.OrderTypesEnum::fromValue)
						.toList())
					.weekdays(eligibility.weekdays())
					.timeWindows(eligibility.timeWindows()
						.stream()
						.map(window -> new PromotionTimeWindowDto(window.start().toString(),
								window.end().toString()))
						.toList())
					.minEligibleSubtotal(eligibility.minEligibleSubtotal())
					.firstOrderOnly(eligibility.firstOrderOnly()),
				new PromotionLimitsDto().total(config.limits().total())
					.perCustomer(config.limits().perCustomer())
					.daily(config.limits().daily())
					.perBranch(config.limits().perBranch()),
				PromotionDto.CancellationUsagePolicyEnum.fromValue(config.cancellationUsagePolicy()),
				PromotionDto.RiskPolicyEnum.fromValue(config.riskPolicy()),
				new PromotionUsageDto(view.usedCount(), view.lockedByUsage()), utc(view.createdAt()),
				utc(view.updatedAt()), view.version());
	}

	private static Instant instant(OffsetDateTime time) {
		return (time != null) ? time.toInstant() : null;
	}

	private static OffsetDateTime utc(Instant instant) {
		return (instant != null) ? instant.atOffset(ZoneOffset.UTC) : null;
	}

	private static String blankToNull(String text) {
		return (text == null || text.isBlank()) ? null : text.strip();
	}

}
