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

	@Id
	private UUID id;

	@Column(updatable = false)
	private UUID paymentId;

	@Column(updatable = false)
	private String refundCode;

	private long amount;

	@Enumerated(EnumType.STRING)
	private RefundStatus status;

	@Enumerated(EnumType.STRING)
	@Column(updatable = false)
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
			throw new DomainException(PaymentErrorCode.REFUND_AMOUNT_EXCEEDS_REFUNDABLE,
					"Refund of " + amount + " exceeds the refundable " + refundable + " of Payment " + payment.getId());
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
