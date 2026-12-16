package vn.hayi.shop.payment.domain;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;

import org.springframework.data.domain.Persistable;

import vn.hayi.shop.shared.id.UuidV7;

/**
 * A Staff hold on a Payment (Payment §9.8, API 05 §3.3, Decision BJ4): while active it pauses the review auto-cancel; it
 * never moves {@code review_expires_at}. Active = not released and {@code held_until} still ahead. Changed only while
 * its Payment is locked.
 */
@Entity
@Table(name = "pay_payment_hold")
public class PaymentHold implements Persistable<UUID> {

	/** ERD 09: {@code reason VARCHAR(500)}. */
	public static final int REASON_MAX = 500;

	@Id
	private UUID id;

	@Column(updatable = false)
	private UUID paymentId;

	@Column(updatable = false)
	private String reason;

	@Column(updatable = false)
	private UUID heldByUserId;

	@Column(updatable = false)
	private Instant heldUntil;

	private Instant releasedAt;

	private UUID releasedByUserId;

	@Column(updatable = false)
	private Instant createdAt;

	@Transient
	private boolean isNew;

	protected PaymentHold() {
	}

	/** A hold until {@code heldUntil}; the caller has checked the reason and that {@code heldUntil} is after now. */
	public static PaymentHold place(UUID paymentId, String reason, Instant heldUntil, UUID userId, Instant now) {
		PaymentHold hold = new PaymentHold();
		hold.id = UuidV7.generate();
		hold.paymentId = paymentId;
		hold.reason = reason;
		hold.heldUntil = heldUntil;
		hold.heldByUserId = userId;
		hold.createdAt = now;
		hold.isNew = true;
		return hold;
	}

	public boolean isActiveAt(Instant now) {
		return this.releasedAt == null && this.heldUntil.isAfter(now);
	}

	/**
	 * Decision BJ6: an active hold ends now; one already released or past {@code heldUntil} stays as it is.
	 * @return whether the hold changed
	 */
	public boolean release(UUID userId, Instant now) {
		if (!isActiveAt(now)) {
			return false;
		}
		this.releasedAt = now;
		this.releasedByUserId = userId;
		return true;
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

	public String getReason() {
		return this.reason;
	}

	public UUID getHeldByUserId() {
		return this.heldByUserId;
	}

	public Instant getHeldUntil() {
		return this.heldUntil;
	}

	public Instant getReleasedAt() {
		return this.releasedAt;
	}

	public Instant getCreatedAt() {
		return this.createdAt;
	}

}
