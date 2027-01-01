package vn.hayi.shop.promotion.domain;

/**
 * Lifecycle of a Promotion (Promotion §10.3). {@code EXPIRED} is derived, never stored: a {@code SCHEDULED},
 * {@code ACTIVE} or {@code PAUSED} Promotion whose {@code endsAt} has passed. Likewise a stored {@code SCHEDULED}
 * whose {@code startsAt} has come is {@code ACTIVE}, so no job has to move it.
 */
public enum PromotionStatus {

	DRAFT,
	SCHEDULED,
	ACTIVE,
	PAUSED,
	EXPIRED,
	ARCHIVED

}
