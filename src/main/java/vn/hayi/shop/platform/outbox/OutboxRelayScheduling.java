package vn.hayi.shop.platform.outbox;

import java.time.Duration;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import vn.hayi.shop.platform.jobs.Jobs;

/**
 * Runs the relay every second under the ShedLock lock {@value #LOCK} (BE #156): one instance drains at a time;
 * delivery leases stay the per-row guard and handlers stay idempotent (Outbox/Jobs §20.9). Off with
 * {@code hayi.outbox.relay.enabled=false}, as in tests, which drain the relay themselves.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "hayi.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
class OutboxRelayScheduling {

	static final String LOCK = "outbox-relay";

	/** Far above one drain (a batch of handlers): only matters when an instance dies holding the lock. */
	private static final Duration LOCK_AT_MOST = Duration.ofMinutes(2);

	private final OutboxRelay relay;

	private final Jobs jobs;

	OutboxRelayScheduling(OutboxRelay relay, Jobs jobs) {
		this.relay = relay;
		this.jobs = jobs;
	}

	@Scheduled(fixedDelayString = "${hayi.outbox.relay.interval:1s}")
	void relay() {
		this.jobs.run(LOCK, LOCK_AT_MOST, this.relay::drain);
	}

}
