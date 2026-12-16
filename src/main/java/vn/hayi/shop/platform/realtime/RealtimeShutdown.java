package vn.hayi.shop.platform.realtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Closes the open SSE streams when the app stops (BE #156). It stops before the web server's graceful shutdown (a
 * lower phase), which would otherwise wait its whole timeout for streams that never end.
 */
@Component
class RealtimeShutdown implements SmartLifecycle {

	private static final Logger LOG = LoggerFactory.getLogger(RealtimeShutdown.class);

	private final RealtimeHub hub;

	private volatile boolean running;

	RealtimeShutdown(RealtimeHub hub) {
		this.hub = hub;
	}

	@Override
	public void start() {
		this.running = true;
	}

	@Override
	public void stop() {
		this.running = false;
		int closed = this.hub.closeAll();
		if (closed > 0) {
			LOG.info("Closed {} open SSE streams for shutdown", closed);
		}
	}

	@Override
	public boolean isRunning() {
		return this.running;
	}

	/** Just above the graceful shutdown: {@code SmartLifecycle} stops from the highest phase down. */
	@Override
	public int getPhase() {
		return WebServerApplicationContext.GRACEFUL_SHUTDOWN_PHASE + 1;
	}

}
