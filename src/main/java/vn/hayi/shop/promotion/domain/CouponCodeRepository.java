package vn.hayi.shop.promotion.domain;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface CouponCodeRepository extends JpaRepository<CouponCode, UUID> {

	/** Which of {@code codes} (upper case) already exist, on any Promotion. */
	@Query("select c.code from CouponCode c where c.code in :codes")
	List<String> findExisting(Collection<String> codes);

	Optional<CouponCode> findByIdAndPromotionId(UUID id, UUID promotionId);

	/** @param code stored form (upper case) */
	Optional<CouponCode> findByCode(String code);

	/**
	 * Oldest first, as created; a {@code null} status or pattern does not restrict. {@code codePattern} is a LIKE
	 * pattern with {@code \} as escape character.
	 */
	@Query(value = "select c from CouponCode c where c.promotionId = :promotionId"
			+ " and (:status is null or c.status = :status)"
			+ " and (:codePattern is null or c.code like :codePattern escape '\\') order by c.createdAt, c.id",
			countQuery = "select count(c) from CouponCode c where c.promotionId = :promotionId"
					+ " and (:status is null or c.status = :status)"
					+ " and (:codePattern is null or c.code like :codePattern escape '\\')")
	Page<CouponCode> search(UUID promotionId, CouponCode.Status status, String codePattern, Pageable pageable);

}
