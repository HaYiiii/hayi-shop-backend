package vn.hayi.shop.payment.api;

import java.util.UUID;

/**
 * How Staff settle a Payment of a Branch (API 05 §3.2, Payment §9.7, BE #162). Each command locks the Payment, adds
 * money exactly, records the business audit and the {@code PaymentChanged} outbox event in the caller's transaction,
 * which must be {@code READ_COMMITTED}. The caller has checked {@code PAYMENT_VERIFY} at {@code branchId}. None of
 * them changes the Order (Decision C).
 */
public interface PaymentSettlements {

	/**
	 * A QR transfer Staff found in the bank: {@code SUCCEEDED} with {@code receivedAmount}.
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_NOT_FOUND},
	 * {@code PAYMENT_TRANSACTION_NOT_FOUND}, {@code PAYMENT_TRANSACTION_INVALID_STATE},
	 * {@code PAYMENT_REFERENCE_DUPLICATE}
	 */
	void verify(UUID branchId, UUID paymentId, UUID transactionId, Verify input, Actor actor);

	/** A reported transfer that did not arrive: {@code FAILED}. Same errors as {@link #verify}, without the reference. */
	void reject(UUID branchId, UUID paymentId, UUID transactionId, String reason, Actor actor);

	/** Money taken at the counter, or a transfer outside the app QR (Decision BD1): a new {@code SUCCEEDED} one. */
	void collect(UUID branchId, UUID paymentId, Collect input, Actor actor);

	record Verify(long receivedAmount, String providerReference, String note) {
	}

	/** @param method {@code PAY_AT_STORE} or {@code MANUAL_QR_TRANSFER} (then {@code providerReference} is required) */
	record Collect(String method, long amount, String providerReference, String note) {
	}

	record Actor(UUID userId, String ipAddress, String userAgent) {
	}

}
