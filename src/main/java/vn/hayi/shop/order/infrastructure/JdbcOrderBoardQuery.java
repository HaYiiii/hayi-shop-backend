package vn.hayi.shop.order.infrastructure;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import vn.hayi.shop.order.domain.OrderBoardQuery;
import vn.hayi.shop.order.domain.OrderStatus;
import vn.hayi.shop.platform.persistence.UuidBinary;

/**
 * The Order Board's ids and total (API 04 §3.1) as two plain SQL reads of {@code ord_order}, whatever the page size;
 * {@code ix_ord_order__branch_date_slot} and {@code ix_ord_order__branch_status_requested} serve the filters.
 */
@Repository
class JdbcOrderBoardQuery implements OrderBoardQuery {

	private static final String LIFECYCLE = "FIELD(status, 'PENDING', 'CONFIRMED', 'PREPARING', 'READY', 'DELIVERING',"
			+ " 'COMPLETED', 'CANCELLED')";

	private static final String BY_SLOT = "requested_date, slot_start_time, placed_at, id";

	private final JdbcClient jdbc;

	JdbcOrderBoardQuery(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public Page find(Filter filter, View view, int page, int size) {
		if (filter.orderIds() != null && filter.orderIds().isEmpty()) {
			return new Page(List.of(), 0);
		}
		Map<String, Object> params = new LinkedHashMap<>();
		String where = where(filter, params);
		long total = this.jdbc.sql("SELECT COUNT(*) FROM ord_order WHERE " + where)
			.params(params)
			.query(Long.class)
			.single();
		if (total == 0) {
			return new Page(List.of(), 0);
		}
		String order = (view == View.STATUS) ? LIFECYCLE + ", " + BY_SLOT : BY_SLOT;
		params.put("limit", size);
		params.put("offset", (long) page * size);
		List<byte[]> ids = this.jdbc
			.sql("SELECT id FROM ord_order WHERE " + where + " ORDER BY " + order + " LIMIT :limit OFFSET :offset")
			.params(params)
			.query(byte[].class)
			.list();
		return new Page(ids.stream().map(UuidBinary::fromBytes).toList(), total);
	}

	private static String where(Filter filter, Map<String, Object> params) {
		List<String> clauses = new ArrayList<>();
		clauses.add("branch_id = :branchId");
		params.put("branchId", UuidBinary.toBytes(filter.branchId()));
		if (filter.statuses() != null && !filter.statuses().isEmpty()) {
			clauses.add("status IN (:statuses)");
			params.put("statuses", filter.statuses().stream().map(OrderStatus::name).toList());
		}
		if (filter.requestedDate() != null) {
			clauses.add("requested_date = :requestedDate");
			params.put("requestedDate", filter.requestedDate());
		}
		if (filter.slotStart() != null) {
			// Wall-clock TIME, compared as text so no time zone shifts it.
			clauses.add("slot_start_time = CAST(:slotStart AS TIME)");
			params.put("slotStart", filter.slotStart().toString());
		}
		if (filter.orderIds() != null) {
			clauses.add("id IN (:orderIds)");
			params.put("orderIds", filter.orderIds().stream().map(UuidBinary::toBytes).toList());
		}
		if (filter.phoneSuffix() != null) {
			clauses.add("recipient_phone LIKE :phoneSuffix");
			params.put("phoneSuffix", "%" + filter.phoneSuffix());
		}
		if (filter.codePrefix() != null) {
			clauses.add("order_code LIKE :codePrefix");
			params.put("codePrefix", filter.codePrefix() + "%");
		}
		if (filter.code() != null) {
			clauses.add("order_code = :code");
			params.put("code", filter.code());
		}
		return String.join(" AND ", clauses);
	}

}
