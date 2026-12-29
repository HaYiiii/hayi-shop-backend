package vn.hayi.shop.catalog.infrastructure;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import vn.hayi.shop.catalog.application.SoldOutReopenService;
import vn.hayi.shop.platform.jobs.Jobs;

/**
 * Schedules Sold-out reopen (API 08 §3, BE #217) every minute under the lock {@value #LOCK}: the framework owns the
 * schedule, {@link SoldOutReopenService} the rule. Off with {@code hayi.jobs.enabled=false}, as in tests, which call
 * the service themselves.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "hayi.jobs.enabled", havingValue = "true", matchIfMissing = true)
class SoldOutReopenJob {

	static final String LOCK = "sold-out-reopen";

	/** Far above one run (short transactions), short enough that a dead instance blocks little. */
	static final Duration LOCK_AT_MOST_FOR = Duration.ofMinutes(10);

	private static final Logger LOG = LoggerFactory.getLogger(SoldOutReopenJob.class);

	private final SoldOutReopenService reopen;

	private final Jobs jobs;

	SoldOutReopenJob(SoldOutReopenService reopen, Jobs jobs) {
		this.reopen = reopen;
		this.jobs = jobs;
	}

	@Scheduled(fixedDelayString = "${hayi.jobs.sold-out-reopen.interval:1m}",
			initialDelayString = "${hayi.jobs.sold-out-reopen.initial-delay:1m}")
	void run() {
		this.jobs.run(LOCK, LOCK_AT_MOST_FOR, () -> {
			SoldOutReopenService.Result result = this.reopen.run();
			if (result.products() + result.variants() + result.optionItems() > 0) {
				LOG.info("Sold-out reopen: {} product(s), {} size(s), {} option(s) back", result.products(),
						result.variants(), result.optionItems());
			}
		});
	}

}
