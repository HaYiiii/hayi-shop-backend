package vn.hayi.shop.staff.api;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The Preparation Checklist of an Order, one unit per cup (Staff Ops §16.5, API 04 §3.4, ERD 04
 * {@code stf_preparation_checklist}). Separate from any OrderItem status. Writes run in the caller's transaction (the
 * Order command that holds the Order row); each change of a unit writes the outbox event {@code ChecklistChanged}.
 * Implemented by the Staff Operations module.
 */
public interface PreparationChecklists {

	/** One Order line to prepare: {@code quantity} units, numbered from 1. */
	record Line(UUID orderItemId, int quantity) {
	}

	/** One cup of a line. */
	record Unit(UUID orderItemId, int unitIndex, String status) {
	}

	record Progress(int done, int total) {
	}

	/** Opens the Order's checklist with every unit {@code NOT_STARTED}; an existing one is left as it is. */
	void open(UUID orderId, UUID branchId, List<Line> lines);

	/** Every unit is {@code DONE}; {@code false} when the Order has no checklist. */
	boolean done(UUID orderId);

	/**
	 * Marks one unit {@code DONE} (or back {@code NOT_STARTED} when {@code done} is false). Idempotent: a unit
	 * already in that state changes nothing and publishes nothing.
	 * @return whether the unit changed
	 * @throws IllegalArgumentException when the Order has no checklist or no such unit
	 */
	boolean mark(UUID orderId, UUID orderItemId, int unitIndex, boolean done, UUID userId);

	/** Records who marked the Order ready without a done checklist, and why (Staff Ops §16.5). */
	void recordOverride(UUID orderId, UUID userId, String reason);

	/** The units of each Order that has a checklist, in line then unit order. */
	Map<UUID, List<Unit>> units(Collection<UUID> orderIds);

	/** {@code DONE} units and all units of each Order that has a checklist. */
	Map<UUID, Progress> progress(Collection<UUID> orderIds);

}
