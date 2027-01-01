package vn.hayi.shop.expense.application;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.expense.domain.CategoryTotal;
import vn.hayi.shop.expense.domain.ExpenseEntryRepository;
import vn.hayi.shop.payment.api.PaymentCashFlows;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * The month's money in and out (Expense §16B.6): a cash flow, not accounting profit. Months are those of
 * {@code Asia/Ho_Chi_Minh}. With a Branch, only its payments and its own costs count: shop-wide costs are not
 * allocated.
 */
@Service
public class ExpenseSummaryService {

	public record CategoryAmount(String category, long amount) {
	}

	public record Summary(YearMonth month, long cashCollected, long refunded, long income, long expenseTotal,
			List<CategoryAmount> byCategory, long net) {
	}

	private final ExpenseEntryRepository expenses;

	private final PaymentCashFlows cashFlows;

	ExpenseSummaryService(ExpenseEntryRepository expenses, PaymentCashFlows cashFlows) {
		this.expenses = expenses;
		this.cashFlows = cashFlows;
	}

	/** One read transaction: money in and out describe the same moment. */
	@Transactional(readOnly = true)
	public Summary monthly(YearMonth month, UUID branchId) {
		LocalDate first = month.atDay(1);
		PaymentCashFlows.CashFlow cash = this.cashFlows.between(startOf(first), startOf(first.plusMonths(1)), branchId);
		List<CategoryAmount> byCategory = this.expenses.totalsByCategory(first, month.atEndOfMonth(), branchId)
			.stream()
			.sorted(Comparator.comparing(CategoryTotal::category))
			.map(total -> new CategoryAmount(total.category().name(), total.amount()))
			.toList();
		long expenseTotal = byCategory.stream().mapToLong(CategoryAmount::amount).sum();
		long income = cash.collected() - cash.refunded();
		return new Summary(month, cash.collected(), cash.refunded(), income, expenseTotal, byCategory,
				income - expenseTotal);
	}

	private static Instant startOf(LocalDate date) {
		return BranchTime.toInstant(date, LocalTime.MIDNIGHT, BranchTime.DEFAULT_ZONE);
	}

}
