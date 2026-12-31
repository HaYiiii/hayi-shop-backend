package vn.hayi.shop.order.api;

import java.util.Optional;
import java.util.UUID;

/**
 * The current status of an Order, for a module that acts later on an Order event and must not act on a stale one
 * (Notification §14.9: suppress stale notifications).
 */
public interface OrderStatuses {

	/** The status name ({@code READY}, {@code COMPLETED} …); empty for an unknown Order. */
	Optional<String> statusOf(UUID orderId);

}
