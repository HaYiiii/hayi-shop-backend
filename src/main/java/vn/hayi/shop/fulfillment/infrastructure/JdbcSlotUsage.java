package vn.hayi.shop.fulfillment.infrastructure;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import vn.hayi.shop.fulfillment.domain.ClaimedSlot;
import vn.hayi.shop.fulfillment.domain.FulfillmentType;
import vn.hayi.shop.fulfillment.domain.SlotKey;
import vn.hayi.shop.fulfillment.domain.SlotUsage;
import vn.hayi.shop.fulfillment.domain.TimeWindow;
import vn.hayi.shop.fulfillment.domain.UsedCapacity;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Reads {@code ful_slot_capacity} with plain SQL, as counters are (SOURCE-STRUCTURE §2.6). Times are read as text so
 * no time zone can shift them.
 */
@Repository
class JdbcSlotUsage implements SlotUsage {

	private final JdbcClient jdbc;

	JdbcSlotUsage(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	@Override
	public Map<SlotKey, UsedCapacity> between(UUID branchId, FulfillmentType type, LocalDate from, LocalDate to) {
		Map<SlotKey, UsedCapacity> used = new HashMap<>();
		this.jdbc.sql("""
				SELECT slot_date, CAST(slot_start_time AS CHAR) AS slot_start, used_orders, used_items
				FROM ful_slot_capacity
				WHERE branch_id = ? AND fulfillment_type = ? AND slot_date BETWEEN ? AND ?
				""")
			.params(UuidBinary.toBytes(branchId), type.name(), from, to)
			.query((rs, row) -> Map.entry(
					new SlotKey(rs.getObject("slot_date", LocalDate.class), LocalTime.parse(rs.getString("slot_start"))),
					new UsedCapacity(rs.getInt("used_orders"), rs.getInt("used_items"))))
			.list()
			.forEach(entry -> used.put(entry.getKey(), entry.getValue()));
		return used;
	}

	@Override
	public Map<UUID, Map<SlotKey, UsedCapacity>> between(Collection<UUID> branchIds, FulfillmentType type,
			LocalDate from, LocalDate to) {
		Map<UUID, Map<SlotKey, UsedCapacity>> used = new HashMap<>();
		if (branchIds.isEmpty()) {
			return used;
		}
		this.jdbc.sql("""
				SELECT branch_id, slot_date, CAST(slot_start_time AS CHAR) AS slot_start, used_orders, used_items
				FROM ful_slot_capacity
				WHERE branch_id IN (:branchIds) AND fulfillment_type = :type AND slot_date BETWEEN :from AND :to
				""")
			.param("branchIds", branchIds.stream().map(UuidBinary::toBytes).toList())
			.param("type", type.name())
			.param("from", from)
			.param("to", to)
			.query((rs, row) -> {
				used.computeIfAbsent(UuidBinary.fromBytes(rs.getBytes("branch_id")), id -> new HashMap<>())
					.put(new SlotKey(rs.getObject("slot_date", LocalDate.class),
							LocalTime.parse(rs.getString("slot_start"))),
							new UsedCapacity(rs.getInt("used_orders"), rs.getInt("used_items")));
				return row;
			})
			.list();
		return used;
	}

	@Override
	public Optional<UUID> claim(UUID branchId, FulfillmentType type, LocalDate date, TimeWindow slot, int items,
			Integer maxOrders, Integer maxItems, UUID orderId, Instant now) {
		LocalDateTime at = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
		byte[] branch = UuidBinary.toBytes(branchId);
		String start = slot.start().toString();
		this.jdbc.sql("""
				INSERT INTO ful_slot_capacity (id, branch_id, fulfillment_type, slot_date, slot_start_time, slot_end_time,
				  used_orders, used_items, updated_at)
				VALUES (?, ?, ?, ?, ?, ?, 0, 0, ?)
				ON DUPLICATE KEY UPDATE id = id
				""")
			.params(UuidBinary.toBytes(UuidV7.generate()), branch, type.name(), date, start, slot.end().toString(), at)
			.update();
		int claimed = this.jdbc.sql("""
				UPDATE ful_slot_capacity
				SET used_orders = used_orders + 1, used_items = used_items + ?, updated_at = ?, version = version + 1
				WHERE branch_id = ? AND fulfillment_type = ? AND slot_date = ? AND slot_start_time = ?
				  AND (? IS NULL OR used_orders + 1 <= ?)
				  AND (? IS NULL OR used_items + ? <= ?)
				""")
			.params(items, at, branch, type.name(), date, start, maxOrders, maxOrders, maxItems, items, maxItems)
			.update();
		if (claimed == 0) {
			return Optional.empty();
		}
		byte[] capacityId = this.jdbc.sql("""
				SELECT id FROM ful_slot_capacity
				WHERE branch_id = ? AND fulfillment_type = ? AND slot_date = ? AND slot_start_time = ?
				""")
			.params(branch, type.name(), date, start)
			.query(byte[].class)
			.single();
		UUID claimId = UuidV7.generate();
		this.jdbc.sql("""
				INSERT INTO ful_capacity_claim (id, slot_capacity_id, order_id, orders_count, items_count, status,
				  claimed_at)
				VALUES (?, ?, ?, 1, ?, 'ACTIVE', ?)
				""")
			.params(UuidBinary.toBytes(claimId), capacityId, UuidBinary.toBytes(orderId), items, at)
			.update();
		return Optional.of(claimId);
	}

	@Override
	public boolean release(UUID claimId, UUID orderId, String reason, Instant now) {
		LocalDateTime at = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
		byte[] claim = UuidBinary.toBytes(claimId);
		// Plain read by primary key: no lock. The slot it points to never changes.
		List<Map<String, Object>> found = this.jdbc.sql("""
				SELECT slot_capacity_id, orders_count, items_count FROM ful_capacity_claim
				WHERE id = ? AND order_id = ?
				""").params(claim, UuidBinary.toBytes(orderId)).query().listOfRows();
		if (found.isEmpty()) {
			return false;
		}
		Map<String, Object> row = found.getFirst();
		// Same lock order as claim(): the slot row first, then the claim row; both by primary key, so no gap locks
		// (PR #135 review: the other order deadlocked a concurrent Create Order).
		this.jdbc.sql("SELECT id FROM ful_slot_capacity WHERE id = ? FOR UPDATE")
			.params(row.get("slot_capacity_id"))
			.query(byte[].class)
			.list();
		int released = this.jdbc.sql("""
				UPDATE ful_capacity_claim SET status = 'RELEASED', released_at = ?, release_reason = ?
				WHERE id = ? AND status = 'ACTIVE'
				""").params(at, reason, claim).update();
		if (released == 0) {
			return false;
		}
		this.jdbc.sql("""
				UPDATE ful_slot_capacity
				SET used_orders = GREATEST(used_orders - ?, 0), used_items = GREATEST(used_items - ?, 0),
				  updated_at = ?, version = version + 1
				WHERE id = ?
				""")
			.params(row.get("orders_count"), row.get("items_count"), at, row.get("slot_capacity_id"))
			.update();
		return true;
	}

	@Override
	public List<ClaimedSlot> claimedFrom(UUID branchId, FulfillmentType type, LocalDate from) {
		return this.jdbc.sql("""
				SELECT slot_date, CAST(slot_start_time AS CHAR) AS slot_start, CAST(slot_end_time AS CHAR) AS slot_end,
				  used_orders, used_items
				FROM ful_slot_capacity
				WHERE branch_id = ? AND fulfillment_type = ? AND slot_date >= ? AND (used_orders > 0 OR used_items > 0)
				ORDER BY slot_date, slot_start_time
				""")
			.params(UuidBinary.toBytes(branchId), type.name(), from)
			.query((rs, row) -> new ClaimedSlot(rs.getObject("slot_date", LocalDate.class),
					new TimeWindow(LocalTime.parse(rs.getString("slot_start")), LocalTime.parse(rs.getString("slot_end"))),
					new UsedCapacity(rs.getInt("used_orders"), rs.getInt("used_items"))))
			.list();
	}

}
