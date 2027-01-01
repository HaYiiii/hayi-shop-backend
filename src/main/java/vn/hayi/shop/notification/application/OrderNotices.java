package vn.hayi.shop.notification.application;

import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.stereotype.Component;

import vn.hayi.shop.branch.api.BranchDirectory;
import vn.hayi.shop.customer.api.CustomerProfiles;
import vn.hayi.shop.notification.application.NotificationWriter.NewNotification;
import vn.hayi.shop.order.api.OrderStatuses;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;
import vn.hayi.shop.shared.actor.Persona;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * What the Customer order notices share (BE #226, #227): the Order's current status (to suppress a stale notice,
 * §14.9), the Customer's user, the Branch name and one notification per Order + type + user (dedup
 * {@code <TYPE>|ORDER|<orderId>|<userId>}), {@code ACTIVE_ORDER_CRITICAL} (§14.5), opening the Order.
 */
@Component
class OrderNotices {

	private final NotificationWriter writer;

	private final CustomerProfiles customers;

	private final BranchDirectory branches;

	private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

	private static final DateTimeFormatter DD_MM = DateTimeFormatter.ofPattern("dd/MM");

	private final OrderStatuses orders;

	private final Clock clock;

	OrderNotices(NotificationWriter writer, CustomerProfiles customers, BranchDirectory branches,
			OrderStatuses orders, Clock clock) {
		this.writer = writer;
		this.customers = customers;
		this.branches = branches;
		this.orders = orders;
		this.clock = clock;
	}

	/**
	 * The pickup slot's start as {@code HH:mm} in the Branch's time, plus {@code ngày dd/MM} when the Order is for
	 * another day than today in {@code Asia/Ho_Chi_Minh} (Decision BQ2); "sớm nhất có thể" without a slot.
	 */
	String pickupTime(UUID orderId) {
		String time = this.orders.pickupTimeOf(orderId).map(slot -> slot.format(HH_MM)).orElse(null);
		if (time == null) {
			return "sớm nhất có thể";
		}
		LocalDate today = LocalDate.ofInstant(this.clock.instant(), BranchTime.DEFAULT_ZONE);
		return this.orders.requestedDateOf(orderId)
			.filter(day -> !day.equals(today))
			.map(day -> time + " ngày " + day.format(DD_MM))
			.orElse(time);
	}

	/** Whether the Order is now in one of {@code statuses}; an unknown Order is in none. */
	boolean isNow(UUID orderId, String... statuses) {
		return this.orders.statusOf(orderId).map(status -> List.of(statuses).contains(status)).orElse(false);
	}

	/**
	 * Tells the Order's Customer; nothing when the Customer has no user.
	 * @param values template values besides {@code orderCode} and {@code branchName}
	 */
	void tell(String type, UUID orderId, String orderCode, UUID customerId, UUID branchId, Map<String, String> values) {
		UUID userId = this.customers.userIdOf(customerId).orElse(null);
		if (userId == null) {
			return; // no Customer to tell
		}
		String branchName = this.branches.labels(List.of(branchId))
			.values()
			.stream()
			.findFirst()
			.map(BranchDirectory.BranchLabel::name)
			.orElse("");
		Map<String, String> all = new HashMap<>(values);
		all.put("orderCode", orderCode);
		all.put("branchName", branchName);
		this.writer.notify(new NewNotification(type, "ACTIVE_ORDER_CRITICAL", userId, Persona.CUSTOMER,
				Channel.customer(customerId), branchId, "ORDER", orderId, type + "|ORDER|" + orderId + "|" + userId,
				Map.copyOf(all), "/orders/" + orderId));
	}

}
