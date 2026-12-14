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
import jakarta.persistence.Version;

import org.springframework.data.domain.Persistable;

import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.shared.scope.BranchOwned;

/**
 * How one Branch takes one payment method (API 05 §3.5, ERD 09 {@code pay_payment_method_config}). The MVP keeps one
 * row per method for every order type ({@code order_type} {@code NULL}). A saved config starts at version 1: version 0
 * is the unsaved default a client creates it from.
 */
@Entity
@Table(name = "pay_payment_method_config")
public class PaymentMethodConfig implements Persistable<UUID>, BranchOwned {

	@Id
	private UUID id;

	@Column(updatable = false)
	private UUID branchId;

	@Enumerated(EnumType.STRING)
	@Column(updatable = false)
	private PaymentMethod method;

	/** {@code null} = every order type; the only value in the MVP. */
	@Column(updatable = false)
	private String orderType;

	@Column(name = "is_enabled")
	private boolean enabled;

	@Enumerated(EnumType.STRING)
	private PrepaymentRequirement prepaymentRequirement;

	@Enumerated(EnumType.STRING)
	private DepositType depositType;

	private Long depositValue;

	private Integer dueMinutes;

	private Integer reviewGraceMinutes;

	private Integer transactionTtlMinutes;

	/** JSON, converted by {@code payment.infrastructure.QrReceiverConverter}. */
	@Column(name = "qr_receiver_info")
	private QrReceiver qrReceiver;

	@Column(updatable = false)
	private Instant createdAt;

	private Instant updatedAt;

	@Version
	private long version;

	@Transient
	private boolean isNew;

	protected PaymentMethodConfig() {
	}

	public static PaymentMethodConfig create(UUID branchId, PaymentMethod method, PaymentMethodRules rules,
			Instant now) {
		PaymentMethodConfig config = new PaymentMethodConfig();
		config.id = UuidV7.generate();
		config.branchId = branchId;
		config.method = method;
		config.apply(rules);
		config.createdAt = now;
		config.updatedAt = now;
		config.version = 1;
		config.isNew = true;
		return config;
	}

	/** Replaces the rules; returns {@code false} when nothing changes, so the version does not move. */
	public boolean replace(PaymentMethodRules rules, Instant now) {
		if (rules.equals(rules())) {
			return false;
		}
		apply(rules);
		this.updatedAt = now;
		return true;
	}

	public PaymentMethodRules rules() {
		Deposit deposit = (this.depositType != null) ? new Deposit(this.depositType, this.depositValue) : null;
		return new PaymentMethodRules(this.enabled, this.prepaymentRequirement, deposit, this.dueMinutes,
				this.reviewGraceMinutes, this.transactionTtlMinutes, this.qrReceiver);
	}

	private void apply(PaymentMethodRules rules) {
		this.enabled = rules.enabled();
		this.prepaymentRequirement = rules.prepaymentRequirement();
		this.depositType = (rules.deposit() != null) ? rules.deposit().type() : null;
		this.depositValue = (rules.deposit() != null) ? rules.deposit().value() : null;
		this.dueMinutes = rules.dueMinutes();
		this.reviewGraceMinutes = rules.reviewGraceMinutes();
		this.transactionTtlMinutes = rules.transactionTtlMinutes();
		this.qrReceiver = rules.qrReceiver();
	}

	@Override
	public UUID getId() {
		return this.id;
	}

	/** Lets Spring Data {@code persist} a new config with its preset version instead of merging it. */
	@Override
	public boolean isNew() {
		return this.isNew;
	}

	@PostPersist
	@PostLoad
	void markPersisted() {
		this.isNew = false;
	}

	@Override
	public UUID getBranchId() {
		return this.branchId;
	}

	public PaymentMethod getMethod() {
		return this.method;
	}

	public long getVersion() {
		return this.version;
	}

}
