package vn.hayi.shop.payment.application;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.random.RandomGenerator;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import vn.hayi.shop.payment.api.CustomerPayments;
import vn.hayi.shop.payment.domain.Payment;
import vn.hayi.shop.payment.domain.PaymentErrorCode;
import vn.hayi.shop.payment.domain.PaymentMethod;
import vn.hayi.shop.payment.domain.PaymentMethodRules;
import vn.hayi.shop.payment.domain.PaymentRepository;
import vn.hayi.shop.payment.domain.PaymentTransaction;
import vn.hayi.shop.payment.domain.PaymentTransactionRepository;
import vn.hayi.shop.payment.domain.QrReceiver;
import vn.hayi.shop.payment.domain.RefundRepository;
import vn.hayi.shop.payment.domain.TransactionStatus;
import vn.hayi.shop.payment.domain.VietQrBank;
import vn.hayi.shop.payment.domain.VietQrPayload;
import vn.hayi.shop.payment.infrastructure.QrCodePng;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.error.RuleViolationsException.Violation;
import vn.hayi.shop.storage.api.StoredObjectInfo;
import vn.hayi.shop.storage.api.StoredObjects;

/**
 * The Customer's Payment and its VietQR transfers (API 05 §1–§2, BE #159). The QR pays into the Branch's receiver as
 * configured now; the transfer content is the transaction's unique code, which Staff reconcile by (Payment §9.7).
 */
@Service
class CustomerPaymentService implements CustomerPayments {

	/** Base32 without I, L, O, U (as Order codes, ERD README O1). */
	private static final char[] CODE_ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();

	private static final String CODE_PREFIX = "HYPAY";

	private static final int CODE_RANDOM_LENGTH = 8;

	private final PaymentRepository payments;

	private final PaymentTransactionRepository transactions;

	private final PaymentMethodConfigService configs;

	private final RefundRepository refunds;

	private final StoredObjects storedObjects;

	private final Clock clock;

	private final RandomGenerator random = new SecureRandom();

	CustomerPaymentService(PaymentRepository payments, PaymentTransactionRepository transactions,
			PaymentMethodConfigService configs, RefundRepository refunds, StoredObjects storedObjects, Clock clock) {
		this.payments = payments;
		this.transactions = transactions;
		this.refunds = refunds;
		this.configs = configs;
		this.storedObjects = storedObjects;
		this.clock = clock;
	}

	@Override
	@Transactional(readOnly = true)
	public PaymentDetail ofOrder(UUID orderId) {
		Payment payment = this.payments.findByOrderId(orderId)
			.orElseThrow(() -> new IllegalStateException("Order " + orderId + " has no Payment"));
		List<Transaction> attempts = this.transactions.findByPaymentIdOrderByCreatedAtAscIdAsc(payment.getId())
			.stream()
			.map(t -> new Transaction(t.getId(), t.getTransactionCode(), t.getMethod().name(), t.getAmount(),
					t.getStatus().name(), t.getCustomerReportedAt(), t.getVerifiedAt(), t.getExpiresAt()))
			.toList();
		return new PaymentDetail(payment.getId(), payment.getPaymentMethod().name(),
				payment.getPrepaymentRequirement(), payment.getPayableAmount(), payment.getRequiredPrepaymentAmount(),
				payment.getPaidAmount(), payment.getRefundedAmount(),
				payment.getPaidAmount() - payment.getRefundedAmount(), payment.getOutstandingAmount(),
				payment.getSettlementStatus().name(), payment.getWorkflowState(), payment.getPaymentDueAt(), attempts,
				this.refunds.findByPaymentIdOrderByCreatedAtAscIdAsc(payment.getId())
					.stream()
					.map(r -> new CustomerRefund(r.getId(), r.getRefundCode(), r.getAmount(), r.getStatus().name(),
							r.getMethod().name(), r.getCreatedAt(), r.getCompletedAt()))
					.toList(),
				payment.getVersion());
	}

	/**
	 * Runs in the caller's transaction, which must be {@code READ_COMMITTED}: after waiting for the Payment lock, the
	 * transactions read must include the one another request just committed.
	 */
	@Override
	@Transactional
	public QrTransfer requestQr(UUID orderId) {
		Instant now = this.clock.instant();
		Payment payment = this.payments.lockByOrderId(orderId)
			.orElseThrow(() -> new IllegalStateException("Order " + orderId + " has no Payment"));
		// Checked before an open transaction is answered: in review there is no QR at all (Decision BD2).
		long amount = payment.qrAmountDue(now);
		PaymentMethodRules rules = this.configs.rulesInForce(payment.getBranchId())
			.get(PaymentMethod.MANUAL_QR_TRANSFER);
		Receiver receiver = receiver(rules.qrReceiver(), payment);
		List<PaymentTransaction> existing = this.transactions
			.findByPaymentIdOrderByCreatedAtAscIdAsc(payment.getId());
		// A reported transfer waits for Staff: no new QR until they verify it (Decision BG7).
		if (existing.stream().anyMatch(transaction -> transaction.getStatus() == TransactionStatus.CUSTOMER_REPORTED)) {
			throw new DomainException(PaymentErrorCode.PAYMENT_TRANSACTION_INVALID_STATE,
					"Payment " + payment.getId() + " has a reported transfer waiting for Staff");
		}
		Optional<PaymentTransaction> open = existing.stream()
			.filter(transaction -> transaction.isOpenAt(now))
			.reduce((first, second) -> second);
		if (open.isPresent()) {
			return transfer(false, open.get(), receiver);
		}
		existing.forEach(transaction -> {
			if (transaction.expireIfLapsed(now)) {
				this.transactions.save(transaction);
			}
		});
		if (rules.transactionTtlMinutes() == null) {
			throw new DomainException(PaymentErrorCode.PAYMENT_METHOD_NOT_AVAILABLE,
					"Branch " + payment.getBranchId() + " has no QR transaction time set");
		}
		PaymentTransaction created = this.transactions.save(PaymentTransaction.qr(payment.getId(), newCode(), amount,
				now.plus(Duration.ofMinutes(rules.transactionTtlMinutes())), now));
		return transfer(true, created, receiver);
	}

