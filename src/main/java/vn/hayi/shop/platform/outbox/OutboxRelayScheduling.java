package vn.hayi.shop.platform.outbox;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Runs the relay every second in one process (S6 decision: single instance; ShedLock comes with S7 jobs). Off with
 * {@code hayi.outbox.relay.enabled=false}, as in tests, which drain the relay themselves.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "hayi.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
class OutboxRelayScheduling {

	private final OutboxRelay relay;

	OutboxRelayScheduling(OutboxRelay relay) {
		this.relay = relay;
	}

	@Scheduled(fixedDelayString = "${hayi.outbox.relay.interval:1s}")
	void relay() {
		this.relay.drain();
	}

}
