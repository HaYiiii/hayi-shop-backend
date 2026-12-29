package vn.hayi.shop.staff.infrastructure;

import static vn.hayi.shop.platform.persistence.UuidBinary.toBytes;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.staff.api.StaffProfiles;

@Component
class JdbcStaffProfiles implements StaffProfiles {

	private final JdbcClient jdbc;

	JdbcStaffProfiles(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public Optional<String> fullName(UUID userId) {
		return this.jdbc.sql("SELECT full_name FROM stf_staff_profile WHERE user_id = ?")
			.param(toBytes(userId))
			.query(String.class)
			.optional();
	}

	@Override
	public Map<UUID, String> fullNames(Collection<UUID> userIds) {
		Map<UUID, String> names = new HashMap<>();
		if (userIds.isEmpty()) {
			return names;
		}
		this.jdbc.sql("SELECT user_id, full_name FROM stf_staff_profile WHERE user_id IN (:userIds)")
			.param("userIds", userIds.stream().distinct().map(UuidBinary::toBytes).toList())
			.query((rs, n) -> names.put(UuidBinary.fromBytes(rs.getBytes("user_id")), rs.getString("full_name")))
			.list();
		return names;
	}

	@Override
	public boolean exists(UUID userId) {
		return fullName(userId).isPresent();
	}

	@Override
	public boolean isActiveStaff(UUID userId) {
		return this.jdbc.sql("SELECT COUNT(*) FROM stf_staff_profile WHERE user_id = ? AND status = 'ACTIVE'")
			.param(toBytes(userId))
			.query(Integer.class)
			.single() > 0;
	}

}
