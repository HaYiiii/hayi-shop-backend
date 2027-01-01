package vn.hayi.shop.payment.domain;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * The payment obligation of one Order (Payment §9.5–§9.6, ERD 09). The amount is committed from the Order; Payment
 * never reprices. Opened {@code UNPAID} with the Branch's prepayment rule for its method (S7, BE #158).
 */
@Entity
@Table(name = "pay_payment")
public class Payment {

	private static final String NONE = "NONE";

	private static final String PENDING_VERIFICATION = "PENDING_VERIFICATION";

	private static final String REVIEW_REQUIRED = "REVIEW_REQUIRED";

	@Id
	private UUID id;

	@Column(updatable = false)
	private UUID orderId;

	@Column(updatable = false)
	private UUID branchId;

	@Column(updatable = false)
	private UUID payerCustomerId;

	@Enumerated(EnumType.STRING)
	@Column(updatable = false)
	private PaymentMethod paymentMethod;

	private String prepaymentRequirement;

	@Column(updatable = false)
	private long payableAmount;

	private long requiredPrepaymentAmount;

	private long paidAmount;

	private long refundedAmount;

	@Enumerated(EnumType.STRING)
	private SettlementStatus settlementStatus;

	private String workflowState;

	private Instant paymentDueAt;

	private Instant reviewRequiredAt;

	private Instant reviewExpiresAt;

	private Instant cancelledAt;

	@Column(updatable = false)
	private Instant createdAt;

	private Instant updatedAt;

	@Version
	private long version;

	protected Payment() {
	}

	/**
	 * The obligation of a new Order (Payment §9.6, T1): {@code method} with the rule quoted at placing time
	 * ({@link PaymentMethodRules#requiredPrepayment}). Nothing is collected yet ({@code UNPAID}). A
	 * {@code MANUAL_QR_TRANSFER} is due {@code dueMinutes} after {@code now} (§9.8); {@code PAY_AT_STORE} has no due
	 * time.
	 * @throws IllegalArgumentException when the required amount is negative or above {@code payableAmount}
	 */
	public static Payment open(UUID orderId, UUID branchId, UUID payerCustomerId, PaymentMethod method,
			PrepaymentRequirement requirement, long requiredPrepaymentAmount, Integer dueMinutes, long payableAmount,
			Instant now) {
		if (requiredPrepaymentAmount < 0 || requiredPrepaymentAmount > payableAmount) {
			throw new IllegalArgumentException("Required prepayment " + requiredPrepaymentAmount
					+ " does not fit the payable amount " + payableAmount);
		}
		Payment payment = new Payment();
		payment.id = UuidV7.generate();
		payment.orderId = orderId;
		payment.branchId = branchId;
		payment.payerCustomerId = payerCustomerId;
		payment.paymentMethod = method;
		payment.prepaymentRequirement = requirement.name();
		payment.payableAmount = payableAmount;
		payment.requiredPrepaymentAmount = requiredPrepaymentAmount;
		payment.paymentDueAt = (method == PaymentMethod.MANUAL_QR_TRANSFER && dueMinutes != null)
				? now.plus(Duration.ofMinutes(dueMinutes)) : null;
		payment.settlementStatus = SettlementStatus.UNPAID;
		payment.workflowState = "NONE";
		payment.createdAt = now;
		payment.updatedAt = now;
		return payment;
	}

	/**
	 * The Order was cancelled (Payment §9.6): {@code CANCELLED}, and it takes no new money. Money it still holds goes
	 * back through a Refund the caller requests (Decision G6). Already cancelled, or {@code REFUNDED} with everything
	 * given back (Decision BK6, BK8) → nothing changes.
	 * @return whether it was cancelled now (not before)
	 */
	public boolean cancelForOrder(Instant now) {
		if (this.settlementStatus == SettlementStatus.REFUNDED && this.cancelledAt == null) {
			// Decision BR5: everything was given back before the cancel; the status and the Refunds stay, but the
			// Payment now belongs to a cancelled Order, so a transfer still reported can be settled.
			this.cancelledAt = now;
			this.updatedAt = now;
			return false;
		}
		if (this.settlementStatus == SettlementStatus.CANCELLED || this.settlementStatus == SettlementStatus.REFUNDED) {
			return false;
		}
		this.settlementStatus = SettlementStatus.CANCELLED;
		this.cancelledAt = now;
		this.updatedAt = now;
		return true;
	}

