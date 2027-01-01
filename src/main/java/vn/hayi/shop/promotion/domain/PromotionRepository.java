package vn.hayi.shop.promotion.domain;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

public interface PromotionRepository extends JpaRepository<Promotion, UUID>, JpaSpecificationExecutor<Promotion> {

	/** Case-insensitive, like the {@code uk_prm_promotion__code} key under the default collation. */
	boolean existsByCodeIgnoreCase(String code);

	/** By stored status: the window is the caller's to check. */
	List<Promotion> findByStatusInAndActivationTypeAndScopeType(Collection<PromotionStatus> statuses,
			PromotionConfig.ActivationType activationType, PromotionConfig.ScopeType scopeType);

}
