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
 * Refund evidence is linked only through {@code pay_refund.evidence_object_id} (Decision BK7, BE #186): the Orphan
 * File Cleanup removes {@code REFUND_EVIDENCE} that no Refund references, and never one that a Refund holds.
 */
@Component
class RefundEvidenceLinks implements StoredObjectLinks {

	private final JdbcClient jdbc;

	RefundEvidenceLinks(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public StoredObjectInfo.Purpose purpose() {
		return StoredObjectInfo.Purpose.REFUND_EVIDENCE;
	}

	@Override
	public Set<UUID> linked(Collection<UUID> storedObjectIds) {
		if (storedObjectIds.isEmpty()) {
			return Set.of();
		}
		List<byte[]> ids = storedObjectIds.stream().map(UuidBinary::toBytes).toList();
		return new HashSet<>(this.jdbc
			.sql("SELECT DISTINCT evidence_object_id FROM pay_refund WHERE evidence_object_id IN (:ids)")
			.param("ids", ids)
			.query((rs, n) -> UuidBinary.fromBytes(rs.getBytes(1)))
			.list());
	}

}
