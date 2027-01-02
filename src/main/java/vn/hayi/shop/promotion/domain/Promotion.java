package vn.hayi.shop.promotion.domain;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import jakarta.persistence.CollectionTable;
import jakarta.persistence.Column;
import jakarta.persistence.ElementCollection;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.Version;

import org.springframework.data.domain.Persistable;

import vn.hayi.shop.promotion.domain.PromotionConfig.ActivationType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Benefit;
import vn.hayi.shop.promotion.domain.PromotionConfig.BenefitType;
import vn.hayi.shop.promotion.domain.PromotionConfig.CancellationUsagePolicy;
import vn.hayi.shop.promotion.domain.PromotionConfig.Eligibility;
import vn.hayi.shop.promotion.domain.PromotionConfig.Limits;
import vn.hayi.shop.promotion.domain.PromotionConfig.RiskPolicy;
import vn.hayi.shop.promotion.domain.PromotionConfig.Scope;
import vn.hayi.shop.promotion.domain.PromotionConfig.ScopeType;
import vn.hayi.shop.promotion.domain.PromotionConfig.Stacking;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingGroup;
import vn.hayi.shop.promotion.domain.PromotionConfig.StackingMode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * A Promotion and its config (Promotion §10.1–10.9, ERD 10). Created {@code DRAFT}; the stored status moves only
 * by the admin actions below, and {@link #statusAt} derives {@code ACTIVE} and {@code EXPIRED} from the window.
 */
@Entity
@Table(name = "prm_promotion")
public class Promotion implements Persistable<UUID> {

	/** What an edit may still change once the Promotion was used: nothing that changes a price (API 11 §1). */
	private static final Set<String> FIELDS_FREE_AFTER_USE = Set.of("name", "description");

	@Id
	private UUID id;

	private String code;

	private String name;

	private String description;

	@Enumerated(EnumType.STRING)
	private ActivationType activationType;

	/** Stored status: never {@code EXPIRED}; read {@link #statusAt}. */
	@Enumerated(EnumType.STRING)
	private PromotionStatus status;

	private int priority;

	private Instant startsAt;

	private Instant endsAt;

	@Enumerated(EnumType.STRING)
	private BenefitType benefitType;

	private long benefitValue;

	private Long maxDiscountAmount;

	@Enumerated(EnumType.STRING)
	private ScopeType scopeType;

	@Enumerated(EnumType.STRING)
	private StackingMode stackingMode;

	@Enumerated(EnumType.STRING)
	private StackingGroup stackingGroup;

	/** JSON, converted by {@code promotion.infrastructure.CompatibleGroupsConverter}. */
	private CompatibleGroups compatibleGroups;

	private Long minEligibleSubtotal;

	private boolean firstOrderOnly;

	/** JSON, converted by {@code promotion.infrastructure.EligibilityRulesConverter}. */
	private EligibilityRules eligibility;

	/** No row = every Branch (ERD 10). */
	@ElementCollection(fetch = FetchType.EAGER)
	@CollectionTable(name = "prm_promotion_branch", joinColumns = @JoinColumn(name = "promotion_id"))
	@Column(name = "branch_id")
	private Set<UUID> branchIds = new LinkedHashSet<>();

	/** Empty for ORDER scope (ERD 10). */
	@ElementCollection(fetch = FetchType.EAGER)
	@CollectionTable(name = "prm_promotion_target", joinColumns = @JoinColumn(name = "promotion_id"))
	private Set<PromotionTarget> targets = new LinkedHashSet<>();

	private Integer totalLimit;

	private Integer perCustomerLimit;

	private Integer dailyLimit;

	private Integer perBranchLimit;

	@Enumerated(EnumType.STRING)
	private CancellationUsagePolicy cancellationUsagePolicy;

	@Enumerated(EnumType.STRING)
	private RiskPolicy riskPolicy;

	@Column(updatable = false)
	private Instant createdAt;

	private Instant updatedAt;

	@Version
	private long version;

	/**
	 * The id is made here, so without this a save would merge: the copy it manages recreates {@code branchIds} and
	 * moves the version past the one answered (BE #273).
	 */
	@Transient
	private boolean isNew;

	protected Promotion() {
	}

	/**
	 * A new {@code DRAFT}.
	 * @throws RuleViolationsException {@code PROMOTION_INVALID_CONFIG}
	 */
	public static Promotion draft(PromotionConfig config, Instant now) {
		config.requireValid();
		Promotion promotion = new Promotion();
		promotion.id = UuidV7.generate();
		promotion.isNew = true;
		promotion.status = PromotionStatus.DRAFT;
		promotion.apply(config);
		promotion.createdAt = now;
		promotion.updatedAt = now;
		return promotion;
	}

	/** The status as the admin and the engine see it at {@code now} (Promotion §10.3). */
	public PromotionStatus statusAt(Instant now) {
		return switch (this.status) {
			case DRAFT, ARCHIVED, EXPIRED -> this.status;
			case SCHEDULED, ACTIVE, PAUSED -> {
				if (this.endsAt != null && !this.endsAt.isAfter(now)) {
					yield PromotionStatus.EXPIRED;
				}
				if (this.status == PromotionStatus.SCHEDULED && (this.startsAt == null || !this.startsAt.isAfter(now))) {
					yield PromotionStatus.ACTIVE;
				}
				yield this.status;
			}
		};
	}

	/** The fields an edit changed, by their API name — what Audit records. */
	public record Diff(Map<String, Object> oldValues, Map<String, Object> newValues) {

		public boolean isEmpty() {
			return this.oldValues.isEmpty();
		}

	}

	/**
	 * Replaces the config while {@code DRAFT}, {@code SCHEDULED} or {@code PAUSED} (API 11 §1). Once {@code used},
	 * only name, description and a later {@code endsAt} may change. Outside {@code DRAFT} the window must not have
	 * ended, or the edit would expire the Promotion.
	 * @throws DomainException {@code PROMOTION_INVALID_TRANSITION} or {@code PROMOTION_LOCKED_BY_USAGE}
	 * @throws RuleViolationsException {@code PROMOTION_INVALID_CONFIG}
	 */
	public Diff edit(PromotionConfig next, boolean used, Instant now) {
		PromotionStatus current = statusAt(now);
		if (current != PromotionStatus.DRAFT && current != PromotionStatus.SCHEDULED
				&& current != PromotionStatus.PAUSED) {
			throw new DomainException(PromotionErrorCode.PROMOTION_INVALID_TRANSITION,
					"Promotion " + this.id + " is " + current + ": not editable", current.name());
		}
		next.requireValid();
		Map<String, Object> before = values(config());
		Map<String, Object> after = values(next);
		Diff diff = new Diff(new LinkedHashMap<>(), new LinkedHashMap<>());
		before.forEach((field, value) -> {
			if (!Objects.equals(value, after.get(field))) {
				diff.oldValues().put(field, value);
				diff.newValues().put(field, after.get(field));
			}
		});
		if (diff.isEmpty()) {
			return diff;
		}
		if (used) {
			requireFreeAfterUse(diff, next);
		}
		if (current != PromotionStatus.DRAFT && next.endsAt() != null && !next.endsAt().isAfter(now)) {
			throw PromotionConfig.invalid(List.of(new RuleViolationsException.Violation("endsAt", "ALREADY_ENDED")));
		}
		apply(next);
		this.updatedAt = now;
		return diff;
	}

	private void requireFreeAfterUse(Diff diff, PromotionConfig next) {
		for (String field : diff.oldValues().keySet()) {
			boolean laterEnd = field.equals("endsAt") && this.endsAt != null && next.endsAt() != null
					&& next.endsAt().isAfter(this.endsAt);
			if (!FIELDS_FREE_AFTER_USE.contains(field) && !laterEnd) {
				throw new DomainException(PromotionErrorCode.PROMOTION_LOCKED_BY_USAGE,
						"Promotion " + this.id + " was used: " + field + " is locked", field);
			}
		}
	}

	/**
	 * {@code DRAFT → SCHEDULED}, or {@code ACTIVE} at once when {@code startsAt} is not in the future (API 11 §1). A
	 * window that has already ended cannot be scheduled.
	 */
	public void schedule(Instant now) {
		requireStatus(now, "schedule", PromotionStatus.DRAFT);
		if (this.endsAt != null && !this.endsAt.isAfter(now)) {
			throw PromotionConfig.invalid(List.of(new RuleViolationsException.Violation("endsAt", "ALREADY_ENDED")));
		}
		move((this.startsAt == null || !this.startsAt.isAfter(now)) ? PromotionStatus.ACTIVE
				: PromotionStatus.SCHEDULED, now);
	}

	/** {@code ACTIVE → PAUSED}. */
	public void pause(Instant now) {
		requireStatus(now, "pause", PromotionStatus.ACTIVE);
		move(PromotionStatus.PAUSED, now);
	}

	/**
	 * {@code PAUSED → ACTIVE}, or {@code SCHEDULED} when an edit while paused moved {@code startsAt} into the future;
	 * an expired Promotion stays expired.
	 */
	public void resume(Instant now) {
		requireStatus(now, "resume", PromotionStatus.PAUSED);
		move((this.startsAt != null && this.startsAt.isAfter(now)) ? PromotionStatus.SCHEDULED
				: PromotionStatus.ACTIVE, now);
	}

	/** Any status but {@code ARCHIVED} → {@code ARCHIVED}, for good. */
	public void archive(Instant now) {
		if (statusAt(now) == PromotionStatus.ARCHIVED) {
			throw invalidTransition("archive", PromotionStatus.ARCHIVED);
		}
		move(PromotionStatus.ARCHIVED, now);
	}

	private void requireStatus(Instant now, String action, PromotionStatus required) {
		PromotionStatus current = statusAt(now);
		if (current != required) {
			throw invalidTransition(action, current);
		}
	}

	private DomainException invalidTransition(String action, PromotionStatus current) {
		return new DomainException(PromotionErrorCode.PROMOTION_INVALID_TRANSITION,
				"Cannot " + action + " promotion " + this.id + " in " + current, current.name());
	}

	private void move(PromotionStatus next, Instant now) {
		this.status = next;
		this.updatedAt = now;
	}

	/** The current config, as an edit starts from it. */
	public PromotionConfig config() {
		EligibilityRules rules = (this.eligibility != null) ? this.eligibility
				: new EligibilityRules(null, null, null, null);
		return new PromotionConfig(this.code, this.name, this.description, this.activationType, this.priority,
				this.startsAt, this.endsAt, new Benefit(this.benefitType, this.benefitValue, this.maxDiscountAmount),
				new Scope(this.scopeType, this.targets.stream().map(PromotionTarget::toTarget).toList()),
				new Stacking(this.stackingMode, this.stackingGroup,
						(this.compatibleGroups != null) ? this.compatibleGroups.groups() : List.of()),
				new Eligibility(List.copyOf(this.branchIds), rules.fulfillmentTypes(), rules.orderTypes(),
						rules.weekdays(), rules.timeWindows(), this.minEligibleSubtotal, this.firstOrderOnly),
				new Limits(this.totalLimit, this.perCustomerLimit, this.dailyLimit, this.perBranchLimit),
				this.cancellationUsagePolicy, this.riskPolicy);
	}

	/** The config by API field name, for Audit and for telling what an edit changed. */
	public static Map<String, Object> values(PromotionConfig config) {
		Map<String, Object> values = new LinkedHashMap<>();
		values.put("code", config.code());
		values.put("name", config.name());
		values.put("description", config.description());
		values.put("activationType", config.activationType());
		values.put("priority", config.priority());
		values.put("startsAt", config.startsAt());
		values.put("endsAt", config.endsAt());
		values.put("benefit", config.benefit());
		values.put("scope", config.scope());
		values.put("stacking", config.stacking());
		values.put("eligibility", config.eligibility());
		values.put("limits", config.limits());
		values.put("cancellationUsagePolicy", config.cancellationUsagePolicy());
		values.put("riskPolicy", config.riskPolicy());
		return values;
	}

	private void apply(PromotionConfig config) {
		this.code = config.code();
		this.name = config.name();
		this.description = config.description();
		this.activationType = config.activationType();
		this.priority = config.priority();
		this.startsAt = config.startsAt();
		this.endsAt = config.endsAt();
		this.benefitType = config.benefit().type();
		this.benefitValue = config.benefit().value();
		this.maxDiscountAmount = config.benefit().maxDiscountAmount();
		this.scopeType = config.scope().type();
		this.targets.clear();
		config.scope().targets().forEach(target -> this.targets.add(PromotionTarget.of(target)));
		this.stackingMode = config.stacking().mode();
		this.stackingGroup = config.stacking().group();
		this.compatibleGroups = new CompatibleGroups(config.stacking().compatibleGroups());
		Eligibility eligibility = config.eligibility();
		this.minEligibleSubtotal = eligibility.minEligibleSubtotal();
		this.firstOrderOnly = eligibility.firstOrderOnly();
		this.eligibility = new EligibilityRules(eligibility.fulfillmentTypes(), eligibility.orderTypes(),
				eligibility.weekdays(), eligibility.timeWindows());
		this.branchIds.clear();
		this.branchIds.addAll(eligibility.branchIds());
		this.totalLimit = config.limits().total();
		this.perCustomerLimit = config.limits().perCustomer();
		this.dailyLimit = config.limits().daily();
		this.perBranchLimit = config.limits().perBranch();
		this.cancellationUsagePolicy = config.cancellationUsagePolicy();
		this.riskPolicy = config.riskPolicy();
	}

	/** Only a {@code COUPON} Promotion is activated by codes (Promotion §10.2). */
	public boolean isCoupon() {
		return this.activationType == ActivationType.COUPON;
	}

	@Override
	public UUID getId() {
		return this.id;
	}

	/** As stored: never {@code EXPIRED}; {@link #statusAt} gives the status shown. */
	public PromotionStatus getStoredStatus() {
		return this.status;
	}

	@Override
	public boolean isNew() {
		return this.isNew;
	}

	@PostPersist
	@PostLoad
	void markNotNew() {
		this.isNew = false;
	}

	public String getCode() {
		return this.code;
	}

	public Instant getCreatedAt() {
		return this.createdAt;
	}

	public Instant getUpdatedAt() {
		return this.updatedAt;
	}

	public long getVersion() {
		return this.version;
	}

}
