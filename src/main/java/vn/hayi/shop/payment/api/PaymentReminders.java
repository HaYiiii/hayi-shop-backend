package vn.hayi.shop.payment.api;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * What the payment reminders need (Decisions BM2, BM3; API 05 §4), read as the Payment stands now, so a reminder for
 * a transaction that has moved on is never produced (Notification §14.9). Notification sends them.
 */
public interface PaymentReminders {

	/**
	 * QR transactions still {@code CREATED} whose {@code expiresAt} is in {@code (after, until]}, of a Payment that is
	 * not settled or cancelled and has no transfer the Customer reported (BM2).
	 */
	List<ExpiringQr> qrExpiring(Instant after, Instant until);

	/**
	 * Transfers the Customer reported in {@code [from, until]} that are still {@code CUSTOMER_REPORTED}: no Staff has
	 * verified or rejected them (BM3), of a Payment still in the review queue for them: also one of a cancelled Order
	 * ({@code CANCELLED}, or {@code REFUNDED} after it), whose reported transfer waits there as
	 * {@code CANCELLED_TRANSFER_PENDING} (Decision BR2, BR4, BR5); not a {@code REFUNDED} Payment of an Order still
	 * open, which shows only its open Refunds (BK10).
	 */
	List<WaitingTransfer> reportedWaiting(Instant from, Instant until);

	/** @param customerId the paying Customer */
	record ExpiringQr(UUID transactionId, UUID paymentId, UUID orderId, UUID branchId, UUID customerId, long amount,
			Instant expiresAt) {
	}

	record WaitingTransfer(UUID transactionId, UUID paymentId, UUID orderId, UUID branchId, long amount,
			Instant reportedAt) {
	}

}
