package vn.hayi.shop.promotion.domain;

import java.time.Instant;
import java.util.Locale;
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
import jakarta.persistence.Version;

import org.springframework.data.domain.Persistable;

import vn.hayi.shop.shared.id.UuidV7;

/**
 * One code that activates a {@code COUPON} Promotion (Promotion §10.2, ERD 10). Stored in upper case, unique across
 * every Promotion, so a code is matched with case ignored.
 */
@Entity
@Table(name = "prm_coupon_code")
public class CouponCode implements Persistable<UUID> {

	public enum Status {

		ACTIVE, DISABLED, EXHAUSTED

	}

	@Id
	private UUID id;

	@Column(updatable = false)
	private UUID promotionId;

	@Column(updatable = false)
	private String code;

	@Enumerated(EnumType.STRING)
	private Status status;

	/** A personal voucher of Loyalty (S16); {@code null} for codes made here. */
	private UUID assignedCustomerId;

	/** {@code null}: the limits of the Promotion apply. */
	private Integer maxRedemptions;

	private int redeemedCount;

	private Instant validUntil;

	@Column(updatable = false)
	private Instant createdAt;

	private Instant updatedAt;

	@Version
	private long version;

	/** Its id is made here: without this, {@code save} merges and reads each new code first (BE #275). */
	@Transient
	private boolean isNew;

	protected CouponCode() {
	}

	public static CouponCode issue(UUID promotionId, String code, Instant now) {
		CouponCode coupon = new CouponCode();
		coupon.id = UuidV7.generate();
		coupon.promotionId = promotionId;
		coupon.code = normalize(code);
		coupon.status = Status.ACTIVE;
		coupon.createdAt = now;
		coupon.updatedAt = now;
		coupon.isNew = true;
		return coupon;
	}

	/** The stored form of a code: upper case (ERD 10). */
	public static String normalize(String code) {
		return code.strip().toUpperCase(Locale.ROOT);
	}

	/** @return {@code false} when already disabled: disabling again changes nothing */
	public boolean disable(Instant now) {
		if (this.status == Status.DISABLED) {
			return false;
		}
		this.status = Status.DISABLED;
		this.updatedAt = now;
		return true;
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

	@Override
	public UUID getId() {
		return this.id;
	}

	public UUID getPromotionId() {
		return this.promotionId;
	}

	public String getCode() {
		return this.code;
	}

	public Status getStatus() {
		return this.status;
	}

	public UUID getAssignedCustomerId() {
		return this.assignedCustomerId;
	}

	public Integer getMaxRedemptions() {
		return this.maxRedemptions;
	}

	public int getRedeemedCount() {
		return this.redeemedCount;
	}

	public Instant getValidUntil() {
		return this.validUntil;
	}

	public Instant getCreatedAt() {
		return this.createdAt;
	}

	public Instant getUpdatedAt() {
		return this.updatedAt;
	}

	public long getVersion() {
		return this.version;
	}

}
