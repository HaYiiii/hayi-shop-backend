package vn.hayi.shop.platform.realtime;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * The 25 s heartbeat of every open stream (API 15 §4), on its own: it runs whether or not the outbox relay does, so an
 * idle stream always gets a line before proxies time out (BE #153).
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
class RealtimeHeartbeat {

	private final RealtimeHub hub;

	RealtimeHeartbeat(RealtimeHub hub) {
		this.hub = hub;
	}

	@Scheduled(fixedRateString = "${hayi.realtime.heartbeat:25s}")
	void heartbeat() {
		this.hub.heartbeat();
	}

}