	/**
	 * What a new QR transfer asks for now (API 05 §2): the part of {@code requiredPrepaymentAmount} still missing, or,
	 * once that is met (or none is required), the whole outstanding.
	 * @throws DomainException {@code PAYMENT_METHOD_NOT_AVAILABLE} when the Order is not paid by QR;
	 * {@code PAYMENT_TRANSACTION_INVALID_STATE} when the Payment is cancelled or refunded, in review (Decision BD2) or
	 * past {@code paymentDueAt} with the prepayment missing (what the Payment Expiry job flags as review, §9.8);
	 * {@code PAYMENT_ALREADY_SETTLED} when nothing is left to pay
	 */
	public long qrAmountDue(Instant now) {
		if (this.paymentMethod != PaymentMethod.MANUAL_QR_TRANSFER) {
			throw new DomainException(PaymentErrorCode.PAYMENT_METHOD_NOT_AVAILABLE,
					"Payment " + this.id + " is " + this.paymentMethod + ", not paid by QR");
		}
		if (this.settlementStatus == SettlementStatus.CANCELLED
				|| this.settlementStatus == SettlementStatus.PARTIALLY_REFUNDED
				|| this.settlementStatus == SettlementStatus.REFUNDED || REVIEW_REQUIRED.equals(this.workflowState)) {
			throw invalidState(this.settlementStatus + " / " + this.workflowState);
		}
		long missing = this.requiredPrepaymentAmount - (this.paidAmount - this.refundedAmount);
		if (missing > 0 && this.paymentDueAt != null && !now.isBefore(this.paymentDueAt)) {
			throw invalidState("past its payment due time " + this.paymentDueAt);
		}
		long amount = (missing > 0) ? missing : getOutstandingAmount();
		if (amount <= 0) {
			throw new DomainException(PaymentErrorCode.PAYMENT_ALREADY_SETTLED, "Payment " + this.id + " is settled");
		}
		return amount;
	}

	/**
	 * A transfer of this Payment was reported by the Customer (Payment §9.7): it waits for Staff,
	 * {@code PENDING_VERIFICATION}, and nothing is paid yet. A Payment already in review stays {@code REVIEW_REQUIRED}:
	 * Staff have it in front of them either way.
	 * @return whether the workflow state changed
	 * @throws DomainException {@code PAYMENT_TRANSACTION_INVALID_STATE} when the Payment is cancelled or refunded
	 */
	public boolean transferReported(Instant now) {
		if (this.settlementStatus == SettlementStatus.CANCELLED
				|| this.settlementStatus == SettlementStatus.PARTIALLY_REFUNDED
				|| this.settlementStatus == SettlementStatus.REFUNDED) {
			throw invalidState(this.settlementStatus.name());
		}
		if (!NONE.equals(this.workflowState)) {
			return false;
		}
		this.workflowState = PENDING_VERIFICATION;
		this.updatedAt = now;
		return true;
	}

	/**
	 * Staff verified or collected {@code amount} (API 05 §3.2): it is added exactly to {@code paidAmount}, the
	 * settlement status follows the verified net paid (Payment §9.3), and the workflow state is worked out again.
	 * @param stillReported another {@code CUSTOMER_REPORTED} transaction still waits for Staff
	 * @throws DomainException {@code PAYMENT_TRANSACTION_INVALID_STATE} when the Payment is cancelled or refunded
	 */
	public void received(long amount, boolean stillReported, Instant now) {
		if (amount <= 0) {
			throw new IllegalArgumentException("A receipt is positive: " + amount);
		}
		requireOpen();
		this.paidAmount = Math.addExact(this.paidAmount, amount);
		long net = this.paidAmount - this.refundedAmount;
		this.settlementStatus = (net >= this.payableAmount) ? SettlementStatus.PAID
				: (net > 0) ? SettlementStatus.PARTIALLY_PAID : SettlementStatus.UNPAID;
		transfersSettled(stillReported, now);
	}

