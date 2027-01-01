package vn.hayi.shop.expense.web.backoffice;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.JsonNode;

import vn.hayi.shop.expense.application.ExpenseService;
import vn.hayi.shop.expense.application.ExpenseService.ExpenseView;
import vn.hayi.shop.expense.application.ExpenseSummaryService;
import vn.hayi.shop.platform.idempotency.IdempotentCommands;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.security.ClientInfo;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.platform.security.RequiresPermission;
import vn.hayi.shop.platform.web.InvalidFieldsException;
import vn.hayi.shop.platform.web.MergePatch;
import vn.hayi.shop.platform.web.VersionTags;
import vn.hayi.shop.platform.web.spec.backoffice.api.ExpensesApi;
import vn.hayi.shop.platform.web.spec.backoffice.model.DownloadLinkDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpenseCategoryAmountDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpenseCategoryDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpenseSummaryDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpenseCreateRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpenseDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpensePageDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpenseSourceDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpenseStatusDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ExpenseVoidRequestDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.ProductPagePageDto;
import vn.hayi.shop.shared.patch.Change;
import vn.hayi.shop.shared.time.BranchTime;

/** Backoffice expense endpoints (API 18 §1). The ledger holds wages: store-wide permission only (Decision BP2). */
@RestController
class BackofficeExpenseController implements ExpensesApi {

	private static final String EXPENSES = "/api/backoffice/v1/expenses/";

	private final ExpenseService expenses;

	private final IdempotentCommands idempotent;

	private final HttpServletRequest request;

	private final Clock clock;

	private final ExpenseSummaryService summaries;

	BackofficeExpenseController(ExpenseService expenses, ExpenseSummaryService summaries,
			IdempotentCommands idempotent, HttpServletRequest request, Clock clock) {
		this.summaries = summaries;
		this.expenses = expenses;
		this.idempotent = idempotent;
		this.request = request;
		this.clock = clock;
	}

	@Override
	@RequiresPermission(value = Permission.EXPENSE_VIEW, storeWide = true)
	public ResponseEntity<ExpensePageDto> listExpenses(LocalDate from, LocalDate to, ExpenseCategoryDto category,
			UUID branchId, ExpenseStatusDto status, Integer page, Integer size) {
		requireStorable("from", from);
		requireStorable("to", to);
		ExpenseService.ExpensePage found = this.expenses.list(new ExpenseService.Filter(from, to,
				(category != null) ? category.getValue() : null, branchId,
				(status != null) ? status.getValue() : null), page, size);
		return ResponseEntity.ok(new ExpensePageDto(
				found.items().stream().map(BackofficeExpenseController::toDto).toList(), new ProductPagePageDto(
						found.number(), found.size(), found.totalElements(), found.totalPages())));
	}

	@Override
	@RequiresPermission(value = Permission.EXPENSE_VIEW, storeWide = true)
	public ResponseEntity<ExpenseSummaryDto> getExpenseSummary(String month, UUID branchId) {
		ExpenseSummaryService.Summary summary = this.summaries.monthly(YearMonth.parse(month), branchId);
		return ResponseEntity.ok(new ExpenseSummaryDto(summary.month().toString(), summary.cashCollected(),
				summary.refunded(), summary.income(), summary.expenseTotal(),
				summary.byCategory()
					.stream()
					.map(total -> new ExpenseCategoryAmountDto(ExpenseCategoryDto.fromValue(total.category()),
							total.amount()))
					.toList(),
				summary.net()));
	}

	@Override
	@RequiresPermission(value = Permission.EXPENSE_VIEW, storeWide = true)
	public ResponseEntity<ExpenseDto> getExpense(UUID expenseId) {
		return withETag(this.expenses.get(expenseId));
	}

	@Override
	@RequiresPermission(value = Permission.EXPENSE_MANAGE, storeWide = true)
	public ResponseEntity<ExpenseDto> createExpense(ExpenseCreateRequestDto body, String xCsrfToken,
			String idempotencyKey) {
		ExpenseService.Actor actor = actor();
		ExpenseService.NewExpense input = new ExpenseService.NewExpense(body.getPaidOn(),
				body.getCategory().getValue(), body.getAmount(), body.getBranchId(), body.getVendorName(),
				body.getNote(), body.getReceiptObjectId());
		return this.idempotent.optional("EXPENSE_CREATE", idempotencyKey, body, ExpenseDto.class, () -> {
			requirePaidOn(body.getPaidOn());
			ExpenseView expense = this.expenses.create(input, actor);
			return ResponseEntity.created(URI.create(EXPENSES + expense.expenseId()))
				.eTag(VersionTags.of(expense.version()))
				.body(toDto(expense));
		});
	}

