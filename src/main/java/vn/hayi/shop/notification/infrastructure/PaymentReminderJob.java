package vn.hayi.shop.notification.infrastructure;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import vn.hayi.shop.notification.application.PaymentReminderService;
import vn.hayi.shop.platform.jobs.Jobs;

/**
 * Schedules the payment reminders (BM2, BM3, BE #229) every minute under the lock {@value #LOCK}: the framework owns
 * the schedule, {@link PaymentReminderService} the rule. Off with {@code hayi.jobs.enabled=false}, as in tests, which
 * call the service themselves.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "hayi.jobs.enabled", havingValue = "true", matchIfMissing = true)
class PaymentReminderJob {

	static final String LOCK = "notification-payment-reminders";

	/** Far above one run, short enough that a dead instance blocks little. */
	static final Duration LOCK_AT_MOST_FOR = Duration.ofMinutes(10);

	private static final Logger LOG = LoggerFactory.getLogger(PaymentReminderJob.class);

	private final PaymentReminderService reminders;

	private final Jobs jobs;

	PaymentReminderJob(PaymentReminderService reminders, Jobs jobs) {
		this.reminders = reminders;
		this.jobs = jobs;
	}

	@Scheduled(fixedDelayString = "${hayi.jobs.notification-payment-reminders.interval:1m}",
			initialDelayString = "${hayi.jobs.notification-payment-reminders.initial-delay:1m}")
	void run() {
		this.jobs.run(LOCK, LOCK_AT_MOST_FOR, () -> {
			PaymentReminderService.Result result = this.reminders.run();
			if (result.expiringSent() > 0 || result.reviewRemindersSent() > 0) {
				LOG.info("Payment reminders: {} QR expiring, {} review reminder(s)", result.expiringSent(),
						result.reviewRemindersSent());
			}
		});
	}

}
