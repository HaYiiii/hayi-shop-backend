package vn.hayi.shop.platform.jobs;

import java.time.Duration;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockingTaskExecutor;

/**
 * Runs a scheduled job under its ShedLock lock (Outbox/Jobs §20.8–§20.9, BE #156): of all app instances, only the one
 * that takes the lock runs it; the others skip this round. The framework owns scheduling and the lock; the business
 * context owns the rule ({@code PaymentExpiryJob → Payment application service}). A job stays idempotent: the lock
 * does not replace idempotency (§20.9).
 *
 * <pre>{@code
 * @Scheduled(fixedDelayString = "${hayi.jobs.payment-expiry.interval:1m}")
 * void run() {
 *     this.jobs.run("payment-expiry", Duration.ofMinutes(5), () -> this.payments.expireDue());
 * }
 * }</pre>
 */
public class Jobs {

	private static final Logger LOG = LoggerFactory.getLogger(Jobs.class);

	private final LockingTaskExecutor executor;

	public Jobs(LockingTaskExecutor executor) {
		this.executor = executor;
	}

	/**
	 * Runs {@code job} when this instance takes the lock {@code name}; otherwise does nothing.
	 * @param name the lock row (≤ 64 characters), one per job
	 * @param lockAtMostFor when an instance dies holding the lock, others may run the job again after this long; keep
	 * it well above the job's longest run
	 * @return whether this instance ran the job
	 */
	public boolean run(String name, Duration lockAtMostFor, Runnable job) {
		try {
			return this.executor
				.executeWithLock(() -> {
					job.run();
					return Boolean.TRUE;
				}, new LockConfiguration(Instant.now(), name, lockAtMostFor, Duration.ZERO))
				.wasExecuted();
		}
		catch (RuntimeException | Error ex) {
			throw ex;
		}
		catch (Throwable ex) {
			LOG.error("Job {} failed", name, ex);
			throw new IllegalStateException("Job " + name + " failed", ex);
		}
	}

}
