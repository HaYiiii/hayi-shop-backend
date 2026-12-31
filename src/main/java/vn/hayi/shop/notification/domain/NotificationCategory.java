package vn.hayi.shop.notification.domain;

import java.util.Optional;
import java.util.Set;

/**
 * What a user's preference turns on or off (API 15 §2). A category that carries a mandatory class (§14.5) cannot be
 * turned off; later slices add more categories.
 */
public enum NotificationCategory {

	/** Order progress for the Customer, {@code ACTIVE_ORDER_CRITICAL}. */
	ORDER_UPDATES(true),

	/** Payment deadlines and reviews, {@code FINANCIAL_CRITICAL}. */
	PAYMENT(true),

	/** Periodic summaries for Staff (sold-out digest). */
	DIGEST(false),

	/** Marketing and campaigns. */
	PROMOTION(false);

	/** The priority classes no preference and no quiet hours hold back (§14.5, §14.6). */
	public static final Set<String> MANDATORY_CLASSES = Set.of("SECURITY_CRITICAL", "FINANCIAL_CRITICAL",
			"ACTIVE_ORDER_CRITICAL");

	private final boolean mandatory;

	NotificationCategory(boolean mandatory) {
		this.mandatory = mandatory;
	}

	public boolean mandatory() {
		return this.mandatory;
	}

	/** The category of a notification type, by its name; empty for a type no preference covers. */
	public static Optional<NotificationCategory> of(String type) {
		if (type.startsWith("ORDER_")) {
			return Optional.of(ORDER_UPDATES);
		}
		if (type.startsWith("PAYMENT_")) {
			return Optional.of(PAYMENT);
		}
		if (type.endsWith("_DIGEST")) {
			return Optional.of(DIGEST);
		}
		if (type.startsWith("PROMOTION_") || type.startsWith("CAMPAIGN_")) {
			return Optional.of(PROMOTION);
		}
		return Optional.empty();
	}

	/** Whether a notification of {@code priorityClass} goes out whatever the user's settings say. */
	public static boolean isMandatory(String priorityClass) {
		return MANDATORY_CLASSES.contains(priorityClass);
	}

}
