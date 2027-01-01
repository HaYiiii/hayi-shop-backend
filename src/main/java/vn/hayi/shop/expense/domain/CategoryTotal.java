package vn.hayi.shop.expense.domain;

/** What one category cost in a period. */
public record CategoryTotal(ExpenseCategory category, long amount) {
}
