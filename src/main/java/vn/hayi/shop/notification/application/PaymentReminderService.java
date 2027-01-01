package vn.hayi.shop.notification.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.stereotype.Service;

import vn.hayi.shop.customer.api.CustomerProfiles;
import vn.hayi.shop.identity.api.StaffRecipients;
import vn.hayi.shop.notification.application.NotificationWriter.NewNotification;
import vn.hayi.shop.order.api.OrderStatuses;
import vn.hayi.shop.payment.api.PaymentReminders;
import vn.hayi.shop.payment.api.PaymentReminders.ExpiringQr;
import vn.hayi.shop.payment.api.PaymentReminders.WaitingTransfer;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.shared.actor.Persona;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * The payment reminders (Decisions BM2, BM3; API 05 §4), both {@code FINANCIAL_CRITICAL} (§14.5, not held by quiet
 * hours, §14.6). The framework runs it every minute under a lock ({@code PaymentReminderJob}); each run reads the
 * Payments as they are now, so a transaction that has moved on gets nothing (§14.9).
 * <ul>
 * <li>{@value #EXPIRING}: the paying Customer, once a QR transaction is within {@link #EXPIRING_LEAD} of its
 * {@code expiresAt}; once per transaction (dedup on transaction + user).</li>
 * <li>{@value #REVIEW_REMINDER}: every Staff with {@code PAYMENT_VERIFY} at the Branch (§14.4), once a reported
 * transfer has waited {@link #REVIEW_AFTER}, unless its Payment is cancelled or refunded; once per reported
 * transfer, so the recipients are those of the first run that reminds, stored together: someone assigned later is not
 * reminded again.</li>
 * </ul>
 */
@Service
public class PaymentReminderService {

	static final String EXPIRING = "PAYMENT_EXPIRING";

	static final String REVIEW_REMINDER = "PAYMENT_REVIEW_REMINDER";

	static final String PRIORITY = "FINANCIAL_CRITICAL";

	static final String SOURCE = "PAYMENT_TRANSACTION";

	/** BM2: 5 minutes before {@code expiresAt}. */
	static final Duration EXPIRING_LEAD = Duration.ofMinutes(5);

	/** BM3: 10 minutes in the queue without action. */
	static final Duration REVIEW_AFTER = Duration.ofMinutes(10);

	/**
	 * How far back a missed review reminder is still sent (after downtime); older transfers are far past any reminder
	 * and the Payment review auto-cancel deals with them.
	 */
	static final Duration REVIEW_LOOKBACK = Duration.ofHours(24);

	private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

	private final PaymentReminders payments;

	private final NotificationWriter writer;

	private final NotificationStore store;

	private final CustomerProfiles customers;

	private final StaffRecipients staff;

	private final OrderStatuses orders;

	private final Clock clock;

	PaymentReminderService(PaymentReminders payments, NotificationWriter writer, NotificationStore store,
			CustomerProfiles customers, StaffRecipients staff, OrderStatuses orders, Clock clock) {
		this.payments = payments;
		this.writer = writer;
		this.store = store;
		this.customers = customers;
		this.staff = staff;
		this.orders = orders;
		this.clock = clock;
	}

	/** What one run created. */
	public record Result(int expiringSent, int reviewRemindersSent) {
	}

	public Result run() {
		Instant now = this.clock.instant();
		return new Result(remindExpiring(now), remindReview(now));
	}

	private int remindExpiring(Instant now) {
		int sent = 0;
		for (ExpiringQr qr : this.payments.qrExpiring(now, now.plus(EXPIRING_LEAD))) {
			UUID userId = this.customers.userIdOf(qr.customerId()).orElse(null);
			if (userId == null) {
				continue; // no Customer user to tell
			}
			Map<String, String> values = values(qr.orderId(), qr.amount());
			values.put("expiresAt", time(qr.expiresAt()));
			if (this.writer.notify(new NewNotification(EXPIRING, PRIORITY, userId, Persona.CUSTOMER,
					Channel.customer(qr.customerId()), qr.branchId(), SOURCE, qr.transactionId(),
					key(EXPIRING, qr.transactionId(), userId), Map.copyOf(values), "/orders/" + qr.orderId()))
				.isPresent()) {
				sent++;
			}
		}
		return sent;
	}

	private int remindReview(Instant now) {
		Instant due = now.minus(REVIEW_AFTER);
		Map<UUID, Set<UUID>> recipientsByBranch = new HashMap<>();
		int sent = 0;
		for (WaitingTransfer transfer : this.payments.reportedWaiting(due.minus(REVIEW_LOOKBACK), due)) {
			if (this.store.exists(REVIEW_REMINDER, SOURCE, transfer.transactionId())) {
				continue; // this queue entry was reminded already
			}
			Map<String, String> values = values(transfer.orderId(), transfer.amount());
			values.put("reportedAt", time(transfer.reportedAt()));
			Set<UUID> recipients = recipientsByBranch.computeIfAbsent(transfer.branchId(),
					branchId -> this.staff.withPermissionAt(Permission.PAYMENT_VERIFY, branchId));
			// all of one transfer's recipients at once: exists() above must never see half of them
			sent += this.writer.notifyAll(recipients.stream()
				.map(userId -> new NewNotification(REVIEW_REMINDER, PRIORITY, userId, Persona.STAFF,
						Channel.staffUser(userId), transfer.branchId(), SOURCE, transfer.transactionId(),
						key(REVIEW_REMINDER, transfer.transactionId(), userId), Map.copyOf(values),
						"/branches/" + transfer.branchId() + "/payments/" + transfer.paymentId()))
				.toList());
		}
		return sent;
	}

	private Map<String, String> values(UUID orderId, long amount) {
		Map<String, String> values = new HashMap<>();
		values.put("orderCode", this.orders.codeOf(orderId).orElse(""));
		values.put("amount", money(amount));
		return values;
	}

	private static String key(String type, UUID transactionId, UUID userId) {
		return type + "|" + SOURCE + "|" + transactionId + "|" + userId;
	}

	/** {@code 115.000 ₫}: VND with dot thousands separators (D3m). */
	static String money(long amount) {
		return String.format(Locale.ROOT, "%,d", amount).replace(',', '.') + " ₫";
	}

	/** {@code HH:mm} in the Branch's time. */
	private static String time(Instant instant) {
		return instant.atZone(BranchTime.DEFAULT_ZONE).format(HH_MM);
	}

}
