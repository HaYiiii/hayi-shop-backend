package vn.hayi.shop.promotion.application;

import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;

import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.audit.api.AuditEntry;
import vn.hayi.shop.audit.api.AuditRecorder;
import vn.hayi.shop.audit.api.AuditSource;
import vn.hayi.shop.branch.api.BranchDirectory;
import vn.hayi.shop.promotion.domain.Promotion;
import vn.hayi.shop.promotion.domain.PromotionConfig;
import vn.hayi.shop.promotion.domain.PromotionConfig.ActivationType;
import vn.hayi.shop.promotion.domain.PromotionErrorCode;
import vn.hayi.shop.promotion.domain.PromotionRepository;
import vn.hayi.shop.promotion.domain.PromotionStatus;
import vn.hayi.shop.promotion.domain.PromotionUsages;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;
import vn.hayi.shop.shared.error.DomainException;

/**
 * Backoffice administration of Promotions (API 11 §1–3): config and lifecycle. Every change is audited in the same
 * transaction (Audit §17.2).
 */
@Service
public class PromotionAdminService {

	private static final String CODE_UNIQUE_KEY = "uk_prm_promotion__code";

	private static final Sort NEWEST_FIRST = Sort.by(Sort.Order.desc("createdAt"), Sort.Order.desc("id"));

	private final PromotionRepository promotions;

	private final PromotionUsages usages;

	private final BranchDirectory branches;

	private final AuditRecorder audit;

	private final Clock clock;

	PromotionAdminService(PromotionRepository promotions, PromotionUsages usages, BranchDirectory branches,
			AuditRecorder audit, Clock clock) {
		this.promotions = promotions;
		this.usages = usages;
		this.branches = branches;
		this.audit = audit;
		this.clock = clock;
	}

	/** Who is asking, for the audit record. */
	public record Actor(UUID userId, String ipAddress, String userAgent) {
	}

	/** A {@code null} field does not restrict; {@code activeAt}: running at that instant. */
	public record Filter(String status, String activationType, UUID branchId, Instant activeAt) {

		PromotionStatus statusValue() {
			return (this.status != null) ? PromotionStatus.valueOf(this.status) : null;
		}

		ActivationType activationTypeValue() {
			return (this.activationType != null) ? ActivationType.valueOf(this.activationType) : null;
		}

	}

	/**
	 * {@code status} as seen now, {@code EXPIRED} included. {@code lockedByUsage}: consumed at least once, so only
	 * name, description and a later end may change.
	 */
	public record PromotionView(UUID promotionId, PromotionSettings settings, String status, long usedCount,
			boolean lockedByUsage, Instant createdAt, Instant updatedAt, long version) {
	}

	public record PromotionPage(List<PromotionView> items, int number, int size, long totalElements,
			int totalPages) {
	}

	@Transactional
	public PromotionView create(PromotionSettings settings, Actor actor) {
		Instant now = this.clock.instant();
		PromotionConfig config = settings.toConfig();
		Promotion promotion = Promotion.draft(config, now);
		requireBranches(config, Set.of());
		if (this.promotions.existsByCodeIgnoreCase(config.code())) {
			throw codeTaken(config.code());
		}
		save(promotion, config.code());
		record(actor, "PROMOTION_CREATE", promotion, null, Promotion.values(config));
		return view(promotion, PromotionUsages.Summary.NONE, now);
	}

	/**
	 * Replaces the config with what {@code patch} makes of the current one, if still at {@code expected} (API 11
	 * §1). An edit that changes nothing keeps the version and is not audited.
	 */
	@Transactional
	public PromotionView update(UUID promotionId, UnaryOperator<PromotionSettings> patch, ExpectedVersion expected,
			Actor actor) {
		Instant now = this.clock.instant();
		Promotion promotion = find(promotionId);
		expected.verify(promotion.getVersion());
		PromotionConfig current = promotion.config();
		PromotionConfig next = patch.apply(PromotionSettings.of(current)).toConfig();
		// Queries run before the edit changes the entity: a query after it would flush the change first.
		PromotionUsages.Summary usage = this.usages.summary(promotionId);
		boolean codeTaken = !next.code().equalsIgnoreCase(current.code())
				&& this.promotions.existsByCodeIgnoreCase(next.code());
		Promotion.Diff diff = promotion.edit(next, usage.used(), now);
		if (diff.isEmpty()) {
			return view(promotion, usage, now);
		}
		if (codeTaken) {
			throw codeTaken(next.code());
		}
		requireBranches(next, new HashSet<>(current.eligibility().branchIds()));
		save(promotion, next.code());
		record(actor, "PROMOTION_UPDATE", promotion, diff.oldValues(), diff.newValues());
		return view(promotion, usage, now);
	}

