package vn.hayi.shop.identity.application;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.stereotype.Service;

import vn.hayi.shop.identity.api.StaffRecipients;
import vn.hayi.shop.identity.infrastructure.ActiveUsers;
import vn.hayi.shop.platform.security.AccessDecision;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.staff.api.StaffAssignments;

/**
 * Staff recipients (Notification §14.4): the users assigned at the Branch today, kept when they are {@code ACTIVE} and
 * {@link AccessService} grants the permission there, so a notice follows exactly the rule a request would.
 */
@Service
class StaffRecipientsService implements StaffRecipients {

	private final StaffAssignments assignments;

	private final ActiveUsers activeUsers;

	private final AccessService access;

	StaffRecipientsService(StaffAssignments assignments, ActiveUsers activeUsers, AccessService access) {
		this.assignments = assignments;
		this.activeUsers = activeUsers;
		this.access = access;
	}

	@Override
	public Set<UUID> withPermissionAt(Permission permission, UUID branchId) {
		return this.activeUsers.of(this.assignments.activeUserIdsAt(branchId))
			.stream()
			.filter(userId -> this.access.evaluate(userId, permission, Optional.of(branchId)) == AccessDecision.GRANTED)
			.collect(Collectors.toUnmodifiableSet());
	}

}
