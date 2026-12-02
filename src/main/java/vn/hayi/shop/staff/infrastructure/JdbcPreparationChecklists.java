package vn.hayi.shop.staff.infrastructure;

import static vn.hayi.shop.platform.persistence.UuidBinary.fromBytes;
import static vn.hayi.shop.platform.persistence.UuidBinary.toBytes;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.platform.outbox.OutboxWriter;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.staff.api.PreparationChecklists;

/**
 * The Preparation Checklist in {@code stf_preparation_checklist(_item)} with plain conditional SQL. Units move
 * between {@code NOT_STARTED} and {@code DONE}; the checklist is {@code NOT_STARTED}, {@code IN_PROGRESS} or
 * {@code DONE} by its units. Writes join the caller's transaction, which already holds the Order row, so two marks of
 * one Order never interleave.
 */
@Component
class JdbcPreparationChecklists implements PreparationChecklists {

	static final String CHECKLIST_CHANGED = "ChecklistChanged";

	private final JdbcClient jdbc;

	private final OutboxWriter outbox;

	private final Clock clock;

	JdbcPreparationChecklists(JdbcClient jdbc, OutboxWriter outbox, Clock clock) {
		this.jdbc = jdbc;
		this.outbox = outbox;
		this.clock = clock;
	}

	/** The payload of {@code ChecklistChanged}: a small signal, clients reload over REST (Decision G9). */
	public record ChecklistChanged(UUID orderId, UUID branchId, UUID orderItemId, int unitIndex, String unitStatus,
			String checklistStatus, int done, int total, Instant at) {
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public void open(UUID orderId, UUID branchId, List<Line> lines) {
		if (checklistId(orderId) != null) {
			return;
		}
		LocalDateTime now = utc(this.clock.instant());
		byte[] checklistId = toBytes(UuidV7.generate());
		this.jdbc.sql("""
				INSERT INTO stf_preparation_checklist (id, order_id, branch_id, status, created_at, updated_at)
				VALUES (?, ?, ?, 'NOT_STARTED', ?, ?)
				""").params(checklistId, toBytes(orderId), toBytes(branchId), now, now).update();
		for (Line line : lines) {
			for (int unit = 1; unit <= line.quantity(); unit++) {
				this.jdbc.sql("""
						INSERT INTO stf_preparation_checklist_item (id, checklist_id, order_item_id, unit_index, status)
						VALUES (?, ?, ?, ?, 'NOT_STARTED')
						""").params(toBytes(UuidV7.generate()), checklistId, toBytes(line.orderItemId()), unit).update();
			}
		}
	}

	@Override
	public boolean done(UUID orderId) {
		return this.jdbc.sql("SELECT status FROM stf_preparation_checklist WHERE order_id = ?")
			.param(toBytes(orderId))
			.query(String.class)
			.optional()
			.map("DONE"::equals)
			.orElse(false);
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public boolean mark(UUID orderId, UUID orderItemId, int unitIndex, boolean done, UUID userId) {
		byte[] checklistId = checklistId(orderId);
		if (checklistId == null) {
			throw new IllegalArgumentException("Order " + orderId + " has no checklist");
		}
		Instant at = this.clock.instant();
		LocalDateTime now = utc(at);
		boolean unitExists = this.jdbc.sql("""
				SELECT COUNT(*) FROM stf_preparation_checklist_item
				WHERE checklist_id = ? AND order_item_id = ? AND unit_index = ?
				""").params(checklistId, toBytes(orderItemId), unitIndex).query(Integer.class).single() == 1;
		if (!unitExists) {
			throw new IllegalArgumentException("Order " + orderId + " has no unit " + orderItemId + "/" + unitIndex);
		}
		int changed = done ? this.jdbc.sql("""
				UPDATE stf_preparation_checklist_item
				SET status = 'DONE', done_at = ?,
				    done_by_staff_id = (SELECT id FROM stf_staff_profile WHERE user_id = ?)
				WHERE checklist_id = ? AND order_item_id = ? AND unit_index = ? AND status <> 'DONE'
				""").params(now, toBytes(userId), checklistId, toBytes(orderItemId), unitIndex).update()
				: this.jdbc.sql("""
						UPDATE stf_preparation_checklist_item
						SET status = 'NOT_STARTED', done_at = NULL, done_by_staff_id = NULL
						WHERE checklist_id = ? AND order_item_id = ? AND unit_index = ? AND status <> 'NOT_STARTED'
						""").params(checklistId, toBytes(orderItemId), unitIndex).update();
		if (changed == 0) {
			return false;
		}
		Map<String, Object> counts = this.jdbc.sql("""
				SELECT SUM(status = 'DONE') AS done, COUNT(*) AS total FROM stf_preparation_checklist_item
				WHERE checklist_id = ?
				""").param(checklistId).query().singleRow();
		int doneUnits = ((Number) counts.get("done")).intValue();
		int total = ((Number) counts.get("total")).intValue();
		String status = (doneUnits == 0) ? "NOT_STARTED" : (doneUnits == total) ? "DONE" : "IN_PROGRESS";
		this.jdbc.sql("""
				UPDATE stf_preparation_checklist
				SET status = ?, completed_at = ?, updated_at = ?, version = version + 1
				WHERE id = ?
				""").params(status, "DONE".equals(status) ? now : null, now, checklistId).update();
		UUID branchId = fromBytes(this.jdbc.sql("SELECT branch_id FROM stf_preparation_checklist WHERE id = ?")
			.param(checklistId)
			.query(byte[].class)
			.single());
		this.outbox.append(CHECKLIST_CHANGED, "staff", "PreparationChecklist", orderId,
				new ChecklistChanged(orderId, branchId, orderItemId, unitIndex, done ? "DONE" : "NOT_STARTED", status,
						doneUnits, total, at));
		return true;
	}

	@Override
	@Transactional(propagation = Propagation.MANDATORY)
	public void recordOverride(UUID orderId, UUID userId, String reason) {
		LocalDateTime now = utc(this.clock.instant());
		String shortReason = (reason != null && reason.length() > 255) ? reason.substring(0, 255) : reason;
		this.jdbc.sql("""
				UPDATE stf_preparation_checklist
				SET overridden_by_user_id = ?, override_reason = ?, updated_at = ?, version = version + 1
				WHERE order_id = ?
				""").params(toBytes(userId), shortReason, now, toBytes(orderId)).update();
	}

	@Override
	public Map<UUID, List<Unit>> units(Collection<UUID> orderIds) {
		if (orderIds.isEmpty()) {
			return Map.of();
		}
		Map<UUID, List<Unit>> units = new LinkedHashMap<>();
		this.jdbc.sql("""
				SELECT c.order_id, i.order_item_id, i.unit_index, i.status
				FROM stf_preparation_checklist c JOIN stf_preparation_checklist_item i ON i.checklist_id = c.id
				WHERE c.order_id IN (:orderIds)
				ORDER BY c.order_id, i.order_item_id, i.unit_index
				""")
			.param("orderIds", orderIds.stream().map(id -> toBytes(id)).toList())
			.query((rs, row) -> {
				UUID orderId = fromBytes(rs.getBytes("order_id"));
				units.computeIfAbsent(orderId, id -> new ArrayList<>())
					.add(new Unit(fromBytes(rs.getBytes("order_item_id")), rs.getInt("unit_index"),
							rs.getString("status")));
				return orderId;
			})
			.list();
		return units;
	}

	@Override
	public Map<UUID, Progress> progress(Collection<UUID> orderIds) {
		if (orderIds.isEmpty()) {
			return Map.of();
		}
		Map<UUID, Progress> progress = new HashMap<>();
		this.jdbc.sql("""
				SELECT c.order_id, SUM(i.status = 'DONE') AS done, COUNT(*) AS total
				FROM stf_preparation_checklist c JOIN stf_preparation_checklist_item i ON i.checklist_id = c.id
				WHERE c.order_id IN (:orderIds)
				GROUP BY c.order_id
				""")
			.param("orderIds", orderIds.stream().map(id -> toBytes(id)).toList())
			.query((rs, row) -> progress.put(fromBytes(rs.getBytes("order_id")),
					new Progress(rs.getInt("done"), rs.getInt("total"))))
			.list();
		return progress;
	}

	private byte[] checklistId(UUID orderId) {
		return this.jdbc.sql("SELECT id FROM stf_preparation_checklist WHERE order_id = ?")
			.param(toBytes(orderId))
			.query(byte[].class)
			.optional()
			.orElse(null);
	}

	private static LocalDateTime utc(Instant instant) {
		return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

}