	/**
	 * Decision BR3: a transfer the Customer reported before the Order was cancelled is verified late: money that came
	 * is still money (BD1), so {@code amount} adds to {@code paidAmount}, the Payment stays {@code CANCELLED}, and the
	 * caller requests its Refund (G6). The workflow state follows what still waits for Staff.
	 * @param stillReported another {@code CUSTOMER_REPORTED} transaction still waits for Staff
	 * @throws DomainException {@code PAYMENT_TRANSACTION_INVALID_STATE} when the Payment is not {@code CANCELLED}
	 */
	public void receivedAfterCancel(long amount, boolean stillReported, Instant now) {
		if (amount <= 0) {
			throw new IllegalArgumentException("A receipt is positive: " + amount);
		}
		requireCancelled();
		this.paidAmount = Math.addExact(this.paidAmount, amount);
		// Decision BR5: a REFUNDED Payment holds money again, so it is back to CANCELLED until its new Refund completes.
		this.settlementStatus = SettlementStatus.CANCELLED;
		transfersSettledAfterCancel(stillReported, now);
	}

	public Instant getCancelledAt() {
		return this.cancelledAt;
	}

	/**
	 * Decision BR3: Staff settled (verified or rejected) a reported transfer of a cancelled Order; nothing else changes.
	 * @param stillReported another {@code CUSTOMER_REPORTED} transaction still waits for Staff
	 * @throws DomainException {@code PAYMENT_TRANSACTION_INVALID_STATE} when the Payment is not {@code CANCELLED}
	 */
	public void transfersSettledAfterCancel(boolean stillReported, Instant now) {
		requireCancelled();
		this.reviewRequiredAt = null;
		this.reviewExpiresAt = null;
		this.workflowState = stillReported ? PENDING_VERIFICATION : NONE;
		this.updatedAt = now;
	}

	/**
	 * The Order was cancelled (Decision BR3, BR5): the Payment is {@code CANCELLED}, or {@code REFUNDED} once the
	 * Refunds of that cancel completed.
	 */
	public boolean isOrderCancelled() {
		return this.settlementStatus == SettlementStatus.CANCELLED
				|| (this.settlementStatus == SettlementStatus.REFUNDED && this.cancelledAt != null);
	}

	private void requireCancelled() {
		if (!isOrderCancelled()) {
			throw new DomainException(PaymentErrorCode.PAYMENT_TRANSACTION_INVALID_STATE,
					"Payment " + this.id + " is " + this.settlementStatus + ", not of a cancelled Order");
		}
	}

	/**
	 * The workflow state once Staff settled a transfer (Decision BI): a transfer still reported keeps it
	 * {@code PENDING_VERIFICATION}; a review lasts until the deposit is met; otherwise nothing waits ({@code NONE}).
	 * @param stillReported another {@code CUSTOMER_REPORTED} transaction still waits for Staff
	 */
	public void transfersSettled(boolean stillReported, Instant now) {
		requireOpen();
		if (REVIEW_REQUIRED.equals(this.workflowState) && !prepaymentSatisfied()) {
			this.updatedAt = now;
			return;
		}
		this.reviewRequiredAt = null;
		this.reviewExpiresAt = null;
		this.workflowState = stillReported ? PENDING_VERIFICATION : NONE;
		this.updatedAt = now;
	}

