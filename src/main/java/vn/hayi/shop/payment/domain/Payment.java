package vn.hayi.shop.payment.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import vn.hayi.shop.shared.id.UuidV7;

/**
 * The payment obligation of one Order (Payment §9.5–§9.6, ERD 09). The amount is committed from the Order; Payment
 * never reprices. S5 only opens {@code PAY_AT_STORE} payments: nothing to prepay, {@code UNPAID}.
 */
@Entity
@Table(name = "pay_payment")
public class Payment {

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

	private Instant cancelledAt;

	@Column(updatable = false)
	private Instant createdAt;

	private Instant updatedAt;

	@Version
	private long version;

	protected Payment() {
	}

	/** Payment §9.6: pay at the store, nothing required beforehand. */
	public static Payment payAtStore(UUID orderId, UUID branchId, UUID payerCustomerId, long payableAmount,
			Instant now) {
		Payment payment = new Payment();
		payment.id = UuidV7.generate();
		payment.orderId = orderId;
		payment.branchId = branchId;
		payment.payerCustomerId = payerCustomerId;
		payment.paymentMethod = PaymentMethod.PAY_AT_STORE;
		payment.prepaymentRequirement = "NOT_REQUIRED";
		payment.payableAmount = payableAmount;
		payment.requiredPrepaymentAmount = 0;
		payment.settlementStatus = SettlementStatus.UNPAID;
		payment.workflowState = "NONE";
		payment.createdAt = now;
		payment.updatedAt = now;
		return payment;
	}

	/**
	 * The Order was cancelled before anything was collected: {@code CANCELLED} (Payment §9.6). Already cancelled →
	 * nothing changes.
	 * @throws IllegalStateException when money was collected: that needs a Refund (Decision G6, S8)
	 */
	public void cancelUncollected(Instant now) {
		if (this.settlementStatus == SettlementStatus.CANCELLED) {
			return;
		}
		if (this.paidAmount > 0) {
			// S8 (Decision G6): create a Refund REQUESTED here instead of refusing.
			throw new IllegalStateException("Payment " + this.id + " collected money; a Refund is needed (S8)");
		}
		this.settlementStatus = SettlementStatus.CANCELLED;
		this.cancelledAt = now;
		this.updatedAt = now;
	}

	public UUID getId() {
		return this.id;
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

	/** API 05: {@code payableAmount} − net paid, never below 0 (an overpayment is shown apart). */
	public long getOutstandingAmount() {
		return Math.max(0, this.payableAmount - (this.paidAmount - this.refundedAmount));
	}

	public Instant getPaymentDueAt() {
		return this.paymentDueAt;
	}

}