	@Transactional
	public PromotionView schedule(UUID promotionId, ExpectedVersion expected, Actor actor) {
		return move(promotionId, expected, actor, "PROMOTION_SCHEDULE", Promotion::schedule);
	}

	@Transactional
	public PromotionView pause(UUID promotionId, ExpectedVersion expected, Actor actor) {
		return move(promotionId, expected, actor, "PROMOTION_PAUSE", Promotion::pause);
	}

	@Transactional
	public PromotionView resume(UUID promotionId, ExpectedVersion expected, Actor actor) {
		return move(promotionId, expected, actor, "PROMOTION_RESUME", Promotion::resume);
	}

	@Transactional
	public PromotionView archive(UUID promotionId, ExpectedVersion expected, Actor actor) {
		return move(promotionId, expected, actor, "PROMOTION_ARCHIVE", Promotion::archive);
	}

	@Transactional(readOnly = true)
	public PromotionView get(UUID promotionId) {
		return view(find(promotionId), this.usages.summary(promotionId), this.clock.instant());
	}

	/** Newest first (API 11 §1). */
	@Transactional(readOnly = true)
	public PromotionPage list(Filter filter, int page, int size) {
		Instant now = this.clock.instant();
		Page<Promotion> found = this.promotions.findAll(PromotionSpecifications.matching(filter, now),
				PageRequest.of(page, size, NEWEST_FIRST));
		Map<UUID, PromotionUsages.Summary> usage = this.usages
			.summaries(found.getContent().stream().map(Promotion::getId).toList());
		return new PromotionPage(
				found.getContent().stream().map(p -> view(p, usage.get(p.getId()), now)).toList(),
				found.getNumber(), found.getSize(), found.getTotalElements(), found.getTotalPages());
	}

	private interface Transition {

		void apply(Promotion promotion, Instant now);

	}

	private PromotionView move(UUID promotionId, ExpectedVersion expected, Actor actor, String action,
			Transition transition) {
		Instant now = this.clock.instant();
		Promotion promotion = find(promotionId);
		expected.verify(promotion.getVersion());
		PromotionStatus before = promotion.statusAt(now);
		transition.apply(promotion, now);
		this.promotions.saveAndFlush(promotion);
		record(actor, action, promotion, Map.of("status", before), Map.of("status", promotion.statusAt(now)));
		return view(promotion, this.usages.summary(promotionId), now);
	}

	/** Branches newly named must exist; ones already kept are not checked again. */
	private void requireBranches(PromotionConfig config, Set<UUID> known) {
		config.eligibility().branchIds().stream().filter(id -> !known.contains(id))
			.forEach(this.branches::requireExists);
	}

	private void save(Promotion promotion, String code) {
		try {
			this.promotions.saveAndFlush(promotion);
		}
		catch (DataIntegrityViolationException ex) {
			// A concurrent write took the code after the check; any other violation is a bug, not a conflict.
			String message = NestedExceptionUtils.getMostSpecificCause(ex).getMessage();
			if (message != null && message.contains(CODE_UNIQUE_KEY)) {
				throw codeTaken(code);
			}
			throw ex;
		}
	}

	private Promotion find(UUID promotionId) {
		return this.promotions.findById(promotionId)
			.orElseThrow(() -> new DomainException(PromotionErrorCode.PROMOTION_NOT_FOUND,
					"No promotion " + promotionId));
	}

	private static DomainException codeTaken(String code) {
		return new DomainException(PromotionErrorCode.PROMOTION_CODE_TAKEN, "Promotion code taken: " + code, code);
	}

	private void record(Actor actor, String action, Promotion promotion, Map<String, ?> before,
			Map<String, ?> after) {
		this.audit.record(AuditEntry
			.of(ActorContext.staff(actor.userId(), null), AuditSource.BACKOFFICE_WEB, action, "PROMOTION",
					promotion.getId())
			.withOldValue(before)
			.withNewValue(after)
			.withClient(actor.ipAddress(), actor.userAgent()));
	}

	private static PromotionView view(Promotion promotion, PromotionUsages.Summary usage, Instant now) {
		return new PromotionView(promotion.getId(), PromotionSettings.of(promotion.config()),
				promotion.statusAt(now).name(), usage.usedCount(), usage.used(), promotion.getCreatedAt(),
				promotion.getUpdatedAt(), promotion.getVersion());
	}

}
