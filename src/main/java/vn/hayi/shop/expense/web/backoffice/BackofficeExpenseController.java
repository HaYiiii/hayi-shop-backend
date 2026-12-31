package vn.hayi.shop.expense.web.backoffice;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.expense.application.ExpenseService;
import vn.hayi.shop.expense.application.ExpenseService.ExpenseView;
import vn.hayi.shop.platform.idempotency.IdempotentCommands;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.security.ClientInfo;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.platform.security.RequiresPermission;
import vn.hayi.shop.platform.web.InvalidFieldsException;
import vn.hayi.shop.platform.web.VersionTags;
import vn.hayi.shop.platform.web.spec.backoffice.api.ExpensesApi;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpenseCategoryDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpenseCreateRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpenseDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpensePageDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpenseSourceDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpenseStatusDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ProductPagePageDto;
import vn.hayi.shop.shared.time.BranchTime;

/** Backoffice expense endpoints (API 18 §1). The ledger holds wages: store-wide permission only (Decision BP2). */
@RestController
class BackofficeExpenseController implements ExpensesApi {

	private static final String EXPENSES = "/api/backoffice/v1/expenses/";

	private final ExpenseService expenses;

	private final IdempotentCommands idempotent;

	private final HttpServletRequest request;

	private final Clock clock;

	BackofficeExpenseController(ExpenseService expenses, IdempotentCommands idempotent, HttpServletRequest request,
			Clock clock) {
		this.expenses = expenses;
		this.idempotent = idempotent;
		this.request = request;
		this.clock = clock;
	}

	@Override
	@RequiresPermission(value = Permission.EXPENSE_VIEW, storeWide = true)
	public ResponseEntity<ExpensePageDto> listExpenses(LocalDate from, LocalDate to, ExpenseCategoryDto category,
			UUID branchId, ExpenseStatusDto status, Integer page, Integer size) {
		ExpenseService.ExpensePage found = this.expenses.list(new ExpenseService.Filter(from, to,
				(category != null) ? category.getValue() : null, branchId,
				(status != null) ? status.getValue() : null), page, size);
		return ResponseEntity.ok(new ExpensePageDto(
				found.items().stream().map(BackofficeExpenseController::toDto).toList(), new ProductPagePageDto(
						found.number(), found.size(), found.totalElements(), found.totalPages())));
	}

	@Override
	@RequiresPermission(value = Permission.EXPENSE_VIEW, storeWide = true)
	public ResponseEntity<ExpenseDto> getExpense(UUID expenseId) {
		ExpenseView expense = this.expenses.get(expenseId);
		return ResponseEntity.ok().eTag(VersionTags.of(expense.version())).body(toDto(expense));
	}

	@Override
	@RequiresPermission(value = Permission.EXPENSE_MANAGE, storeWide = true)
	public ResponseEntity<ExpenseDto> createExpense(ExpenseCreateRequestDto body, String xCsrfToken,
			String idempotencyKey) {
		ClientInfo client = ClientInfo.from(this.request);
		ExpenseService.Actor actor = new ExpenseService.Actor(AuthenticatedSession.require().userId(),
				client.ipAddress(), client.userAgent());
		ExpenseService.NewExpense input = new ExpenseService.NewExpense(body.getPaidOn(),
				body.getCategory().getValue(), body.getAmount(), body.getBranchId(), body.getVendorName(),
				body.getNote(), body.getReceiptObjectId());
		return this.idempotent.optional("EXPENSE_CREATE", idempotencyKey, body, ExpenseDto.class, () -> {
			requireNotFuture(body.getPaidOn());
			ExpenseView expense = this.expenses.create(input, actor);
			return ResponseEntity.created(URI.create(EXPENSES + expense.expenseId()))
				.eTag(VersionTags.of(expense.version()))
				.body(toDto(expense));
		});
	}

	/** Today is the date in Vietnam (Decision BP1). */
	private void requireNotFuture(LocalDate paidOn) {
		if (paidOn.isAfter(BranchTime.localDate(this.clock.instant(), BranchTime.DEFAULT_ZONE))) {
			throw new InvalidFieldsException(
					List.of(new InvalidFieldsException.Violation("paidOn", "MUST_NOT_BE_FUTURE")));
		}
	}

	private static ExpenseDto toDto(ExpenseView expense) {
		return new ExpenseDto(expense.expenseId(), expense.paidOn(),
				ExpenseCategoryDto.fromValue(expense.category()), expense.amount(), expense.branchId(),
				expense.vendorName(), expense.note(), expense.receiptObjectId(),
				ExpenseSourceDto.fromValue(expense.source()), ExpenseStatusDto.fromValue(expense.status()),
				expense.voidReason(), utc(expense.voidedAt()), utc(expense.createdAt()), utc(expense.updatedAt()),
				expense.version());
	}

	private static OffsetDateTime utc(Instant instant) {
		return (instant != null) ? instant.atOffset(ZoneOffset.UTC) : null;
	}

}
