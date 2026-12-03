package vn.hayi.shop.platform.outbox;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

import vn.hayi.shop.platform.realtime.RealtimeHub;

/**
 * Runs the relay every second in one process (S6 decision: single instance; ShedLock comes with S7 jobs). Off with
 * {@code hayi.outbox.relay.enabled=false}, as in tests, which drain the relay themselves.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "hayi.outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
class OutboxRelayScheduling {

	private final OutboxRelay relay;

	private final RealtimeHub hub;

	OutboxRelayScheduling(OutboxRelay relay, RealtimeHub hub) {
		this.relay = relay;
		this.hub = hub;
	}

	@Scheduled(fixedDelayString = "${hayi.outbox.relay.interval:1s}")
	void relay() {
		this.relay.drain();
	}

	@Scheduled(fixedRate = 25_000)
	void heartbeat() {
		this.hub.heartbeat();
	}

}
