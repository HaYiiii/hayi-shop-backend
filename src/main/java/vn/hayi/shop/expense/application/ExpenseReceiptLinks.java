package vn.hayi.shop.expense.application;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.storage.api.StoredObjectInfo;
import vn.hayi.shop.storage.api.StoredObjectLinks;

/**
 * A receipt is linked only through {@code exp_expense_entry.receipt_object_id}: the Orphan File Cleanup removes an
 * {@code EXPENSE_RECEIPT} that no entry references, voided ones included, and never one an entry holds (API 06 §1).
 */
@Component
class ExpenseReceiptLinks implements StoredObjectLinks {

	private final JdbcClient jdbc;

	ExpenseReceiptLinks(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public StoredObjectInfo.Purpose purpose() {
		return StoredObjectInfo.Purpose.EXPENSE_RECEIPT;
	}

	@Override
	public Set<UUID> linked(Collection<UUID> storedObjectIds) {
		if (storedObjectIds.isEmpty()) {
			return Set.of();
		}
		List<byte[]> ids = storedObjectIds.stream().map(UuidBinary::toBytes).toList();
		return new HashSet<>(this.jdbc
			.sql("SELECT DISTINCT receipt_object_id FROM exp_expense_entry WHERE receipt_object_id IN (:ids)")
			.param("ids", ids)
			.query((rs, n) -> UuidBinary.fromBytes(rs.getBytes(1)))
			.list());
	}

}
