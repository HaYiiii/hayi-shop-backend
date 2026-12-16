package vn.hayi.shop.storage.infrastructure;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import vn.hayi.shop.platform.jobs.Jobs;
import vn.hayi.shop.storage.application.StorageCleanup;

/**
 * Schedules Orphan File Cleanup and Storage Deletion Cleanup (Outbox/Jobs §20.8, Decision W7, BE #166), each hourly
 * under its own lock. Off with {@code hayi.jobs.enabled=false}, as in tests, which call {@link StorageCleanup}.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "hayi.jobs.enabled", havingValue = "true", matchIfMissing = true)
class StorageCleanupJobs {

	static final String ORPHAN_LOCK = "orphan-file-cleanup";

	static final String DELETION_LOCK = "storage-deletion-cleanup";

	static final Duration LOCK_AT_MOST_FOR = Duration.ofMinutes(30);

	private static final Logger LOG = LoggerFactory.getLogger(StorageCleanupJobs.class);

	private final StorageCleanup cleanup;

	private final Jobs jobs;

	StorageCleanupJobs(StorageCleanup cleanup, Jobs jobs) {
		this.cleanup = cleanup;
		this.jobs = jobs;
	}

	@Scheduled(fixedDelayString = "${hayi.jobs.orphan-file-cleanup.interval:1h}",
			initialDelayString = "${hayi.jobs.orphan-file-cleanup.initial-delay:10m}")
	void orphans() {
		this.jobs.run(ORPHAN_LOCK, LOCK_AT_MOST_FOR, () -> log("Orphan file cleanup", this.cleanup.cleanOrphans()));
	}

	@Scheduled(fixedDelayString = "${hayi.jobs.storage-deletion-cleanup.interval:1h}",
			initialDelayString = "${hayi.jobs.storage-deletion-cleanup.initial-delay:20m}")
	void archived() {
		this.jobs.run(DELETION_LOCK, LOCK_AT_MOST_FOR,
				() -> log("Storage deletion cleanup", this.cleanup.purgeArchived()));
	}

	private static void log(String job, StorageCleanup.Result result) {
		if (result.marked() > 0 || result.deleted() > 0 || result.failed() > 0) {
			LOG.info("{}: {} marked, {} deleted, {} kept after a provider error", job, result.marked(),
					result.deleted(), result.failed());
		}
	}

}
