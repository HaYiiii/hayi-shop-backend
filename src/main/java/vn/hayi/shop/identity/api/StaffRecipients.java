package vn.hayi.shop.identity.api;

import java.util.Set;
import java.util.UUID;

import vn.hayi.shop.platform.security.Permission;

/**
 * The Staff a Branch notice goes to (Notification §14.4): Branch scope + effective Permission + assignment, never a
 * role name. Implemented by the Identity & Access module with the same effective-permission rule as every Backoffice
 * request (Identity §2.7, Decision A), read live (Decision M3).
 */
public interface StaffRecipients {

	/**
	 * The {@code ACTIVE} users with an active staff assignment at {@code branchId} who hold {@code permission} there.
	 * A STORE role counts only with an assignment at that Branch too.
	 */
	Set<UUID> withPermissionAt(Permission permission, UUID branchId);

}
