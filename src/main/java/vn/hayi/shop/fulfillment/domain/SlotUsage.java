package vn.hayi.shop.fulfillment.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Reads the per-slot counters of {@code ful_slot_capacity}; claiming them comes with Create Order (S5). */
public interface SlotUsage {

	/** Counters of the Branch's slots from {@code from} to {@code to} (both included); slots without a row are absent. */
	Map<SlotKey, UsedCapacity> between(UUID branchId, FulfillmentType type, LocalDate from, LocalDate to);

	/** {@link #between} for many Branches in one query; a Branch without rows is absent. */
	Map<UUID, Map<SlotKey, UsedCapacity>> between(Collection<UUID> branchIds, FulfillmentType type, LocalDate from,
			LocalDate to);

	/**
	 * Adds one order and {@code items} items to the slot's counter if both stay within their max ({@code null} = no
	 * limit), creating the counter on first use, and records the claim of {@code orderId}; one conditional update, so
	 * concurrent claims of the last place cannot both win (ERD 08, SOURCE-STRUCTURE §2.6).
	 * @return the claim id, or empty when the slot is full
	 */
	Optional<UUID> claim(UUID branchId, FulfillmentType type, LocalDate date, TimeWindow slot, int items,
			Integer maxOrders, Integer maxItems, UUID orderId, Instant now);

	/**
	 * Marks the Order's claim {@code claimId} {@code RELEASED} with {@code reason} and takes what it held off the slot
	 * counter (never below 0). Locks the slot row, then the claim row, both by primary key, in the same order as
	 * {@link #claim}; the claim is flipped by a conditional update, so two releases cannot both decrement.
	 * @return {@code false} when the claim is not this Order's or no longer {@code ACTIVE}
	 */
	boolean release(UUID claimId, UUID orderId, String reason, Instant now);

	/** Counter rows from {@code from} on with at least one order or item claimed, by date then start. */
	List<ClaimedSlot> claimedFrom(UUID branchId, FulfillmentType type, LocalDate from);

}
