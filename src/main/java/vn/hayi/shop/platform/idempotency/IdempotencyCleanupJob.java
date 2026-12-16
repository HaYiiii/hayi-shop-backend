package vn.hayi.shop.platform.idempotency;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import vn.hayi.shop.platform.jobs.Jobs;

/**
 * Hourly cleanup of expired idempotency records (Decision AY3) under the lock {@value #LOCK}. Off with
 * {@code hayi.jobs.enabled=false}, as in tests, which call {@link IdempotencyCleanup} themselves.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "hayi.jobs.enabled", havingValue = "true", matchIfMissing = true)
class IdempotencyCleanupJob {

	static final String LOCK = "idempotency-cleanup";

	private static final Logger LOG = LoggerFactory.getLogger(IdempotencyCleanupJob.class);

	private final IdempotencyCleanup cleanup;

	private final Jobs jobs;

	IdempotencyCleanupJob(IdempotencyCleanup cleanup, Jobs jobs) {
		this.cleanup = cleanup;
		this.jobs = jobs;
	}

	@Scheduled(fixedDelayString = "${hayi.jobs.idempotency-cleanup.interval:1h}",
			initialDelayString = "${hayi.jobs.idempotency-cleanup.initial-delay:5m}")
	void run() {
		this.jobs.run(LOCK, Duration.ofMinutes(30), () -> {
			int deleted = this.cleanup.deleteExpired();
			if (deleted > 0) {
				LOG.info("Deleted {} expired idempotency records", deleted);
			}
		});
	}

}