	/**
	 * The due time passed with the deposit missing (Payment §9.8): {@code REVIEW_REQUIRED} until {@code now + grace}.
	 * Used by the Payment Expiry job (BE #164).
	 */
	public void reviewRequired(Instant now, Duration grace) {
		this.workflowState = REVIEW_REQUIRED;
		this.reviewRequiredAt = now;
		this.reviewExpiresAt = now.plus(grace);
		this.updatedAt = now;
	}

	/**
	 * The Payment Expiry job's rule (Payment §9.8, API 05 §4, BE #164): a QR Payment still open whose
	 * {@code paymentDueAt} has come ({@code now >= paymentDueAt}, the same boundary {@link #qrAmountDue} refuses at)
	 * without the deposit met goes to review. One that owes nothing (§9.12), is already in review, or is settled,
	 * cancelled or refunded is left alone, so a second run changes nothing. The Order is not touched.
	 * @return whether the Payment went to review
	 */
	public boolean flagMissedDue(Instant now, Duration grace) {
		if (this.paymentMethod != PaymentMethod.MANUAL_QR_TRANSFER || this.paymentDueAt == null
				|| now.isBefore(this.paymentDueAt) || REVIEW_REQUIRED.equals(this.workflowState)
				|| (this.settlementStatus != SettlementStatus.UNPAID
						&& this.settlementStatus != SettlementStatus.PARTIALLY_PAID)
				|| prepaymentSatisfied()) {
			return false;
		}
		reviewRequired(now, grace);
		return true;
	}

	/**
	 * Decision BJ5: only an open Payment, one still owed money ({@code UNPAID} / {@code PARTIALLY_PAID}), takes a hold.
	 * @throws DomainException {@code PAYMENT_TRANSACTION_INVALID_STATE} otherwise
	 */
	public void requireHoldable() {
		if (this.settlementStatus != SettlementStatus.UNPAID
				&& this.settlementStatus != SettlementStatus.PARTIALLY_PAID) {
			throw new DomainException(PaymentErrorCode.PAYMENT_TRANSACTION_INVALID_STATE,
					"Payment " + this.id + " is " + this.settlementStatus + " and takes no hold");
		}
	}

	/**
	 * The review auto-cancel rule on the Payment itself (Decision BJ3, BI13): in review past
	 * {@code review_expires_at}, still {@code UNPAID} and without verified money. Holds are checked by the caller.
	 */
	public boolean reviewExpired(Instant now) {
		return REVIEW_REQUIRED.equals(this.workflowState) && this.reviewExpiresAt != null
				&& !now.isBefore(this.reviewExpiresAt) && this.settlementStatus == SettlementStatus.UNPAID
				&& this.paidAmount - this.refundedAmount == 0;
	}

	/**
	 * What a new Refund may still take (API 05 §3.4): the verified net paid less the open Refunds, never below 0.
	 * @param openRefunds the sum of the open Refunds ({@link RefundStatus#isOpen})
	 */
	public long refundableAmount(long openRefunds) {
		return Math.max(0, this.paidAmount - this.refundedAmount - openRefunds);
	}

	/**
	 * A Refund of {@code amount} was paid back (Payment §9.9, Decision BK6): it adds to {@code refundedAmount}.
	 * Everything paid given back → {@code REFUNDED} (a {@code CANCELLED} Payment that held money too); a
	 * {@code CANCELLED} Payment that keeps part of it stays {@code CANCELLED} (Decision BK8); the net paid below the
	 * payable → {@code PARTIALLY_REFUNDED}; otherwise only an overpayment went back and the status stays.
	 * Called by {@link Refund#complete} only.
	 */
	void refundCompleted(long amount, Instant now) {
		if (amount <= 0 || amount > this.paidAmount - this.refundedAmount) {
			throw new IllegalArgumentException(
					"Refund of " + amount + " does not fit the net paid of Payment " + this.id);
		}
		this.refundedAmount = Math.addExact(this.refundedAmount, amount);
		if (this.refundedAmount >= this.paidAmount) {
			this.settlementStatus = SettlementStatus.REFUNDED;
		}
		else if (this.settlementStatus == SettlementStatus.CANCELLED) {
			// Decision BK8: the part kept stays visible through the verified net paid; the status does not move.
		}
		else if (this.paidAmount - this.refundedAmount < this.payableAmount) {
			this.settlementStatus = SettlementStatus.PARTIALLY_REFUNDED;
		}
		this.updatedAt = now;
	}

