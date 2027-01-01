package vn.hayi.shop.identity.infrastructure;

import java.util.Collection;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import vn.hayi.shop.platform.persistence.UuidBinary;

/** Which of some users are {@code ACTIVE} (not {@code DISABLED} or {@code CLOSED}), read live. */
@Component
public class ActiveUsers {

	private final JdbcClient jdbc;

	ActiveUsers(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public Set<UUID> of(Collection<UUID> userIds) {
		if (userIds.isEmpty()) {
			return Set.of();
		}
		return this.jdbc.sql("SELECT id FROM iam_user WHERE status = 'ACTIVE' AND id IN (:ids)")
			.param("ids", userIds.stream().map(UuidBinary::toBytes).toList())
			.query((rs, n) -> UuidBinary.fromBytes(rs.getBytes(1)))
			.set();
	}

}
