package vn.hayi.shop.expense.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import org.hibernate.annotations.JdbcType;
import org.hibernate.type.descriptor.jdbc.LocalDateJdbcType;

import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.shared.patch.Change;

/** Money the shop paid once (Expense §16B.2). Never deleted; a wrong entry is voided (§16B.4). */
@Entity
@Table(name = "exp_expense_entry")
public class ExpenseEntry {

	@Id
	private UUID id;

	/** {@code null}: a cost of the whole shop, not of one Branch. */
	private UUID branchId;

	/** A calendar date in {@code Asia/Ho_Chi_Minh}: bound as is, never shifted by {@code hibernate.jdbc.time_zone}. */
	@JdbcType(LocalDateJdbcType.class)
	private LocalDate paidOn;

	@Enumerated(EnumType.STRING)
	private ExpenseCategory category;

	private long amount;

	private String vendorName;

	private String note;

	private UUID receiptObjectId;

	@Enumerated(EnumType.STRING)
	private ExpenseSource source;

	private UUID sourceId;

	@Enumerated(EnumType.STRING)
	private ExpenseStatus status;

	private String voidReason;

	private UUID voidedByUserId;

	private Instant voidedAt;

	@Column(updatable = false)
	private UUID createdByUserId;

	@Column(updatable = false)
	private Instant createdAt;

	private Instant updatedAt;

	@Version
	private long version;

	protected ExpenseEntry() {
	}

	/**
	 * An entry typed in by an Owner or Admin. That {@code paidOn} is not in the future is checked by the caller, which
	 * knows today (Decision BP1).
	 * @throws DomainException {@code EXPENSE_AMOUNT_INVALID}
	 */
	public static ExpenseEntry manual(LocalDate paidOn, ExpenseCategory category, long amount, UUID branchId,
			String vendorName, String note, UUID receiptObjectId, UUID createdByUserId, Instant now) {
		requirePositive(amount);
		ExpenseEntry entry = new ExpenseEntry();
		entry.id = UuidV7.generate();
		entry.paidOn = paidOn;
		entry.category = category;
		entry.amount = amount;
		entry.branchId = branchId;
		entry.vendorName = blankToNull(vendorName);
		entry.note = blankToNull(note);
		entry.receiptObjectId = receiptObjectId;
		entry.source = ExpenseSource.MANUAL;
		entry.status = ExpenseStatus.ACTIVE;
		entry.createdByUserId = createdByUserId;
		entry.createdAt = now;
		entry.updatedAt = now;
		return entry;
	}

	/** The fields of an edit; what is kept is left as it is. */
	public record Changes(Change<LocalDate> paidOn, Change<ExpenseCategory> category, Change<Long> amount,
			Change<UUID> branchId, Change<String> vendorName, Change<String> note, Change<UUID> receiptObjectId) {
	}

	/** The fields an edit actually changed, by their API name — what Audit records. */
	public record Diff(Map<String, Object> oldValues, Map<String, Object> newValues) {

		public boolean isEmpty() {
			return this.oldValues.isEmpty();
		}

		private <T> T track(String field, T current, T next) {
			if (!Objects.equals(current, next)) {
				this.oldValues.put(field, asText(current));
				this.newValues.put(field, asText(next));
			}
			return next;
		}

		private static Object asText(Object value) {
			return (value instanceof LocalDate || value instanceof Enum<?>) ? value.toString() : value;
		}

	}

	/**
	 * Only a {@code MANUAL}, {@code ACTIVE} entry is edited (§16B.4, §16B.5). As at creation, that a new
	 * {@code paidOn} is not in the future is checked by the caller.
	 * @throws DomainException {@code EXPENSE_VOIDED}, {@code EXPENSE_NOT_EDITABLE} or
	 * {@code EXPENSE_AMOUNT_INVALID}
	 */
	public Diff edit(Changes changes, Instant now) {
		requireActive();
		if (this.source != ExpenseSource.MANUAL) {
			throw new DomainException(ExpenseErrorCode.EXPENSE_NOT_EDITABLE,
					"Expense " + this.id + " was created from " + this.source);
		}
		long newAmount = changes.amount().applyTo(this.amount);
		requirePositive(newAmount);
		Diff diff = new Diff(new LinkedHashMap<>(), new LinkedHashMap<>());
		this.paidOn = diff.track("paidOn", this.paidOn, changes.paidOn().applyTo(this.paidOn));
		this.category = diff.track("category", this.category, changes.category().applyTo(this.category));
		this.amount = diff.track("amount", this.amount, newAmount);
		this.branchId = diff.track("branchId", this.branchId, changes.branchId().applyTo(this.branchId));
		this.vendorName = diff.track("vendorName", this.vendorName,
				blankToNull(changes.vendorName().applyTo(this.vendorName)));
		this.note = diff.track("note", this.note, blankToNull(changes.note().applyTo(this.note)));
		this.receiptObjectId = diff.track("receiptObjectId", this.receiptObjectId,
				changes.receiptObjectId().applyTo(this.receiptObjectId));
		if (!diff.isEmpty()) {
			this.updatedAt = now;
		}
		return diff;
	}

	/**
	 * Takes the entry out of the totals for good; any source may be voided (§16B.4, §16B.5). The caller requires a
	 * reason.
	 * @throws DomainException {@code EXPENSE_VOIDED}
	 */
	public void voidWith(String reason, UUID voidedByUserId, Instant now) {
		requireActive();
		this.status = ExpenseStatus.VOIDED;
		this.voidReason = reason.strip();
		this.voidedByUserId = voidedByUserId;
		this.voidedAt = now;
		this.updatedAt = now;
	}

	private void requireActive() {
		if (this.status == ExpenseStatus.VOIDED) {
			throw new DomainException(ExpenseErrorCode.EXPENSE_VOIDED, "Expense " + this.id + " is voided");
		}
	}

	private static void requirePositive(long amount) {
		if (amount <= 0) {
			throw new DomainException(ExpenseErrorCode.EXPENSE_AMOUNT_INVALID, "Amount " + amount + " is not positive");
		}
	}

	private static String blankToNull(String text) {
		return (text == null || text.isBlank()) ? null : text.strip();
	}

	public UUID getId() {
		return this.id;
	}

	public UUID getBranchId() {
		return this.branchId;
	}

	public LocalDate getPaidOn() {
		return this.paidOn;
	}

	public ExpenseCategory getCategory() {
		return this.category;
	}

	public long getAmount() {
		return this.amount;
	}

	public String getVendorName() {
		return this.vendorName;
	}

	public String getNote() {
		return this.note;
	}

	public UUID getReceiptObjectId() {
		return this.receiptObjectId;
	}

	public ExpenseSource getSource() {
		return this.source;
	}

	public ExpenseStatus getStatus() {
		return this.status;
	}

	public String getVoidReason() {
		return this.voidReason;
	}

	public Instant getVoidedAt() {
		return this.voidedAt;
	}

	public Instant getCreatedAt() {
		return this.createdAt;
	}

	public Instant getUpdatedAt() {
		return this.updatedAt;
	}

	public long getVersion() {
		return this.version;
	}

}