	/**
	 * One of its Refunds changed (Decision BK7): the Payment row is written, so its {@code version} moves and screens
	 * holding the old one read it again.
	 */
	public void refundsChanged(Instant now) {
		this.updatedAt = now;
	}

	/** Payment §9.12: no deposit asked, or the verified net paid covers it. */
	public boolean prepaymentSatisfied() {
		return PrepaymentRequirement.NOT_REQUIRED.name().equals(this.prepaymentRequirement)
				|| this.paidAmount - this.refundedAmount >= this.requiredPrepaymentAmount;
	}

	/**
	 * Why the Order may not be confirmed or prepared yet (Payment §9.12); empty = {@code ELIGIBLE}. A transfer the
	 * Customer reported does not count until Staff verify it: while one waits the reason is
	 * {@code PAYMENT_PENDING_VERIFICATION}, otherwise {@code PREPAYMENT_NOT_SATISFIED}.
	 */
	public List<String> prepaymentReasons() {
		if (prepaymentSatisfied()) {
			return List.of();
		}
		return List.of(PENDING_VERIFICATION.equals(this.workflowState) ? "PAYMENT_PENDING_VERIFICATION"
				: "PREPAYMENT_NOT_SATISFIED");
	}

	private void requireOpen() {
		if (this.settlementStatus == SettlementStatus.CANCELLED
				|| this.settlementStatus == SettlementStatus.PARTIALLY_REFUNDED
				|| this.settlementStatus == SettlementStatus.REFUNDED) {
			throw new DomainException(PaymentErrorCode.PAYMENT_TRANSACTION_INVALID_STATE,
					"Payment " + this.id + " is " + this.settlementStatus);
		}
	}

	public Instant getReviewRequiredAt() {
		return this.reviewRequiredAt;
	}

	public Instant getReviewExpiresAt() {
		return this.reviewExpiresAt;
	}

	private DomainException invalidState(String why) {
		return new DomainException(PaymentErrorCode.PAYMENT_TRANSACTION_INVALID_STATE,
				"Payment " + this.id + " takes no QR transfer: " + why);
	}

	public UUID getId() {
		return this.id;
	}

	public UUID getBranchId() {
		return this.branchId;
	}

	public String getPrepaymentRequirement() {
		return this.prepaymentRequirement;
	}

	public Instant getUpdatedAt() {
		return this.updatedAt;
	}

	public long getVersion() {
		return this.version;
	}

	public UUID getOrderId() {
		return this.orderId;
	}

	public PaymentMethod getPaymentMethod() {
		return this.paymentMethod;
	}

	public long getPayableAmount() {
		return this.payableAmount;
	}

	public long getRequiredPrepaymentAmount() {
		return this.requiredPrepaymentAmount;
	}

	public SettlementStatus getSettlementStatus() {
		return this.settlementStatus;
	}

	public String getWorkflowState() {
		return this.workflowState;
	}

	public long getPaidAmount() {
		return this.paidAmount;
	}

	public long getRefundedAmount() {
		return this.refundedAmount;
	}

	/**
	 * API 05 §1, Decision BL1: {@code max(0, payableAmount − (verifiedNetPaidAmount + refundedAmount))}, so a refund
	 * never makes the customer owe again; an overpayment is shown apart. The one place this is computed.
	 */
	public long getOutstandingAmount() {
		long verifiedNetPaid = this.paidAmount - this.refundedAmount;
		return Math.max(0, this.payableAmount - (verifiedNetPaid + this.refundedAmount));
	}

	public Instant getPaymentDueAt() {
		return this.paymentDueAt;
	}

}
