package vn.hayi.shop.payment.infrastructure;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import vn.hayi.shop.payment.application.PaymentReviewAutoCancelService;
import vn.hayi.shop.platform.jobs.Jobs;

/**
 * Schedules Payment Review Auto-cancel (Outbox/Jobs §20.8, BE #165) every minute under the lock {@value #LOCK}. Off
 * with {@code hayi.jobs.enabled=false}, as in tests, which call the service themselves.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "hayi.jobs.enabled", havingValue = "true", matchIfMissing = true)
class PaymentReviewAutoCancelJob {

	static final String LOCK = "payment-review-auto-cancel";

	static final Duration LOCK_AT_MOST_FOR = Duration.ofMinutes(10);

	private static final Logger LOG = LoggerFactory.getLogger(PaymentReviewAutoCancelJob.class);

	private final PaymentReviewAutoCancelService autoCancel;

	private final Jobs jobs;

	PaymentReviewAutoCancelJob(PaymentReviewAutoCancelService autoCancel, Jobs jobs) {
		this.autoCancel = autoCancel;
		this.jobs = jobs;
	}

	@Scheduled(fixedDelayString = "${hayi.jobs.payment-review-auto-cancel.interval:1m}",
			initialDelayString = "${hayi.jobs.payment-review-auto-cancel.initial-delay:1m}")
	void run() {
		this.jobs.run(LOCK, LOCK_AT_MOST_FOR, () -> {
			int requested = this.autoCancel.run();
			if (requested > 0) {
				LOG.info("Payment review auto-cancel: {} Order cancellation(s) requested", requested);
			}
		});
	}

}
