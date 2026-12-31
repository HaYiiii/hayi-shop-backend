package vn.hayi.shop.notification.infrastructure;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import vn.hayi.shop.notification.application.QuietHoursRelease;
import vn.hayi.shop.platform.jobs.Jobs;

/**
 * Schedules {@link QuietHoursRelease} (§14.6, BE #228) every minute under the lock {@value #LOCK}: a notification held
 * by quiet hours shows up at most about one interval after they end. Off with {@code hayi.jobs.enabled=false}, as in
 * tests, which call the service themselves.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "hayi.jobs.enabled", havingValue = "true", matchIfMissing = true)
class QuietHoursReleaseJob {

	static final String LOCK = "notification-quiet-hours-release";

	/** Far above one run (short transactions), short enough that a dead instance blocks little. */
	static final Duration LOCK_AT_MOST_FOR = Duration.ofMinutes(10);

	private static final Logger LOG = LoggerFactory.getLogger(QuietHoursReleaseJob.class);

	private final QuietHoursRelease release;

	private final Jobs jobs;

	QuietHoursReleaseJob(QuietHoursRelease release, Jobs jobs) {
		this.release = release;
		this.jobs = jobs;
	}

	@Scheduled(fixedDelayString = "${hayi.jobs.notification-quiet-hours-release.interval:1m}",
			initialDelayString = "${hayi.jobs.notification-quiet-hours-release.initial-delay:1m}")
	void run() {
		this.jobs.run(LOCK, LOCK_AT_MOST_FOR, () -> {
			int released = this.release.run();
			if (released > 0) {
				LOG.info("Quiet hours over: {} notification(s) let out", released);
			}
		});
	}

}
