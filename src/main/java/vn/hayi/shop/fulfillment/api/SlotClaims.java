package vn.hayi.shop.fulfillment.api;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.UUID;

/**
 * Claims PICKUP slot capacity for an Order (Fulfillment §8.5, ERD 08 {@code ful_capacity_claim}, AGGREGATE-MAP T1):
 * one atomic conditional update of the slot counter, in the caller's transaction, so a rolled-back Order frees it.
 * Implemented by the Fulfillment module.
 */
public interface SlotClaims {

	/**
	 * Claims one order and {@code items} items on the slot of {@code date} starting at {@code slotStart}.
	 * @throws vn.hayi.shop.shared.error.DomainException {@code SLOT_FULL} when the slot is full, no longer bookable
	 * or does not exist; another slot is never chosen (API 03 §3)
	 */
	SlotClaim claim(UUID branchId, LocalDate date, LocalTime slotStart, int items, UUID orderId);

	/**
	 * Gives back the Order's claim when it is cancelled (AGGREGATE-MAP T5): the claim becomes {@code RELEASED} and
	 * the slot counter goes down by what it held, in the caller's transaction. Releasing twice changes nothing the
	 * second time.
	 * @param claimId the {@link SlotClaim#claimId()} the Order kept
	 * @return whether a claim was released
	 */
	boolean releaseForCancellation(UUID claimId, UUID orderId);

	/**
	 * @param claimId the {@code ful_capacity_claim} row, for the Order to keep
	 * @param slotEnd the end of the claimed slot, Branch local time
	 * @param customerCancelCutoffMinutes of the Branch's PICKUP config now, for the self-cancel deadline snapshot
	 * (Decision BA1); {@code null} when unset
	 */
	record SlotClaim(UUID claimId, LocalTime slotEnd, Integer customerCancelCutoffMinutes) {
	}

}
