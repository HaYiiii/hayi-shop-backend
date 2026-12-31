package vn.hayi.shop.expense.domain;

import vn.hayi.shop.shared.error.ErrorCode;
import vn.hayi.shop.shared.error.ErrorKind;

/** Error codes of the Expense context (API 18 §3). */
public enum ExpenseErrorCode implements ErrorCode {

	EXPENSE_NOT_FOUND(ErrorKind.NOT_FOUND),
	EXPENSE_AMOUNT_INVALID(ErrorKind.BUSINESS_RULE),
	EXPENSE_RECEIPT_NOT_FOUND(ErrorKind.NOT_FOUND);

	private final ErrorKind kind;

	ExpenseErrorCode(ErrorKind kind) {
		this.kind = kind;
	}

	@Override
	public ErrorKind kind() {
		return this.kind;
	}

}
