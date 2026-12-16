package vn.hayi.shop.platform.outbox;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import net.javacrumbs.shedlock.core.DefaultLockingTaskExecutor;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.platform.jobs.Jobs;

/**
 * The scheduled relay runs under the lock {@value OutboxRelayScheduling#LOCK} (BE #156): while another instance holds
 * it, this one does not drain. Delivery itself is covered by the Outbox and Realtime tests, which drain directly.
 */
@SpringBootTest
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class }) // shares IdempotencyTest's context
class OutboxRelaySchedulingTest {

	@Autowired
	DataSource dataSource;

	@Test
	void theRelayDrainsOnlyWhenItHoldsItsLock() throws Exception {
		OutboxRelay relay = mock(OutboxRelay.class);
		OutboxRelayScheduling scheduling = new OutboxRelayScheduling(relay, jobs());
		Jobs otherInstance = jobs();
		CountDownLatch holding = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		CompletableFuture<Boolean> other = CompletableFuture
			.supplyAsync(() -> otherInstance.run(OutboxRelayScheduling.LOCK, Duration.ofMinutes(1), () -> {
				holding.countDown();
				try {
					release.await(10, TimeUnit.SECONDS);
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
			}));
		holding.await(10, TimeUnit.SECONDS);

		scheduling.relay();
		verify(relay, never()).drain();

		release.countDown();
		other.get(10, TimeUnit.SECONDS);
		scheduling.relay();
		verify(relay, times(1)).drain();
	}

	private Jobs jobs() {
		return new Jobs(new DefaultLockingTaskExecutor(new JdbcTemplateLockProvider(
				JdbcTemplateLockProvider.Configuration.builder()
					.withJdbcTemplate(new JdbcTemplate(this.dataSource))
					.withTableName("shedlock")
					.usingDbTime()
					.build())));
	}

}