	/** Runs {@code READ_COMMITTED} in the caller's transaction, as {@link #requestQr}. */
	@Override
	@Transactional
	public PaymentDetail reportTransferred(UUID orderId, UUID transactionId, UUID evidenceObjectId, UUID userId) {
		Instant now = this.clock.instant();
		Payment payment = this.payments.lockByOrderId(orderId)
			.orElseThrow(() -> new IllegalStateException("Order " + orderId + " has no Payment"));
		PaymentTransaction transaction = this.transactions.findByIdAndPaymentId(transactionId, payment.getId())
			.filter(found -> found.getMethod() == PaymentMethod.MANUAL_QR_TRANSFER)
			.orElseThrow(() -> new DomainException(PaymentErrorCode.PAYMENT_TRANSACTION_NOT_FOUND,
					"No QR transaction " + transactionId + " of Order " + orderId));
		if (evidenceObjectId != null) {
			requireOwnEvidence(evidenceObjectId, userId);
		}
		boolean paymentChanged = payment.transferReported(now);
		if (transaction.reportTransferred(evidenceObjectId, now)) {
			this.transactions.save(transaction);
		}
		if (paymentChanged) {
			this.payments.save(payment);
		}
		return ofOrder(orderId);
	}

	/**
	 * Unknown, someone else's, not evidence, or not {@code ACTIVE}: one answer, so nothing leaks. Read under a shared
	 * lock until the link commits, so the unlinked-evidence cleanup cannot remove it in between (BE #182).
	 */
	private void requireOwnEvidence(UUID evidenceObjectId, UUID userId) {
		boolean usable = this.storedObjects.findForUse(evidenceObjectId)
			.filter(info -> userId.equals(info.uploadedByUserId()))
			.filter(info -> info.purpose() == StoredObjectInfo.Purpose.PAYMENT_EVIDENCE)
			.filter(StoredObjectInfo::isActive)
			.isPresent();
		if (!usable) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new Violation("evidenceObjectId", "NOT_USABLE")));
		}
	}

	@Override
	@Transactional(readOnly = true)
	public byte[] qrImage(UUID orderId, UUID transactionId) {
		Payment payment = this.payments.findByOrderId(orderId)
			.orElseThrow(() -> new IllegalStateException("Order " + orderId + " has no Payment"));
		PaymentTransaction transaction = this.transactions.findByIdAndPaymentId(transactionId, payment.getId())
			.filter(found -> found.getMethod() == PaymentMethod.MANUAL_QR_TRANSFER)
			.orElseThrow(() -> new DomainException(PaymentErrorCode.PAYMENT_TRANSACTION_NOT_FOUND,
					"No QR transaction " + transactionId + " of Order " + orderId));
		if (!transaction.isOpenAt(this.clock.instant())) {
			// An expired or closed QR is never shown again: it would pay into today's receiver (Decision BF4).
			throw new DomainException(PaymentErrorCode.PAYMENT_TRANSACTION_INVALID_STATE,
					"QR transaction " + transactionId + " is " + transaction.getStatus() + " or past its expiry");
		}
		Receiver receiver = receiver(this.configs.rulesInForce(payment.getBranchId())
			.get(PaymentMethod.MANUAL_QR_TRANSFER)
			.qrReceiver(), payment);
		return QrCodePng.of(payload(receiver, transaction));
	}

	/** @throws DomainException {@code PAYMENT_METHOD_NOT_AVAILABLE} without a receiver at a VietQR bank */
	private static Receiver receiver(QrReceiver receiver, Payment payment) {
		Optional<VietQrBank> bank = Optional.ofNullable(receiver).flatMap(found -> VietQrBank.of(found.bankCode()));
		if (bank.isEmpty()) {
			throw new DomainException(PaymentErrorCode.PAYMENT_METHOD_NOT_AVAILABLE,
					"Branch " + payment.getBranchId() + " has no QR receiver at a VietQR bank");
		}
		return new Receiver(bank.get().code(), bank.get().displayName(), receiver.accountNo(),
				receiver.accountName());
	}

	private static QrTransfer transfer(boolean created, PaymentTransaction transaction, Receiver receiver) {
		return new QrTransfer(created, transaction.getId(), transaction.getTransactionCode(), transaction.getAmount(),
				transaction.getExpiresAt(), receiver, transaction.getTransactionCode(),
				payload(receiver, transaction));
	}

	private static String payload(Receiver receiver, PaymentTransaction transaction) {
		return VietQrPayload.transfer(VietQrBank.of(receiver.bankCode()).orElseThrow(), receiver.accountNo(),
				transaction.getAmount(), transaction.getTransactionCode());
	}

	/** {@code HYPAY} + 8 random base32 characters: 2^40 codes, unique by key (ERD 09). */
	private String newCode() {
		StringBuilder code = new StringBuilder(CODE_PREFIX);
		for (int i = 0; i < CODE_RANDOM_LENGTH; i++) {
			code.append(CODE_ALPHABET[this.random.nextInt(CODE_ALPHABET.length)]);
		}
		return code.toString();
	}

}
