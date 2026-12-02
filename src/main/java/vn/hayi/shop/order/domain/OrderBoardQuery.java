package vn.hayi.shop.order.domain;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Which Orders of a Branch the Order Board shows, in which order (API 04 §3.1 "Quy tắc Board (BE #137)"): only ids and
 * the total, from the Order's own table; the Orders are loaded by id afterwards.
 */
public interface OrderBoardQuery {

	enum View {

		/** By {@code requestedDate}, {@code slotStart}, {@code placedAt} (Staff Ops §16.3, the default). */
		SLOT,
		/** By lifecycle order, then as {@link #SLOT}. */
		STATUS

	}

	/**
	 * Filters combined with AND; {@code null} or empty = no filter.
	 * @param orderIds only these Orders (the Payment's answer to {@code paymentState}); {@code null} = no filter, empty
	 * = nothing matches
	 * @param phoneSuffix the last 4 digits of the recipient phone
	 * @param codePrefix an {@code orderCode} prefix, upper case
	 * @param code an exact {@code orderCode}, upper case
	 */
	record Filter(UUID branchId, Set<OrderStatus> statuses, LocalDate requestedDate, LocalTime slotStart,
			Set<UUID> orderIds, String phoneSuffix, String codePrefix, String code) {
	}

	record Page(List<UUID> orderIds, long total) {
	}

	Page find(Filter filter, View view, int page, int size);

}
