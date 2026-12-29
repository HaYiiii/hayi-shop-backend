package vn.hayi.shop.customer.api;

import java.util.Optional;
import java.util.UUID;

/**
 * Creates Customer profiles for Identity's registration (Identity §2.11, Customer §3.1): called synchronously in the
 * registration transaction, so there is never a registered Customer without a profile.
 */
public interface CustomerProfiles {

	boolean existsForUser(UUID userId);

	/** The user's profile, for {@code GET /auth/me} (Decision AO2). */
	Optional<Summary> findByUser(UUID userId);

	record Summary(UUID customerId, String displayName, long version) {
	}

	/** A profile by its {@code customerId}, for an order Staff place on behalf (API 04 §3.5). */
	Optional<Summary> findById(UUID customerId);

	/** The {@code userId} behind a Customer, to address a notification to them (Notification §14.4). */
	Optional<UUID> userIdOf(UUID customerId);

	/**
	 * Renames the user's profile at {@code expectedVersion} (API 07 §1, Decision O); the same name keeps the version.
	 * @throws vn.hayi.shop.shared.error.DomainException {@code CUSTOMER_PROFILE_NOT_FOUND},
	 * {@code VERSION_CONFLICT}
	 */
	Summary rename(UUID userId, String displayName, long expectedVersion);

	/**
	 * @return the new {@code customerId}
	 * @throws vn.hayi.shop.shared.error.DomainException {@code CUSTOMER_ALREADY_REGISTERED} when the user already has
	 * a profile
	 */
	UUID create(UUID userId, String displayName);

}
