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
 * One attempt to pay a Payment (Payment §9.4, ERD 09 {@code pay_payment_transaction}). A QR transaction carries the
 * unique {@code transactionCode} the Customer transfers with, and expires on its own clock, apart from the Payment's
 * {@code paymentDueAt} (§9.8). Changed only while its Payment is locked, so it has no version of its own.
 */
@Entity
@Table(name = "pay_payment_transaction")
public class PaymentTransaction implements Persistable<UUID> {

	@Id
	private UUID id;

	@Column(updatable = false)
	private UUID paymentId;

	@Column(updatable = false)
	private String transactionCode;

	@Enumerated(EnumType.STRING)
	@Column(updatable = false)
	private PaymentMethod method;

	@Column(updatable = false)
	private long amount;

	@Enumerated(EnumType.STRING)
	private TransactionStatus status;

	/** The Customer's transfer screenshot or receipt ({@code sto_stored_object}, {@code PRIVATE}). */
	private UUID evidenceObjectId;

	private Instant customerReportedAt;

	private Instant verifiedAt;

	private UUID verifiedByUserId;

	/** What actually arrived, set when Staff verify or collect; {@code amount} keeps what was asked (Decision BI). */
	private Long receivedAmount;

	/** The bank's reference, set when Staff verify (BE #162); unique per method (dedup, Payment §9.7). */
	private String providerReference;

	private String failureReason;

	@Column(updatable = false)
	private Instant expiresAt;

	@Column(updatable = false)
	private Instant createdAt;

	private Instant updatedAt;

	@Transient
	private boolean isNew;

	protected PaymentTransaction() {
	}

	/** A new QR transfer of {@code amount} with {@code code} as transfer content, valid until {@code expiresAt}. */
	public static PaymentTransaction qr(UUID paymentId, String code, long amount, Instant expiresAt, Instant now) {
		PaymentTransaction transaction = new PaymentTransaction();
		transaction.id = UuidV7.generate();
		transaction.paymentId = paymentId;
		transaction.transactionCode = code;
		transaction.method = PaymentMethod.MANUAL_QR_TRANSFER;
		transaction.amount = amount;
		transaction.status = TransactionStatus.CREATED;
		transaction.expiresAt = expiresAt;
		transaction.createdAt = now;
		transaction.updatedAt = now;
		transaction.isNew = true;
		return transaction;
	}

	/** Still waiting for the Customer's transfer and not yet expired. */
	public boolean isOpenAt(Instant now) {
		return this.status == TransactionStatus.CREATED && this.expiresAt != null && now.isBefore(this.expiresAt);
	}

	/**
	 * A payment Staff took at the counter, or a transfer made outside the app QR (API 05 §3.2 collect, Decision BD1):
	 * {@code SUCCEEDED} at once, with nothing to expire.
	 */
	public static PaymentTransaction collected(UUID paymentId, String code, PaymentMethod method, long amount,
			String providerReference, UUID staffUserId, Instant now) {
		PaymentTransaction transaction = new PaymentTransaction();
		transaction.id = UuidV7.generate();
		transaction.paymentId = paymentId;
		transaction.transactionCode = code;
		transaction.method = method;
		transaction.amount = amount;
		transaction.receivedAmount = amount;
		transaction.status = TransactionStatus.SUCCEEDED;
		transaction.providerReference = providerReference;
		transaction.verifiedAt = now;
		transaction.verifiedByUserId = staffUserId;
		transaction.createdAt = now;
		transaction.updatedAt = now;
		transaction.isNew = true;
		return transaction;
	}

