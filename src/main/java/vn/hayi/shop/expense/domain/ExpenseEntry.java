package vn.hayi.shop.expense.domain;

import java.time.Instant;
import java.time.LocalDate;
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
			String vendorName, String note, UUID createdByUserId, Instant now) {
		if (amount <= 0) {
			throw new DomainException(ExpenseErrorCode.EXPENSE_AMOUNT_INVALID, "Amount " + amount + " is not positive");
		}
		ExpenseEntry entry = new ExpenseEntry();
		entry.id = UuidV7.generate();
		entry.paidOn = paidOn;
		entry.category = category;
		entry.amount = amount;
		entry.branchId = branchId;
		entry.vendorName = blankToNull(vendorName);
		entry.note = blankToNull(note);
		entry.source = ExpenseSource.MANUAL;
		entry.status = ExpenseStatus.ACTIVE;
		entry.createdByUserId = createdByUserId;
		entry.createdAt = now;
		entry.updatedAt = now;
		return entry;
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
