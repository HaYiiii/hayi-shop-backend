package vn.hayi.shop.expense.application;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.audit.api.AuditEntry;
import vn.hayi.shop.audit.api.AuditRecorder;
import vn.hayi.shop.audit.api.AuditSource;
import vn.hayi.shop.branch.api.BranchDirectory;
import vn.hayi.shop.expense.domain.ExpenseCategory;
import vn.hayi.shop.expense.domain.ExpenseEntry;
import vn.hayi.shop.expense.domain.ExpenseEntryRepository;
import vn.hayi.shop.expense.domain.ExpenseErrorCode;
import vn.hayi.shop.expense.domain.ExpenseStatus;
import vn.hayi.shop.shared.actor.ActorContext;
import vn.hayi.shop.shared.concurrency.ExpectedVersion;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.patch.Change;
import vn.hayi.shop.storage.api.StoredObjectInfo;
import vn.hayi.shop.storage.api.StoredObjects;

/** Records and reads the shop's expenses (Expense §16B, API 18 §1); a change is audited in the same transaction. */
@Service
public class ExpenseService {

	private final ExpenseEntryRepository expenses;

	private final BranchDirectory branches;

	private final AuditRecorder audit;

	private final Clock clock;

	private final StoredObjects storedObjects;

	ExpenseService(ExpenseEntryRepository expenses, BranchDirectory branches, AuditRecorder audit, Clock clock,
			StoredObjects storedObjects) {
		this.storedObjects = storedObjects;
		this.expenses = expenses;
		this.branches = branches;
		this.audit = audit;
		this.clock = clock;
	}

	/** Who is asking, for the audit record. */
	public record Actor(UUID userId, String ipAddress, String userAgent) {
	}

	/** A manual entry as typed in; {@code category} is one of {@link ExpenseCategory}. */
	public record NewExpense(LocalDate paidOn, String category, long amount, UUID branchId, String vendorName,
			String note, UUID receiptObjectId) {
	}

	/** The fields of an edit; an entry keeps what was not sent. */
	public record ExpensePatch(Change<LocalDate> paidOn, Change<String> category, Change<Long> amount,
			Change<UUID> branchId, Change<String> vendorName, Change<String> note, Change<UUID> receiptObjectId) {
	}

	public record ReceiptLink(URI url, Instant expiresAt) {
	}

	/** A {@code null} field does not restrict; {@code from} and {@code to} are inclusive. */
	public record Filter(LocalDate from, LocalDate to, String category, UUID branchId, String status) {
	}

	public record ExpenseView(UUID expenseId, UUID branchId, LocalDate paidOn, String category, long amount,
			String vendorName, String note, UUID receiptObjectId, String source, String status, String voidReason,
			Instant voidedAt, Instant createdAt, Instant updatedAt, long version) {
	}

	public record ExpensePage(List<ExpenseView> items, int number, int size, long totalElements, int totalPages) {
	}

	@Transactional
	public ExpenseView create(NewExpense request, Actor actor) {
		Instant now = this.clock.instant();
		if (request.branchId() != null) {
			this.branches.requireExists(request.branchId());
		}
		if (request.receiptObjectId() != null) {
			requireUsableReceipt(request.receiptObjectId());
		}
		ExpenseEntry entry = this.expenses.saveAndFlush(ExpenseEntry.manual(request.paidOn(),
				ExpenseCategory.valueOf(request.category()), request.amount(), request.branchId(),
				request.vendorName(), request.note(), request.receiptObjectId(), actor.userId(), now));
		record(actor, "EXPENSE_CREATE", entry, null, values(entry), null);
		return view(entry);
	}

	/**
	 * Changes the fields sent of a {@code MANUAL}, {@code ACTIVE} entry (§16B.4). An edit that changes nothing keeps
	 * the version and is not audited.
	 */
	@Transactional
	public ExpenseView update(UUID expenseId, ExpensePatch patch, ExpectedVersion expected, Actor actor) {
		ExpenseEntry entry = find(expenseId);
		expected.verify(entry.getVersion());
		UUID branchId = patch.branchId().applyTo(entry.getBranchId());
		if (branchId != null && !branchId.equals(entry.getBranchId())) {
			this.branches.requireExists(branchId);
		}
		// Only a newly sent receipt is checked: the stored one must not block an edit of the other fields.
		UUID receiptObjectId = patch.receiptObjectId().applyTo(entry.getReceiptObjectId());
		if (receiptObjectId != null && !receiptObjectId.equals(entry.getReceiptObjectId())) {
			requireUsableReceipt(receiptObjectId);
		}
		ExpenseEntry.Diff diff = entry.edit(new ExpenseEntry.Changes(patch.paidOn(),
				patch.category().map(ExpenseCategory::valueOf), patch.amount(), patch.branchId(), patch.vendorName(),
				patch.note(), patch.receiptObjectId()), this.clock.instant());
		if (diff.isEmpty()) {
			return view(entry);
		}
		this.expenses.saveAndFlush(entry);
		record(actor, "EXPENSE_UPDATE", entry, diff.oldValues(), diff.newValues(), null);
		return view(entry);
	}

