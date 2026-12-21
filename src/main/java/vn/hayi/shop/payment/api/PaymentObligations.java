package vn.hayi.shop.payment.api;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Opens the Payment obligation of a new Order (Payment §9.5–§9.6, AGGREGATE-MAP T1), in the caller's transaction.
 * Order and Payment talk only through this port; the Order status never carries the payment state (Order §7.5).
 * Implemented by the Payment module.
 */
public interface PaymentObligations {

	/**
	 * A {@code UNPAID} Payment of {@code payableAmount} with the rule {@code quote} that Payment computed for this
	 * checkout in the same request ({@link PaymentMethodConfigs#quotes}; Decision BE3–BE4): the config is not read
	 * again, so the Payment matches what the Customer acknowledged. {@code PAY_AT_STORE} has nothing to prepay and no
	 * due time; {@code MANUAL_QR_TRANSFER} requires the quoted share and is due {@code paymentDueInMinutes} from now.
	 * @throws vn.hayi.shop.shared.error.DomainException {@code PAYMENT_METHOD_NOT_AVAILABLE} when the quote is of a
	 * method not offered (the checkout already blocks this)
	 * @throws IllegalArgumentException when the quote does not fit {@code payableAmount}
	 */
	PaymentSummary open(UUID orderId, UUID branchId, UUID payerCustomerId, PaymentMethodConfigs.PaymentQuote quote,
			long payableAmount);

	/**
	 * Whether the Order's Payment holds verified money (verified net paid &gt; 0), read under the Payment's row lock
	 * so a verification running at the same time is seen. The review auto-cancel leaves such an Order alone (Decision
	 * BJ3). Call it in the cancelling transaction, after the Order row is locked.
	 */
	boolean holdsVerifiedMoney(UUID orderId);

	/** Whether the review auto-cancel still applies now (Decision BJ3, BJ4). */
	enum ReviewCancellation {
		/** In review past its expiry, no active hold, nothing verified: Order may cancel. */
		DUE,
		/** An active Staff hold pauses it. */
		HELD,
		/** No longer in review, not yet expired, or money arrived. */
		NOT_DUE
	}

	/**
	 * Decides again, under the Payment's row lock, what the job decided when it asked for the cancellation (Decision
	 * BJ2–BJ4): a hold placed or money verified since then wins. Call it in the cancelling transaction, after the
	 * Order row is locked (lock order Order → Payment).
	 */
	ReviewCancellation reviewCancellation(UUID orderId);

	/**
	 * The Order was cancelled (AGGREGATE-MAP T5): its Payment becomes {@code CANCELLED} under the Payment row lock, in
	 * the caller's transaction (after the Order lock). When it still holds verified money, a Refund {@code REQUESTED}
	 * of all of it is made by the system in the same transaction (Decision G6), with Audit and {@code PaymentChanged}.
	 * A Payment already cancelled changes nothing, so no second Refund is made.
	 */
	void cancelForOrder(UUID orderId);

	/**
	 * Payment.GetPrepaymentEligibility (Order §7.11–§7.12, Decision C): may the Order be confirmed or prepared now?
	 * With {@code PAY_AT_STORE} only (S6) nothing is required beforehand, so it is always eligible; S7 adds the QR rule.
	 */
	PrepaymentEligibility prepaymentEligibility(UUID orderId);

	/**
	 * {@link #prepaymentEligibility} read under the Payment row lock, for the confirm / start-preparing guard (BE
	 * #189): a refund completed or a transfer reversed meanwhile is seen, and none can land before the Order moves.
	 * Runs in the caller's transaction, which already holds the Order lock (lock order Order → Payment, Decision BJ2)
	 * and must be {@code READ_COMMITTED}.
	 */
	PrepaymentEligibility lockedPrepaymentEligibility(UUID orderId);

	/**
	 * @param reasons why not, e.g. {@code PAYMENT_PENDING_VERIFICATION}; empty when eligible
	 */
	/**
	 * Payment §9.12 {@code GetPrepaymentEligibility}: {@code ELIGIBLE} exactly when {@code reasons} is empty.
	 * @param reasons {@code PREPAYMENT_NOT_SATISFIED} or {@code PAYMENT_PENDING_VERIFICATION}
	 * @param verifiedNetPaidAmount Σ SUCCEEDED − Σ completed refunds
	 */
	record PrepaymentEligibility(String prepaymentRequirement, long requiredPrepaymentAmount,
			long verifiedNetPaidAmount, List<String> reasons) {

		public PrepaymentEligibility {
			reasons = List.copyOf(reasons);
		}

		public boolean eligible() {
			return this.reasons.isEmpty();
		}

		/** {@code ELIGIBLE} or {@code NOT_ELIGIBLE}. */
		public String result() {
			return eligible() ? "ELIGIBLE" : "NOT_ELIGIBLE";
		}

	}

	/** {@link #prepaymentEligibility} for many Orders in one read (Order Board, API 04 §3.1); no Payment = left out. */
	Map<UUID, PrepaymentEligibility> prepaymentEligibilities(Collection<UUID> orderIds);

	/**
	 * What a Customer sees of a Payment (API 03 §3).
	 * @param paymentDueAt {@code null} for {@code PAY_AT_STORE}
	 * @param nextAction {@code PAY_BY_QR} for {@code MANUAL_QR_TRANSFER}, else {@code null}
	 */
	record PaymentSummary(UUID paymentId, String method, String settlementStatus, long requiredPrepaymentAmount,
			Instant paymentDueAt, String nextAction) {
	}

}
