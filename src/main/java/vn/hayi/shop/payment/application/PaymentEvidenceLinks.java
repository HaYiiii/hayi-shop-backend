package vn.hayi.shop.payment.application;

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
 * Payment evidence is linked only through {@code pay_payment_transaction.evidence_object_id} (Decision BG, BE #160):
 * the Orphan File Cleanup removes {@code PAYMENT_EVIDENCE} that no transaction references (BE #182).
 */
@Component
class PaymentEvidenceLinks implements StoredObjectLinks {

	private final JdbcClient jdbc;

	PaymentEvidenceLinks(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public StoredObjectInfo.Purpose purpose() {
		return StoredObjectInfo.Purpose.PAYMENT_EVIDENCE;
	}

	@Override
	public Set<UUID> linked(Collection<UUID> storedObjectIds) {
		if (storedObjectIds.isEmpty()) {
			return Set.of();
		}
		List<byte[]> ids = storedObjectIds.stream().map(UuidBinary::toBytes).toList();
		return new HashSet<>(this.jdbc
			.sql("SELECT DISTINCT evidence_object_id FROM pay_payment_transaction WHERE evidence_object_id IN (:ids)")
			.param("ids", ids)
			.query((rs, n) -> UuidBinary.fromBytes(rs.getBytes(1)))
			.list());
	}

}