	/** {@code ACTIVE → VOIDED}, the only way to take an entry out of the totals; nothing is deleted (§16B.4). */
	@Transactional
	public ExpenseView voidExpense(UUID expenseId, String reason, ExpectedVersion expected, Actor actor) {
		ExpenseEntry entry = find(expenseId);
		expected.verify(entry.getVersion());
		Map<String, Object> before = Map.of("status", entry.getStatus().name());
		entry.voidWith(reason, actor.userId(), this.clock.instant());
		this.expenses.saveAndFlush(entry);
		record(actor, "EXPENSE_VOID", entry, before, Map.of("status", entry.getStatus().name()),
				entry.getVoidReason());
		return view(entry);
	}

	@Transactional(readOnly = true)
	public ExpenseView get(UUID expenseId) {
		return view(find(expenseId));
	}

	private ExpenseEntry find(UUID expenseId) {
		return this.expenses.findById(expenseId)
			.orElseThrow(() -> new DomainException(ExpenseErrorCode.EXPENSE_NOT_FOUND, "No expense " + expenseId));
	}

	/** A signed link to the receipt, valid at most 5 minutes (API 06 §2). */
	@Transactional(readOnly = true)
	public ReceiptLink receipt(UUID expenseId) {
		UUID receiptObjectId = find(expenseId).getReceiptObjectId();
		if (receiptObjectId == null) {
			throw new DomainException(ExpenseErrorCode.EXPENSE_RECEIPT_NOT_FOUND, "No receipt on " + expenseId);
		}
		return this.storedObjects.downloadLink(receiptObjectId)
			.map(link -> new ReceiptLink(link.url(), link.expiresAt()))
			.orElseThrow(() -> unknownReceipt(receiptObjectId));
	}

	/**
	 * An {@code ACTIVE} {@code EXPENSE_RECEIPT}, under a shared lock until the link commits, so the cleanup of
	 * unreferenced receipts cannot remove it in between.
	 */
	private void requireUsableReceipt(UUID receiptObjectId) {
		boolean usable = this.storedObjects.findForUse(receiptObjectId)
			.filter(info -> info.purpose() == StoredObjectInfo.Purpose.EXPENSE_RECEIPT)
			.filter(StoredObjectInfo::isActive)
			.isPresent();
		if (!usable) {
			throw unknownReceipt(receiptObjectId);
		}
	}

	private static DomainException unknownReceipt(UUID receiptObjectId) {
		return new DomainException(ExpenseErrorCode.EXPENSE_RECEIPT_NOT_FOUND, "Unknown receipt " + receiptObjectId);
	}

	private void record(Actor actor, String action, ExpenseEntry entry, Map<String, ?> before, Map<String, ?> after,
			String reason) {
		this.audit.record(AuditEntry
			.of(ActorContext.staff(actor.userId(), null), AuditSource.BACKOFFICE_WEB, action, "EXPENSE_ENTRY",
					entry.getId())
			.withBranch(entry.getBranchId())
			.withOldValue(before)
			.withNewValue(after)
			.withReason(reason)
			.withClient(actor.ipAddress(), actor.userAgent()));
	}

	@Transactional(readOnly = true)
	public ExpensePage list(Filter filter, int page, int size) {
		Page<ExpenseEntry> found = this.expenses.search(filter.from(), filter.to(),
				(filter.category() != null) ? ExpenseCategory.valueOf(filter.category()) : null, filter.branchId(),
				(filter.status() != null) ? ExpenseStatus.valueOf(filter.status()) : null, PageRequest.of(page, size));
		return new ExpensePage(found.getContent().stream().map(ExpenseService::view).toList(), found.getNumber(),
				found.getSize(), found.getTotalElements(), found.getTotalPages());
	}

	private static Map<String, Object> values(ExpenseEntry entry) {
		Map<String, Object> values = new LinkedHashMap<>();
		values.put("paidOn", entry.getPaidOn().toString());
		values.put("category", entry.getCategory().name());
		values.put("amount", entry.getAmount());
		values.put("branchId", entry.getBranchId());
		values.put("vendorName", entry.getVendorName());
		values.put("note", entry.getNote());
		values.put("receiptObjectId", entry.getReceiptObjectId());
		return values;
	}

	private static ExpenseView view(ExpenseEntry entry) {
		return new ExpenseView(entry.getId(), entry.getBranchId(), entry.getPaidOn(), entry.getCategory().name(),
				entry.getAmount(), entry.getVendorName(), entry.getNote(), entry.getReceiptObjectId(),
				entry.getSource().name(), entry.getStatus().name(), entry.getVoidReason(), entry.getVoidedAt(),
				entry.getCreatedAt(), entry.getUpdatedAt(), entry.getVersion());
	}

}
