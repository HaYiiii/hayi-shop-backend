package vn.hayi.shop.payment.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;

import org.springframework.data.domain.Persistable;

import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.id.UuidV7;

/**
 * Money given back to the Customer for a Payment (Payment §9.9, API 05 §3.4, ERD 09 {@code pay_refund}). Its own
 * lifecycle, never an Order status (§9.11); only {@code COMPLETED} adds to the Payment's refunded amount. Changed only
 * while its Payment is locked, so the refundable amount stays exact.
 */
@Entity
@Table(name = "pay_refund")
public class Refund implements Persistable<UUID> {

	/** ERD 09: {@code reason_code VARCHAR(64)}. */
	public static final int REASON_CODE_MAX = 64;

	/** ERD 09: {@code reason_text VARCHAR(500)}. */
	public static final int REASON_TEXT_MAX = 500;

	/** ERD 09: {@code provider_reference VARCHAR(128)}. */
	public static final int PROVIDER_REFERENCE_MAX = 128;

	@Id
	private UUID id;

	@Column(updatable = false)
	private UUID paymentId;

	@Column(updatable = false)
	private String refundCode;

	private long amount;

	@Enumerated(EnumType.STRING)
	private RefundStatus status;

	/** Changed only by {@link #adjust} while {@code REQUESTED} (Decision BK9). */
	@Enumerated(EnumType.STRING)
	private RefundMethod method;

	@Column(updatable = false)
	private String reasonCode;

	@Column(updatable = false)
	private String reasonText;

	private String providerReference;

	private UUID evidenceObjectId;

	@Column(updatable = false)
	private UUID requestedByUserId;

	private UUID approvedByUserId;

	private Instant approvedAt;

	private Instant processingStartedAt;

	private String failReason;

	private Instant completedAt;

	@Column(updatable = false)
	private Instant createdAt;

	private Instant updatedAt;

	@Transient
	private boolean isNew;

	protected Refund() {
	}

	/**
	 * A Refund {@code REQUESTED} of {@code amount} (API 05 §3.4). The Payment's amounts do not move.
	 * @param openRefunds the sum of the Payment's open Refunds, read under the Payment lock
	 * @param userId who asked; {@code null} for the system (Decision G6)
	 * @throws DomainException {@code REFUND_AMOUNT_EXCEEDS_REFUNDABLE} when {@code amount} is more than
	 * {@link Payment#refundableAmount}
	 */
	public static Refund request(Payment payment, long openRefunds, String refundCode, long amount,
			RefundMethod method, String reasonCode, String reasonText, UUID userId, Instant now) {
		if (amount <= 0) {
			throw new IllegalArgumentException("A refund is positive: " + amount);
		}
		long refundable = payment.refundableAmount(openRefunds);
		if (amount > refundable) {
			throw new RefundAmountExceedsRefundableException(payment.getId(), refundable, amount);
		}
		Refund refund = new Refund();
		refund.id = UuidV7.generate();
		refund.paymentId = payment.getId();
		refund.refundCode = refundCode;
		refund.amount = amount;
		refund.status = RefundStatus.REQUESTED;
		refund.method = method;
		refund.reasonCode = reasonCode;
		refund.reasonText = reasonText;
		refund.requestedByUserId = userId;
		refund.createdAt = now;
		refund.updatedAt = now;
		refund.isNew = true;
		return refund;
	}

	/**
	 * Decision G7: who has {@code REFUND_APPROVE} approves, the requester too (the caller checks step-up and audits a
	 * self-approval). {@code REQUESTED} → {@code APPROVED}.
	 * @throws DomainException {@code REFUND_INVALID_TRANSITION} unless {@code REQUESTED}
	 */
	public void approve(UUID userId, Instant now) {
		requireRequested("approved");
		this.status = RefundStatus.APPROVED;
		this.approvedByUserId = userId;
		this.approvedAt = now;
		this.updatedAt = now;
	}

	/**
	 * Staff turn the request down (API 05 §3.4): {@code REQUESTED} → {@code CANCELLED}; its amount is refundable again.
	 * A Refund the system asked for when the Order was cancelled is never turned down, only adjusted (Decision BK5).
	 * @throws DomainException {@code REFUND_INVALID_TRANSITION} unless {@code REQUESTED} and asked for by Staff
	 */
	public void reject(Instant now) {
		requireRequested("rejected");
		if (isSystemRequested()) {
			throw new DomainException(PaymentErrorCode.REFUND_INVALID_TRANSITION,
					"Refund " + this.id + " was asked for by the system when the Order was cancelled; adjust it instead");
		}
		this.status = RefundStatus.CANCELLED;
		this.updatedAt = now;
	}

	/** {@link #adjust(Payment, long, long, RefundMethod, Instant)} keeping the method. */
	public void adjust(Payment payment, long openRefunds, long amount, Instant now) {
		adjust(payment, openRefunds, amount, this.method, now);
	}

