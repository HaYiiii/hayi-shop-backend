package vn.hayi.shop.promotion.domain;

import java.time.Instant;
import java.util.Comparator;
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

	/**
	 * The order of the unique key on stored codes ({@code utf8mb4_0900_ai_ci}, ERD 10): {@code _}, then {@code -}, then
	 * digits, then letters, a shorter prefix first. Java's own String order differs on {@code _} and {@code -}.
	 * Inserting a batch in this order takes its unique-key locks in the same order as any other batch, so two
	 * requests sharing codes cannot deadlock (BE #275). Only for normalized codes ({@code [A-Z0-9_-]}).
	 */
	public static final Comparator<String> INDEX_ORDER = (left, right) -> {
		int shared = Math.min(left.length(), right.length());
		for (int i = 0; i < shared; i++) {
			int byRank = Integer.compare(rank(left.charAt(i)), rank(right.charAt(i)));
			if (byRank != 0) {
				return byRank;
			}
		}
		return Integer.compare(left.length(), right.length());
	};

	private static int rank(char c) {
		return switch (c) {
			case '_' -> 0;
			case '-' -> 1;
			default -> (c >= '0' && c <= '9') ? 2 + (c - '0') : 12 + c;
		};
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
