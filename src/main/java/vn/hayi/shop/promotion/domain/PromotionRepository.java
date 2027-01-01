package vn.hayi.shop.promotion.domain;

import java.util.UUID;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

public interface PromotionRepository extends JpaRepository<Promotion, UUID>, JpaSpecificationExecutor<Promotion> {

	/** Case-insensitive, like the {@code uk_prm_promotion__code} key under the default collation. */
	boolean existsByCodeIgnoreCase(String code);

}
