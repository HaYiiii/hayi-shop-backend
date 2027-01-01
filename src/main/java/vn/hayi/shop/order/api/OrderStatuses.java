package vn.hayi.shop.order.api;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Optional;
import java.util.UUID;

/**
 * The current status of an Order, for a module that acts later on an Order event and must not act on a stale one
 * (Notification §14.9: suppress stale notifications), and its pickup time for the Customer's notices.
 */
public interface OrderStatuses {

	/** The status name ({@code READY}, {@code COMPLETED} …); empty for an unknown Order. */
	Optional<String> statusOf(UUID orderId);

	/** The start of the claimed pickup slot, Branch local time; empty for an unknown Order or one without a slot. */
	Optional<LocalTime> pickupTimeOf(UUID orderId);

	/** The day the Order is for ({@code requestedDate}, Branch local date); empty for an unknown Order. */
	Optional<LocalDate> requestedDateOf(UUID orderId);

	/** The Order's code ({@code HY251012K7Q2M}), for a notice about it; empty for an unknown Order. */
	Optional<String> codeOf(UUID orderId);

}
