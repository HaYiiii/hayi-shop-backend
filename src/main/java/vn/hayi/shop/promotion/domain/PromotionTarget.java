package vn.hayi.shop.promotion.domain;

import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Embeddable;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;

import vn.hayi.shop.promotion.domain.PromotionConfig.TargetType;

/** One row of {@code prm_promotion_target} (ERD 10): what a PRODUCT / CATEGORY scope takes in or leaves out. */
@Embeddable
public record PromotionTarget(@Enumerated(EnumType.STRING) @Column(name = "target_type") TargetType type,
		@Column(name = "target_id") UUID id, @Column(name = "is_excluded") boolean excluded) {

	static PromotionTarget of(PromotionConfig.Target target) {
		return new PromotionTarget(target.type(), target.id(), target.excluded());
	}

	PromotionConfig.Target toTarget() {
		return new PromotionConfig.Target(this.type, this.id, this.excluded);
	}

}
