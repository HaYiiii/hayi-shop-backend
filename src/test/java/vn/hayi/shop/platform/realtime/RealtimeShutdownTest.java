package vn.hayi.shop.platform.realtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.boot.web.server.context.WebServerApplicationContext;

/**
 * Open SSE streams are closed before the web server's graceful shutdown waits for in-flight requests (BE #156), so
 * stopping the app does not hang until the shutdown timeout. The stream side is in {@code RealtimeTest}.
 */
class RealtimeShutdownTest {

	@Test
	void streamsCloseBeforeTheGracefulShutdownStarts() {
		RealtimeHub hub = new RealtimeHub();
		RealtimeHub.Channel channel = RealtimeHub.Channel.branch(UUID.randomUUID());
		hub.subscribe(channel, null);
		hub.subscribe(channel, null);
		RealtimeShutdown shutdown = new RealtimeShutdown(hub);
		shutdown.start();

		shutdown.stop();

		assertThat(hub.listeners(channel)).isZero();
		assertThat(shutdown.isRunning()).isFalse();
		assertThat(shutdown.getPhase()).as("SmartLifecycle stops the higher phase first")
			.isGreaterThan(WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE);
	}

}
