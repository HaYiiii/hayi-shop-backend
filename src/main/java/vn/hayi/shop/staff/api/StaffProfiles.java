package vn.hayi.shop.staff.api;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** The staff identity of a user (Staff Operations §16.10); read by Identity for {@code GET /auth/me}. */
public interface StaffProfiles {

	/** The StaffProfile's full name, whatever its status; empty for a user without StaffProfile. */
	Optional<String> fullName(UUID userId);

	/** The full names of these users' StaffProfiles in one read; users without one are left out. */
	Map<UUID, String> fullNames(Collection<UUID> userIds);

	/** Whether the user has an {@code ACTIVE} StaffProfile: what persona STAFF needs without a STORE role (§2.5). */
	boolean isActiveStaff(UUID userId);

	/** Whether the user has a StaffProfile, whatever its status (password policy, Decision AS4). */
	boolean exists(UUID userId);

}
