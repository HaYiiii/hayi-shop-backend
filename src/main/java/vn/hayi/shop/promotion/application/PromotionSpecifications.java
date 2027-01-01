package vn.hayi.shop.promotion.application;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.criteria.CriteriaBuilder;
import jakarta.persistence.criteria.Expression;
import jakarta.persistence.criteria.Path;
import jakarta.persistence.criteria.Predicate;
import jakarta.persistence.criteria.Root;

import org.springframework.data.jpa.domain.Specification;

import vn.hayi.shop.promotion.domain.Promotion;
import vn.hayi.shop.promotion.domain.PromotionStatus;

/** The list filters of API 11 §1 in SQL; the status is the derived one of {@link Promotion#statusAt}. */
final class PromotionSpecifications {

	private PromotionSpecifications() {
	}

	static Specification<Promotion> matching(PromotionAdminService.Filter filter, Instant now) {
		return (root, query, cb) -> {
			List<Predicate> predicates = new ArrayList<>();
			if (filter.status() != null) {
				predicates.add(status(root, cb, filter.statusValue(), now));
			}
			if (filter.activationType() != null) {
				predicates.add(cb.equal(root.get("activationType"), filter.activationTypeValue()));
			}
			if (filter.branchId() != null) {
				Expression<Collection<UUID>> branchIds = root.get("branchIds");
				predicates.add(cb.or(cb.isEmpty(branchIds), cb.isMember(filter.branchId(), branchIds)));
			}
			if (filter.activeAt() != null) {
				predicates.add(cb.and(root.get("status").in(PromotionStatus.SCHEDULED, PromotionStatus.ACTIVE),
						started(root, cb, filter.activeAt()), notEnded(root, cb, filter.activeAt())));
			}
			return cb.and(predicates.toArray(Predicate[]::new));
		};
	}

	/** Mirrors {@link Promotion#statusAt}. */
	private static Predicate status(Root<Promotion> root, CriteriaBuilder cb, PromotionStatus wanted, Instant now) {
		Path<PromotionStatus> stored = root.get("status");
		return switch (wanted) {
			case DRAFT, ARCHIVED -> cb.equal(stored, wanted);
			case EXPIRED -> cb.and(stored.in(PromotionStatus.SCHEDULED, PromotionStatus.ACTIVE, PromotionStatus.PAUSED),
					cb.not(notEnded(root, cb, now)));
			case PAUSED -> cb.and(cb.equal(stored, PromotionStatus.PAUSED), notEnded(root, cb, now));
			case ACTIVE -> cb.and(cb.or(cb.equal(stored, PromotionStatus.ACTIVE),
					cb.and(cb.equal(stored, PromotionStatus.SCHEDULED), started(root, cb, now))),
					notEnded(root, cb, now));
			case SCHEDULED -> cb.and(cb.equal(stored, PromotionStatus.SCHEDULED),
					cb.greaterThan(root.get("startsAt"), now), notEnded(root, cb, now));
		};
	}

	private static Predicate started(Root<Promotion> root, CriteriaBuilder cb, Instant at) {
		Path<Instant> startsAt = root.get("startsAt");
		return cb.or(cb.isNull(startsAt), cb.lessThanOrEqualTo(startsAt, at));
	}

	private static Predicate notEnded(Root<Promotion> root, CriteriaBuilder cb, Instant at) {
		Path<Instant> endsAt = root.get("endsAt");
		return cb.or(cb.isNull(endsAt), cb.greaterThan(endsAt, at));
	}

}