	/**
	 * A new amount and/or method while {@code REQUESTED} (Decision G6: keep part of the money back; BK9: the method too).
	 * The amount may use the refundable amount besides its own share.
	 * @param openRefunds the sum of the Payment's open Refunds, this one included, read under the Payment lock
	 * @throws DomainException {@code REFUND_INVALID_TRANSITION} unless {@code REQUESTED};
	 * {@code REFUND_AMOUNT_EXCEEDS_REFUNDABLE} when {@code amount} does not fit
	 */
	public void adjust(Payment payment, long openRefunds, long amount, RefundMethod method, Instant now) {
		if (amount <= 0) {
			throw new IllegalArgumentException("A refund is positive: " + amount);
		}
		requireRequested("adjusted");
		long refundable = payment.refundableAmount(openRefunds - this.amount);
		if (amount > refundable) {
			throw new RefundAmountExceedsRefundableException(payment.getId(), refundable, amount);
		}
		this.amount = amount;
		this.method = method;
		this.updatedAt = now;
	}

	/**
	 * Staff start paying it back (Decision BK7): {@code APPROVED} → {@code PROCESSING}; still open.
	 * @throws DomainException {@code REFUND_INVALID_TRANSITION} unless {@code APPROVED}
	 */
	public void startProcessing(Instant now) {
		requireStatus(RefundStatus.APPROVED, "processed");
		this.status = RefundStatus.PROCESSING;
		this.processingStartedAt = now;
		this.updatedAt = now;
	}

	/**
	 * The money went back (Payment §9.9): {@code PROCESSING} → {@code COMPLETED}, the only step that adds to the
	 * Payment's refunded amount and moves its settlement (Decision BK6).
	 * @param payment its Payment, locked by the caller
	 * @param evidenceObjectId the Staff's proof, checked by the caller (Decision BK7)
	 * @throws DomainException {@code REFUND_INVALID_TRANSITION} unless {@code PROCESSING}
	 */
	public void complete(Payment payment, String providerReference, UUID evidenceObjectId, Instant now) {
		if (!payment.getId().equals(this.paymentId)) {
			throw new IllegalArgumentException("Refund " + this.id + " is not of Payment " + payment.getId());
		}
		requireStatus(RefundStatus.PROCESSING, "completed");
		payment.refundCompleted(this.amount, now);
		this.status = RefundStatus.COMPLETED;
		this.providerReference = providerReference;
		this.evidenceObjectId = evidenceObjectId;
		this.completedAt = now;
		this.updatedAt = now;
	}

	/**
	 * Paying back did not work (Decision BK7): {@code PROCESSING} → {@code FAILED}, final; its amount is refundable
	 * again. The reason is kept for Staff after a reload (BE #203).
	 * @param reason why, checked and trimmed by the caller (≤ {@link #REASON_TEXT_MAX})
	 * @throws DomainException {@code REFUND_INVALID_TRANSITION} unless {@code PROCESSING}
	 */
	public void fail(String reason, Instant now) {
		requireStatus(RefundStatus.PROCESSING, "failed");
		this.status = RefundStatus.FAILED;
		this.failReason = reason;
		this.updatedAt = now;
	}

	/** Whether {@code userId} asked for it (Decision G7 self-approval); never for a Refund the system made. */
	public boolean isRequestedBy(UUID userId) {
		return this.requestedByUserId != null && this.requestedByUserId.equals(userId);
	}

	/** Asked for by the system when its Order was cancelled (Decision G6): no requesting user. */
	public boolean isSystemRequested() {
		return this.requestedByUserId == null;
	}

	private void requireRequested(String what) {
		requireStatus(RefundStatus.REQUESTED, what);
	}

	private void requireStatus(RefundStatus expected, String what) {
		if (this.status != expected) {
			throw new DomainException(PaymentErrorCode.REFUND_INVALID_TRANSITION,
					"Refund " + this.id + " is " + this.status + " and cannot be " + what);
		}
	}

	@Override
	public UUID getId() {
		return this.id;
	}

	@Override
	public boolean isNew() {
		return this.isNew;
	}

	@PostPersist
	@PostLoad
	void markNotNew() {
		this.isNew = false;
	}

	public UUID getPaymentId() {
		return this.paymentId;
	}

	public String getRefundCode() {
		return this.refundCode;
	}

	public long getAmount() {
		return this.amount;
	}

	public RefundStatus getStatus() {
		return this.status;
	}

	public RefundMethod getMethod() {
		return this.method;
	}

	public String getReasonCode() {
		return this.reasonCode;
	}

	public String getReasonText() {
		return this.reasonText;
	}

	public String getProviderReference() {
		return this.providerReference;
	}

	public UUID getEvidenceObjectId() {
		return this.evidenceObjectId;
	}

	public UUID getRequestedByUserId() {
		return this.requestedByUserId;
	}

	public UUID getApprovedByUserId() {
		return this.approvedByUserId;
	}

	public Instant getApprovedAt() {
		return this.approvedAt;
	}

	public Instant getProcessingStartedAt() {
		return this.processingStartedAt;
	}

	public String getFailReason() {
		return this.failReason;
	}

	public Instant getCompletedAt() {
		return this.completedAt;
	}

	public Instant getCreatedAt() {
		return this.createdAt;
	}

	public Instant getUpdatedAt() {
		return this.updatedAt;
	}

}