	@Override
	@RequiresPermission(value = Permission.EXPENSE_MANAGE, storeWide = true)
	public ResponseEntity<ExpenseDto> updateExpense(UUID expenseId, JsonNode body, String ifMatch,
			String xCsrfToken) {
		var expected = VersionTags.require(ifMatch);
		return withETag(this.expenses.update(expenseId, toPatch(body), expected, actor()));
	}

	@Override
	@RequiresPermission(value = Permission.EXPENSE_MANAGE, storeWide = true)
	public ResponseEntity<ExpenseDto> voidExpense(UUID expenseId, ExpenseVoidRequestDto body, String ifMatch,
			String xCsrfToken) {
		var expected = VersionTags.require(ifMatch);
		if (body.getReason().isBlank()) {
			throw invalid("reason", "NOT_BLANK");
		}
		return withETag(this.expenses.voidExpense(expenseId, body.getReason(), expected, actor()));
	}

	@Override
	@RequiresPermission(value = Permission.EXPENSE_VIEW, storeWide = true)
	public ResponseEntity<DownloadLinkDto> getExpenseReceipt(UUID expenseId) {
		ExpenseService.ReceiptLink link = this.expenses.receipt(expenseId);
		return ResponseEntity.ok()
			.cacheControl(CacheControl.noStore())
			.body(new DownloadLinkDto(link.url().toString(), utc(link.expiresAt())));
	}

	/** Field limits follow ERD 17 and the {@code ExpensePatch} schema; anything else in the body is refused. */
	private ExpenseService.ExpensePatch toPatch(JsonNode body) {
		MergePatch patch = MergePatch.of(body);
		Change<LocalDate> paidOn = patch.requiredDate("paidOn");
		Change<String> category = patch.requiredEnum("category",
				Arrays.stream(ExpenseCategoryDto.values())
					.map(ExpenseCategoryDto::getValue)
					.collect(Collectors.toSet()));
		Change<Long> amount = patch.requiredLong("amount");
		Change<UUID> branchId = patch.optionalUuid("branchId");
		Change<String> vendorName = patch.optionalText("vendorName", 160);
		Change<String> note = patch.optionalText("note", 500);
		Change<UUID> receiptObjectId = patch.optionalUuid("receiptObjectId");
		patch.validate();
		if (paidOn instanceof Change.Set<LocalDate>(LocalDate date)) {
			requirePaidOn(date);
		}
		return new ExpenseService.ExpensePatch(paidOn, category, amount, branchId, vendorName, note, receiptObjectId);
	}

	private ExpenseService.Actor actor() {
		ClientInfo client = ClientInfo.from(this.request);
		return new ExpenseService.Actor(AuthenticatedSession.require().userId(), client.ipAddress(),
				client.userAgent());
	}

	/** Not after today in Vietnam (Decision BP1). */
	private void requirePaidOn(LocalDate paidOn) {
		requireStorable("paidOn", paidOn);
		if (paidOn.isAfter(BranchTime.localDate(this.clock.instant(), BranchTime.DEFAULT_ZONE))) {
			throw invalid("paidOn", "MUST_NOT_BE_FUTURE");
		}
	}

	/** The range of a MySQL {@code DATE}; ISO dates outside it parse but cannot be stored or compared. */
	private static void requireStorable(String field, LocalDate date) {
		if (date != null && (date.getYear() < 1000 || date.getYear() > 9999)) {
			throw invalid(field, "OUT_OF_RANGE");
		}
	}

	private static InvalidFieldsException invalid(String field, String code) {
		return new InvalidFieldsException(List.of(new InvalidFieldsException.Violation(field, code)));
	}

	private static ResponseEntity<ExpenseDto> withETag(ExpenseView expense) {
		return ResponseEntity.ok().eTag(VersionTags.of(expense.version())).body(toDto(expense));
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
