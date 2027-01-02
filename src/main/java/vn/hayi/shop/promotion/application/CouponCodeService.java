package vn.hayi.shop.promotion.application;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import vn.hayi.shop.audit.api.AuditEntry;
import vn.hayi.shop.audit.api.AuditRecorder;
import vn.hayi.shop.audit.api.AuditSource;
import vn.hayi.shop.promotion.domain.CouponCode;
import vn.hayi.shop.promotion.domain.CouponCodeGenerator;
import vn.hayi.shop.promotion.domain.CouponCodeRepository;
import vn.hayi.shop.promotion.domain.Promotion;
import vn.hayi.shop.promotion.domain.PromotionErrorCode;
import vn.hayi.shop.promotion.domain.PromotionRepository;
import vn.hayi.shop.promotion.domain.PromotionStatus;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;

/** Coupon codes of a {@code COUPON} Promotion (API 11 §1, Promotion §10.2): add, list, disable. Audited. */
@Service
public class CouponCodeService {

	private static final String CODE_UNIQUE_KEY = "uk_prm_coupon_code__code";

	private final CouponCodeRepository codes;

	private final PromotionRepository promotions;

	private final AuditRecorder audit;

	private final Clock clock;

	/** Tries of {@link #add}: a deadlock or a code taken meanwhile, then the answer with the winner's codes seen. */
	private static final int ATTEMPTS = 3;

	private final CouponCodeGenerator generator = new CouponCodeGenerator(new SecureRandom());

	/** Each try of {@link #add} in its own transaction; READ_COMMITTED, so a retry sees codes committed meanwhile. */
	private final TransactionTemplate transaction;

	CouponCodeService(CouponCodeRepository codes, PromotionRepository promotions, AuditRecorder audit, Clock clock,
			PlatformTransactionManager transactions) {
		this.codes = codes;
		this.promotions = promotions;
		this.audit = audit;
		this.clock = clock;
		this.transaction = new TransactionTemplate(transactions);
		this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
		this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
	}

	/** What to add: the codes typed in, or how many to generate. */
	public sealed interface NewCodes {

		/** Distinct with case ignored; the web layer checks their format. */
		record Manual(List<String> codes) implements NewCodes {
		}

		/** {@code length} random characters after {@code prefix}. */
		record Generate(int count, String prefix, int length) implements NewCodes {
		}

	}

	public record CouponCodeView(UUID codeId, UUID promotionId, String code, String status, UUID assignedCustomerId,
			Integer maxRedemptions, int redeemedCount, Instant validUntil, Instant createdAt, Instant updatedAt) {
	}

	public record CouponCodePage(List<CouponCodeView> items, int number, int size, long totalElements,
			int totalPages) {
	}

	/**
	 * Adds codes to a {@code COUPON} Promotion that is not archived. A typed code that another code already uses,
	 * case ignored, fails the whole request with {@code 409 COUPON_CODE_TAKEN}; generated codes avoid them.
	 */
	public List<CouponCodeView> add(UUID promotionId, NewCodes request, PromotionAdminService.Actor actor) {
		for (int attempt = 1;; attempt++) {
			try {
				return this.transaction.execute(status -> addOnce(promotionId, request, actor));
			}
			catch (PessimisticLockingFailureException ex) {
				// Requests inserting the same codes deadlock on the unique key; the loser tries again, and then sees
				// the winner's codes as taken.
				if (attempt >= ATTEMPTS) {
					throw new DomainException(CommonErrorCode.CONCURRENT_MODIFICATION,
							"Coupon codes of promotion " + promotionId + " kept colliding: " + ex.getMessage());
				}
			}
			catch (DataIntegrityViolationException ex) {
				String message = NestedExceptionUtils.getMostSpecificCause(ex).getMessage();
				if (message == null || !message.contains(CODE_UNIQUE_KEY)) {
					throw ex;
				}
				// A concurrent request took a code after the check: the next try names it (typed) or avoids it.
				if (attempt >= ATTEMPTS) {
					throw new RuleViolationsException(PromotionErrorCode.COUPON_CODE_TAKEN,
							List.of(new RuleViolationsException.Violation("codes", "TAKEN")));
				}
			}
		}
	}

