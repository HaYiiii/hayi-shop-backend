package vn.hayi.shop.expense.domain;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface ExpenseEntryRepository extends JpaRepository<ExpenseEntry, UUID> {

	/** Newest payment first; a {@code null} filter does not restrict. {@code from} and {@code to} are inclusive. */
	@Query(value = "select e from ExpenseEntry e where (:from is null or e.paidOn >= :from)"
			+ " and (:to is null or e.paidOn <= :to)"
			+ " and (:category is null or e.category = :category)"
			+ " and (:branchId is null or e.branchId = :branchId)"
			+ " and (:status is null or e.status = :status)"
			+ " order by e.paidOn desc, e.createdAt desc, e.id desc",
			countQuery = "select count(e) from ExpenseEntry e where (:from is null or e.paidOn >= :from)"
					+ " and (:to is null or e.paidOn <= :to)"
					+ " and (:category is null or e.category = :category)"
					+ " and (:branchId is null or e.branchId = :branchId)"
					+ " and (:status is null or e.status = :status)")
	Page<ExpenseEntry> search(LocalDate from, LocalDate to, ExpenseCategory category, UUID branchId,
			ExpenseStatus status, Pageable pageable);

	/**
	 * {@code ACTIVE} entries paid from {@code from} to {@code to}, both inclusive; a {@code null} branch takes every
	 * entry, shop-wide ones included. A category without entries is absent.
	 */
	@Query("select new vn.hayi.shop.expense.domain.CategoryTotal(e.category, sum(e.amount)) from ExpenseEntry e"
			+ " where e.status = vn.hayi.shop.expense.domain.ExpenseStatus.ACTIVE"
			+ " and e.paidOn >= :from and e.paidOn <= :to"
			+ " and (:branchId is null or e.branchId = :branchId)"
			+ " group by e.category")
	List<CategoryTotal> totalsByCategory(LocalDate from, LocalDate to, UUID branchId);

}
