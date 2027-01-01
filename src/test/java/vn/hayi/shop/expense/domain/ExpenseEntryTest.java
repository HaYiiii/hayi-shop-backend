package vn.hayi.shop.expense.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.patch.Change;

/** What may still change on an expense entry (Expense §16B.4, §16B.8). */
class ExpenseEntryTest {

	static final Instant NOW = Instant.parse("2027-01-05T03:00:00Z");

	static final Instant LATER = NOW.plusSeconds(60);

	@Test
	void anEditRecordsOnlyWhatChanged() {
		ExpenseEntry entry = entry();

		ExpenseEntry.Diff diff = entry.edit(changes(Change.set(2000L), Change.set("Nơi mua")), LATER);

		assertThat(diff.oldValues()).containsOnlyKeys("amount");
		assertThat(diff.newValues()).containsEntry("amount", 2000L);
		assertThat(entry.getUpdatedAt()).isEqualTo(LATER);
	}

	@Test
	void anEditThatChangesNothingLeavesTheEntryAlone() {
		ExpenseEntry entry = entry();

		assertThat(entry.edit(changes(Change.set(1000L), Change.keep()), LATER).isEmpty()).isTrue();
		assertThat(entry.getUpdatedAt()).isEqualTo(NOW);
	}

	@Test
	void anEditedAmountStaysPositive() {
		assertThatThrownBy(() -> entry().edit(changes(Change.set(0L), Change.keep()), LATER))
			.isInstanceOfSatisfying(DomainException.class,
					ex -> assertThat(ex.code()).isEqualTo(ExpenseErrorCode.EXPENSE_AMOUNT_INVALID));
	}

	@Test
	void aVoidedEntryIsFinal() {
		ExpenseEntry entry = entry();
		entry.voidWith("nhập nhầm", UUID.randomUUID(), LATER);

		assertThat(entry.getStatus()).isEqualTo(ExpenseStatus.VOIDED);
		assertThat(entry.getVoidReason()).isEqualTo("nhập nhầm");
		assertThat(entry.getVoidedAt()).isEqualTo(LATER);
		assertThatThrownBy(() -> entry.edit(changes(Change.set(2000L), Change.keep()), LATER))
			.isInstanceOfSatisfying(DomainException.class,
					ex -> assertThat(ex.code()).isEqualTo(ExpenseErrorCode.EXPENSE_VOIDED));
		assertThatThrownBy(() -> entry.voidWith("lần nữa", UUID.randomUUID(), LATER))
			.isInstanceOfSatisfying(DomainException.class,
					ex -> assertThat(ex.code()).isEqualTo(ExpenseErrorCode.EXPENSE_VOIDED));
	}

	private static ExpenseEntry entry() {
		return ExpenseEntry.manual(LocalDate.of(2027, 1, 5), ExpenseCategory.OTHER, 1000, null, "Nơi mua", null,
				null, UUID.randomUUID(), NOW);
	}

	private static ExpenseEntry.Changes changes(Change<Long> amount, Change<String> vendorName) {
		return new ExpenseEntry.Changes(Change.keep(), Change.keep(), amount, Change.keep(), vendorName, Change.keep(),
				Change.keep());
	}

}