	private List<CouponCodeView> addOnce(UUID promotionId, NewCodes request, PromotionAdminService.Actor actor) {
		Instant now = this.clock.instant();
		Promotion promotion = findPromotion(promotionId);
		if (!promotion.isCoupon()) {
			throw new RuleViolationsException(PromotionErrorCode.PROMOTION_INVALID_CONFIG,
					List.of(new RuleViolationsException.Violation("activationType", "NOT_COUPON")));
		}
		PromotionStatus status = promotion.statusAt(now);
		if (status == PromotionStatus.ARCHIVED) {
			throw new DomainException(PromotionErrorCode.PROMOTION_INVALID_TRANSITION,
					"Promotion " + promotionId + " is archived", status.name());
		}
		List<String> values = switch (request) {
			case NewCodes.Manual manual -> manual(manual.codes());
			case NewCodes.Generate generate -> List.copyOf(this.generator.generate(generate.count(),
					generate.prefix(), generate.length(), batch -> new HashSet<>(this.codes.findExisting(batch))));
		};
		List<CouponCode> issued = values.stream().map(code -> CouponCode.issue(promotionId, code, now)).toList();
		// Inserted in the unique key's order, so two requests sharing codes take their locks in the same order: the
		// later one waits for the first and then fails on the duplicate, instead of both deadlocking (BE #275).
		this.codes.saveAllAndFlush(
				issued.stream().sorted(Comparator.comparing(CouponCode::getCode, CouponCode.INDEX_ORDER)).toList());
		Map<String, Object> after = new LinkedHashMap<>();
		after.put("count", issued.size());
		if (request instanceof NewCodes.Generate generate) {
			after.put("generate", Map.of("count", generate.count(), "prefix", generate.prefix(), "length",
					generate.length()));
		}
		else {
			after.put("codes", values);
		}
		this.audit.record(AuditEntry
			.of(ActorContext.staff(actor.userId(), null), AuditSource.BACKOFFICE_WEB, "COUPON_CODES_CREATE",
					"PROMOTION", promotionId)
			.withNewValue(after)
			.withClient(actor.ipAddress(), actor.userAgent()));
		return issued.stream().map(CouponCodeService::view).toList();
	}

	private List<String> manual(List<String> typed) {
		List<String> normalized = typed.stream().map(CouponCode::normalize).toList();
		Set<String> existing = new HashSet<>(this.codes.findExisting(normalized));
		List<RuleViolationsException.Violation> taken = new ArrayList<>();
		for (int i = 0; i < normalized.size(); i++) {
			if (existing.contains(normalized.get(i))) {
				taken.add(new RuleViolationsException.Violation("codes[" + i + "]", "TAKEN"));
			}
		}
		if (!taken.isEmpty()) {
			throw new RuleViolationsException(PromotionErrorCode.COUPON_CODE_TAKEN, taken);
		}
		return normalized;
	}

	/**
	 * Oldest first; a {@code null} status does not restrict. {@code q} matches the start of the code, case ignored,
	 * after trimming; blank means no filter (Decision BS1). LIKE wildcards in it match literally.
	 */
	@Transactional(readOnly = true)
	public CouponCodePage list(UUID promotionId, String status, String q, int page, int size) {
		findPromotion(promotionId);
		String prefix = (q != null) ? CouponCode.normalize(q) : "";
		String pattern = prefix.isEmpty() ? null
				: prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
		Page<CouponCode> found = this.codes.search(promotionId,
				(status != null) ? CouponCode.Status.valueOf(status) : null, pattern, PageRequest.of(page, size));
		return new CouponCodePage(found.getContent().stream().map(CouponCodeService::view).toList(),
				found.getNumber(), found.getSize(), found.getTotalElements(), found.getTotalPages());
	}

	/**
	 * The code no longer activates the Promotion. Idempotent: a disabled code is returned as it is, and not audited
	 * again. A code of another Promotion is not found.
	 */
	@Transactional
	public CouponCodeView disable(UUID promotionId, UUID codeId, PromotionAdminService.Actor actor) {
		CouponCode code = this.codes.findByIdAndPromotionId(codeId, promotionId)
			.orElseThrow(() -> new DomainException(PromotionErrorCode.PROMOTION_NOT_FOUND,
					"No coupon code " + codeId + " on promotion " + promotionId));
		String before = code.getStatus().name();
		if (code.disable(this.clock.instant())) {
			this.codes.saveAndFlush(code);
			this.audit.record(AuditEntry
				.of(ActorContext.staff(actor.userId(), null), AuditSource.BACKOFFICE_WEB, "COUPON_CODE_DISABLE",
						"COUPON_CODE", codeId)
				.withOldValue(Map.of("status", before))
				.withNewValue(Map.of("status", code.getStatus().name(), "code", code.getCode()))
				.withClient(actor.ipAddress(), actor.userAgent()));
		}
		return view(code);
	}

	private Promotion findPromotion(UUID promotionId) {
		return this.promotions.findById(promotionId)
			.orElseThrow(() -> new DomainException(PromotionErrorCode.PROMOTION_NOT_FOUND,
					"No promotion " + promotionId));
	}

	private static CouponCodeView view(CouponCode code) {
		return new CouponCodeView(code.getId(), code.getPromotionId(), code.getCode(), code.getStatus().name(),
				code.getAssignedCustomerId(), code.getMaxRedemptions(), code.getRedeemedCount(), code.getValidUntil(),
				code.getCreatedAt(), code.getUpdatedAt());
	}

}