	/**
	 * Staff found the transfer in the bank (Payment §9.7): {@code SUCCEEDED} with what arrived. A QR transaction that
	 * was reported, still open, or expired (money that came late is still money, Decision BD1) can be verified.
	 * @throws DomainException {@code PAYMENT_TRANSACTION_INVALID_STATE} otherwise
	 */
	public void verify(long received, String providerReference, UUID staffUserId, Instant now) {
		if (this.method != PaymentMethod.MANUAL_QR_TRANSFER || !(this.status == TransactionStatus.CUSTOMER_REPORTED
				|| this.status == TransactionStatus.CREATED || this.status == TransactionStatus.EXPIRED)) {
			throw settled("verified");
		}
		this.status = TransactionStatus.SUCCEEDED;
		this.receivedAmount = received;
		this.providerReference = providerReference;
		this.verifiedAt = now;
		this.verifiedByUserId = staffUserId;
		this.updatedAt = now;
	}

	/**
	 * Staff found no such transfer: {@code FAILED} with the reason. Only a reported or still open one; the Payment
	 * itself never fails.
	 * @throws DomainException {@code PAYMENT_TRANSACTION_INVALID_STATE} otherwise
	 */
	public void reject(String reason, Instant now) {
		if (!(this.status == TransactionStatus.CUSTOMER_REPORTED || this.status == TransactionStatus.CREATED)) {
			throw settled("rejected");
		}
		this.status = TransactionStatus.FAILED;
		this.failureReason = reason;
		this.updatedAt = now;
	}

	private DomainException settled(String what) {
		return new DomainException(PaymentErrorCode.PAYMENT_TRANSACTION_INVALID_STATE,
				"Transaction " + this.id + " (" + this.method + ", " + this.status + ") cannot be " + what);
	}

	/**
	 * The Customer says they transferred (Payment §9.7): {@code CUSTOMER_REPORTED}, never a payment by itself; Staff
	 * verify it. Reporting again changes nothing, except that evidence sent later is attached when there was none.
	 * @param evidenceObjectId already checked by the caller (the Customer's own {@code ACTIVE} evidence), or
	 * {@code null}
	 * @return whether anything changed
	 * @throws DomainException {@code PAYMENT_TRANSACTION_INVALID_STATE} when it is not open (expired, failed…)
	 */
	public boolean reportTransferred(UUID evidenceObjectId, Instant now) {
		if (this.status == TransactionStatus.CUSTOMER_REPORTED) {
			if (this.evidenceObjectId == null && evidenceObjectId != null) {
				this.evidenceObjectId = evidenceObjectId;
				this.updatedAt = now;
				return true;
			}
			return false;
		}
		if (!isOpenAt(now)) {
			throw new DomainException(PaymentErrorCode.PAYMENT_TRANSACTION_INVALID_STATE,
					"Transaction " + this.id + " is " + this.status + ", expiring " + this.expiresAt);
		}
		this.status = TransactionStatus.CUSTOMER_REPORTED;
		this.customerReportedAt = now;
		this.evidenceObjectId = evidenceObjectId;
		this.updatedAt = now;
		return true;
	}

	/** A {@code CREATED} transaction past {@code expiresAt} becomes {@code EXPIRED} (API 05 §4, Payment Expiry). */
	public boolean expireIfLapsed(Instant now) {
		if (this.status != TransactionStatus.CREATED || this.expiresAt == null || now.isBefore(this.expiresAt)) {
			return false;
		}
		this.status = TransactionStatus.EXPIRED;
		this.updatedAt = now;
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

	public String getTransactionCode() {
		return this.transactionCode;
	}

	public PaymentMethod getMethod() {
		return this.method;
	}

	public long getAmount() {
		return this.amount;
	}

	public TransactionStatus getStatus() {
		return this.status;
	}

	public Instant getCustomerReportedAt() {
		return this.customerReportedAt;
	}

	public UUID getEvidenceObjectId() {
		return this.evidenceObjectId;
	}

	public Long getReceivedAmount() {
		return this.receivedAmount;
	}

	public UUID getVerifiedByUserId() {
		return this.verifiedByUserId;
	}

	public String getProviderReference() {
		return this.providerReference;
	}

	public String getFailureReason() {
		return this.failureReason;
	}

	public Instant getVerifiedAt() {
		return this.verifiedAt;
	}

	public Instant getExpiresAt() {
		return this.expiresAt;
	}

}
