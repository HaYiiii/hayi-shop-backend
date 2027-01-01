package vn.hayi.shop.notification.infrastructure;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import vn.hayi.shop.notification.application.SoldOutDigestService;
import vn.hayi.shop.platform.jobs.Jobs;

/**
 * Runs the sold-out digest check (§14.10, BE #230) every minute under the lock {@value #LOCK}; the digest itself goes
 * out at 09:00 and 21:00 Branch time ({@link SoldOutDigestService}). Off with {@code hayi.jobs.enabled=false}, as in
 * tests, which call the service themselves.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "hayi.jobs.enabled", havingValue = "true", matchIfMissing = true)
class SoldOutDigestJob {

	static final String LOCK = "notification-sold-out-digest";

	static final Duration LOCK_AT_MOST_FOR = Duration.ofMinutes(10);

	private static final Logger LOG = LoggerFactory.getLogger(SoldOutDigestJob.class);

	private final SoldOutDigestService digests;

	private final Jobs jobs;

	SoldOutDigestJob(SoldOutDigestService digests, Jobs jobs) {
		this.digests = digests;
		this.jobs = jobs;
	}

	@Scheduled(fixedDelayString = "${hayi.jobs.notification-sold-out-digest.interval:1m}",
			initialDelayString = "${hayi.jobs.notification-sold-out-digest.initial-delay:1m}")
	void run() {
		this.jobs.run(LOCK, LOCK_AT_MOST_FOR, () -> {
			SoldOutDigestService.Result result = this.digests.run();
			if (result.digests() > 0) {
				LOG.info("Sold-out digest: {} Branch digest(s), {} notice(s)", result.digests(), result.notices());
			}
		});
	}

}
