package vn.hayi.shop.platform.jobs;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;

/**
 * Jobs under ShedLock on MySQL (Outbox/Jobs §20.9, BE #156). Two app instances are two {@link Jobs} with their own
 * lock provider over the same database, as two processes would have.
 */
@SpringBootTest
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class }) // shares IdempotencyTest's context
class JobsTest {

	@Autowired
	DataSource dataSource;

	@Autowired
	JdbcClient jdbc;

	@Test
	void twoInstancesNeverRunTheSameJobAtTheSameTime() throws Exception {
		Jobs first = instance();
		Jobs second = instance();
		String name = "test-" + UUID.randomUUID().toString().substring(0, 8);
		CountDownLatch running = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);
		AtomicInteger runs = new AtomicInteger();

		CompletableFuture<Boolean> holding = CompletableFuture.supplyAsync(() -> first.run(name, Duration.ofMinutes(1),
				() -> {
					runs.incrementAndGet();
					running.countDown();
					await(finish);
				}));
		assertThat(running.await(10, TimeUnit.SECONDS)).isTrue();

		boolean secondRan = second.run(name, Duration.ofMinutes(1), runs::incrementAndGet);
		boolean firstAgain = first.run(name, Duration.ofMinutes(1), runs::incrementAndGet);
		finish.countDown();

		assertThat(holding.get(10, TimeUnit.SECONDS)).isTrue();
		assertThat(secondRan).as("the other instance skips while the lock is held").isFalse();
		assertThat(firstAgain).as("so does a second run in the same instance").isFalse();
		assertThat(runs).hasValue(1);
		assertThat(second.run(name, Duration.ofMinutes(1), runs::incrementAndGet)).as("released after the run")
			.isTrue();
		assertThat(runs).hasValue(2);
	}

	@Test
	void differentJobsDoNotBlockEachOther() throws Exception {
		Jobs first = instance();
		Jobs second = instance();
		CountDownLatch running = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);

		CompletableFuture<Boolean> holding = CompletableFuture.supplyAsync(
				() -> first.run("test-a-" + UUID.randomUUID().toString().substring(0, 8), Duration.ofMinutes(1), () -> {
					running.countDown();
					await(finish);
				}));
		assertThat(running.await(10, TimeUnit.SECONDS)).isTrue();

		boolean other = second.run("test-b-" + UUID.randomUUID().toString().substring(0, 8), Duration.ofMinutes(1),
				() -> {
				});
		finish.countDown();

		assertThat(other).isTrue();
		assertThat(holding.get(10, TimeUnit.SECONDS)).isTrue();
	}

	@Test
	void aLockLeftByADeadInstanceExpiresAfterLockAtMostFor() {
		Jobs survivor = instance();
		String name = "test-" + UUID.randomUUID().toString().substring(0, 8);
		// What an instance that died while running leaves behind.
		this.jdbc.sql("INSERT INTO shedlock (name, lock_until, locked_at, locked_by)"
				+ " VALUES (?, CURRENT_TIMESTAMP(3) + INTERVAL 1 HOUR, CURRENT_TIMESTAMP(3), 'dead-host')")
			.param(name)
			.update();
		assertThat(survivor.run(name, Duration.ofMinutes(1), () -> {
		})).isFalse();

		this.jdbc.sql("UPDATE shedlock SET lock_until = CURRENT_TIMESTAMP(3) - INTERVAL 1 SECOND WHERE name = ?")
			.param(name)
			.update();

		assertThat(survivor.run(name, Duration.ofMinutes(1), () -> {
		})).isTrue();
	}

	private Jobs instance() {
		return new JobsConfiguration().jobs(new JobsConfiguration().jobLockProvider(this.dataSource));
	}

	private static void await(CountDownLatch latch) {
		try {
			latch.await(10, TimeUnit.SECONDS);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

}
