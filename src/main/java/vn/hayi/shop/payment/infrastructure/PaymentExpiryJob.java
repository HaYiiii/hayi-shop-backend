package vn.hayi.shop.payment.infrastructure;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import vn.hayi.shop.payment.application.PaymentExpiryService;
import vn.hayi.shop.platform.jobs.Jobs;

/**
 * Schedules Payment Expiry (Outbox/Jobs §20.8, BE #164) every minute under the lock {@value #LOCK}: the framework owns
 * the schedule, {@link PaymentExpiryService} the rule. Off with {@code hayi.jobs.enabled=false}, as in tests, which
 * call the service themselves.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "hayi.jobs.enabled", havingValue = "true", matchIfMissing = true)
class PaymentExpiryJob {

	static final String LOCK = "payment-expiry";

	/** Far above one run (batches of short transactions), short enough that a dead instance blocks little. */
	static final Duration LOCK_AT_MOST_FOR = Duration.ofMinutes(10);

	private static final Logger LOG = LoggerFactory.getLogger(PaymentExpiryJob.class);

	private final PaymentExpiryService expiry;

	private final Jobs jobs;

	PaymentExpiryJob(PaymentExpiryService expiry, Jobs jobs) {
		this.expiry = expiry;
		this.jobs = jobs;
	}

	@Scheduled(fixedDelayString = "${hayi.jobs.payment-expiry.interval:1m}",
			initialDelayString = "${hayi.jobs.payment-expiry.initial-delay:1m}")
	void run() {
		this.jobs.run(LOCK, LOCK_AT_MOST_FOR, () -> {
			PaymentExpiryService.Result result = this.expiry.run();
			if (result.transactionsExpired() > 0 || result.paymentsFlagged() > 0) {
				LOG.info("Payment expiry: {} transaction(s) expired, {} payment(s) flagged for review",
						result.transactionsExpired(), result.paymentsFlagged());
			}
		});
	}

}
