package vn.hayi.shop.platform.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.annotation.Isolation;

import tools.jackson.databind.json.JsonMapper;
import vn.hayi.shop.MutableClock;
import vn.hayi.shop.MutableClockConfiguration;
import vn.hayi.shop.TestcontainersConfiguration;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.DomainException;
import vn.hayi.shop.shared.error.ThrottledException;

/**
 * The shared idempotency mechanism (BE #122, API README §7, ERD 00-platform, Decision AY) on real MySQL: concurrent
 * requests with one key, a claim left by a dead request, and what a replay carries.
 */
@SpringBootTest
@Import({ TestcontainersConfiguration.class, MutableClockConfiguration.class })
class IdempotencyTest {

	@Autowired
	Idempotency idempotency;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	MutableClock clock;

	@AfterEach
	void resetClock() {
		this.clock.reset();
	}

	public record Body(String value) {
	}

	@Test
	void whileTheFirstRequestRunsTheSecondIsToldToRetry() throws Exception {
		IdempotentRequest request = request("a");
		CountDownLatch running = new CountDownLatch(1);
		CountDownLatch finish = new CountDownLatch(1);
		AtomicInteger runs = new AtomicInteger();

		CompletableFuture<ResponseEntity<Body>> first = CompletableFuture
			.supplyAsync(() -> this.idempotency.execute(request, Body.class, UnaryOperator.identity(), () -> {
				runs.incrementAndGet();
				running.countDown();
				await(finish);
				return ResponseEntity.ok(new Body("first"));
			}));
		assertThat(running.await(10, TimeUnit.SECONDS)).isTrue();

		assertThatThrownBy(() -> this.idempotency.execute(request, Body.class, UnaryOperator.identity(), () -> {
			runs.incrementAndGet();
			return ResponseEntity.ok(new Body("second"));
		})).isInstanceOfSatisfying(ThrottledException.class, ex -> {
			assertThat(ex.code()).isEqualTo(CommonErrorCode.IDEMPOTENCY_IN_PROGRESS);
			assertThat(ex.retryAfter()).isEqualTo(Duration.ofSeconds(1));
		});
		finish.countDown();

		assertThat(first.get(10, TimeUnit.SECONDS).getBody()).isEqualTo(new Body("first"));
		ResponseEntity<Body> replay = this.idempotency.execute(request, Body.class, UnaryOperator.identity(),
				() -> ResponseEntity.ok(new Body("third")));
		assertThat(replay.getBody()).isEqualTo(new Body("first"));
		assertThat(replay.getHeaders().getFirst(Idempotency.REPLAYED_HEADER)).isEqualTo("true");
		assertThat(runs).hasValue(1);
	}

	@Test
	void twoRequestsStartingTogetherRunOnce() throws Exception {
		IdempotentRequest request = request("b");
		CountDownLatch start = new CountDownLatch(1);
		AtomicInteger runs = new AtomicInteger();
		AtomicInteger refused = new AtomicInteger();
		Runnable call = () -> {
			await(start);
			try {
				this.idempotency.execute(request, Body.class, UnaryOperator.identity(), () -> {
					runs.incrementAndGet();
					sleep(300);
					return ResponseEntity.ok(new Body("once"));
				});
			}
			catch (ThrottledException ex) {
				refused.incrementAndGet();
			}
		};
		CompletableFuture<Void> one = CompletableFuture.runAsync(call);
		CompletableFuture<Void> two = CompletableFuture.runAsync(call);
		start.countDown();
		CompletableFuture.allOf(one, two).get(20, TimeUnit.SECONDS);

		assertThat(runs).hasValue(1);
		assertThat(refused).hasValue(1);
	}

	/** Review of PR #130: a duplicate-key insert plus a locking read deadlocked under a burst of replays. */
	@Test
	void eightConcurrentReplaysOfACompletedKeyAllReplay() throws Exception {
		IdempotentRequest request = request("burst");
		this.idempotency.execute(request, Body.class, UnaryOperator.identity(),
				() -> ResponseEntity.ok(new Body("done")));

		Burst burst = burst(request, 8, 0);

		assertThat(burst.unexpected()).isEmpty();
		assertThat(burst.replayed()).hasValue(8);
		assertThat(burst.runs()).hasValue(0);
	}

	/** Review of PR #130: eight first requests at once run the command once; the others are told to retry. */
	@Test
	void eightConcurrentFirstRequestsRunOnceAndNeverFail() throws Exception {
		for (int round = 0; round < 5; round++) {
			Burst burst = burst(request("round " + round), 8, 200);

			assertThat(burst.unexpected()).as("round %d", round).isEmpty();
			assertThat(burst.runs()).as("round %d", round).hasValue(1);
			assertThat(burst.refused().get() + burst.replayed().get()).as("round %d", round).isEqualTo(7);
		}
	}

	@Test
	void theCommandRunsWithTheIsolationItAsksFor() {
		ResponseEntity<Body> response = this.idempotency.execute(request("isolation"), Isolation.READ_COMMITTED,
				Body.class, UnaryOperator.identity(), () -> ResponseEntity.ok(new Body(this.jdbc
					.sql("SELECT @@transaction_isolation")
					.query(String.class)
					.single())));

		assertThat(response.getBody()).isEqualTo(new Body("READ-COMMITTED"));
	}

	@Test
	void aCompletedRecordIsNotReplayedAfterTwentyFourHours() {
		IdempotentRequest request = request("g");
		AtomicInteger runs = new AtomicInteger();
		this.idempotency.execute(request, Body.class, UnaryOperator.identity(),
				() -> ResponseEntity.ok(new Body("run " + runs.incrementAndGet())));

		this.clock.advance(Duration.ofHours(23).plusMinutes(59));
		ResponseEntity<Body> stillKept = this.idempotency.execute(request, Body.class, UnaryOperator.identity(),
				() -> ResponseEntity.ok(new Body("run " + runs.incrementAndGet())));
		this.clock.advance(Duration.ofMinutes(1));
		ResponseEntity<Body> expired = this.idempotency.execute(request, Body.class, UnaryOperator.identity(),
				() -> ResponseEntity.ok(new Body("run " + runs.incrementAndGet())));

		assertThat(stillKept.getBody()).isEqualTo(new Body("run 1"));
		assertThat(stillKept.getHeaders().getFirst(Idempotency.REPLAYED_HEADER)).isEqualTo("true");
		assertThat(expired.getBody()).isEqualTo(new Body("run 2"));
		assertThat(expired.getHeaders().getFirst(Idempotency.REPLAYED_HEADER)).isNull();
	}

	@Test
	void aClaimLeftForMoreThanFiveMinutesIsTakenOver() {
		IdempotentRequest request = request("c");
		LocalDateTime sixMinutesAgo = LocalDateTime.ofInstant(this.clock.instant().minus(Duration.ofMinutes(6)),
				ZoneOffset.UTC);
		this.jdbc.sql("""
				INSERT INTO plt_idempotency_record (id, scope, actor_ref, idem_key, request_fingerprint, status,
				  created_at, expires_at)
				VALUES (?, ?, ?, ?, ?, 'IN_PROGRESS', ?, ?)
				""")
			.params(UuidBinary.toBytes(UUID.randomUUID()), request.scope(), UuidBinary.toBytes(request.actor()),
					request.key().toString(), request.fingerprint(), sixMinutesAgo, sixMinutesAgo.plusHours(24))
			.update();

		ResponseEntity<Body> response = this.idempotency.execute(request, Body.class, UnaryOperator.identity(),
				() -> ResponseEntity.ok(new Body("taken over")));

		assertThat(response.getBody()).isEqualTo(new Body("taken over"));
		assertThat(response.getHeaders().getFirst(Idempotency.REPLAYED_HEADER)).isNull();
	}

	@Test
	void aReplayKeepsTheStatusLocationAndTheKeptPartOfTheBody() {
		IdempotentRequest request = request("d");
		UnaryOperator<Body> withoutSecret = body -> new Body(null);

		ResponseEntity<Body> first = this.idempotency.execute(request, Body.class, withoutSecret,
				() -> ResponseEntity.created(URI.create("/things/1")).body(new Body("secret")));
		ResponseEntity<Body> replay = this.idempotency.execute(request, Body.class, withoutSecret,
				() -> ResponseEntity.ok(new Body("not run")));

		assertThat(first.getBody()).isEqualTo(new Body("secret"));
		assertThat(replay.getStatusCode().value()).isEqualTo(201);
		assertThat(replay.getHeaders().getLocation()).isEqualTo(URI.create("/things/1"));
		assertThat(replay.getBody()).isEqualTo(new Body(null));
	}

	@Test
	void aNonSuccessAnswerIsNotKept() {
		IdempotentRequest request = request("e");

		ResponseEntity<Body> refused = this.idempotency.execute(request, Body.class, UnaryOperator.identity(),
				() -> ResponseEntity.unprocessableContent().body(new Body("no")));
		ResponseEntity<Body> retried = this.idempotency.execute(request, Body.class, UnaryOperator.identity(),
				() -> ResponseEntity.ok(new Body("yes")));

		assertThat(refused.getStatusCode().value()).isEqualTo(422);
		assertThat(retried.getBody()).isEqualTo(new Body("yes"));
		assertThat(retried.getHeaders().getFirst(Idempotency.REPLAYED_HEADER)).isNull();
	}

	@Test
	void anExceptionRollsBackTheCommandAndFreesTheKey() {
		IdempotentRequest request = request("f");

		assertThatThrownBy(() -> this.idempotency.execute(request, Body.class, UnaryOperator.identity(), () -> {
			throw new DomainException(CommonErrorCode.CONCURRENT_MODIFICATION, "probe");
		})).isInstanceOf(DomainException.class);

		assertThat(this.jdbc.sql("SELECT COUNT(*) FROM plt_idempotency_record WHERE idem_key = ?")
			.param(request.key().toString())
			.query(Long.class)
			.single()).isZero();
	}

	@Test
	void theRequiredModeRefusesACommandWithoutKey() {
		IdempotentCommands commands = new IdempotentCommands(this.idempotency,
				new MockHttpServletRequest("POST", "/test"), JsonMapper.builder().build());
		AtomicInteger runs = new AtomicInteger();

		for (String missing : new String[] { null, " " }) {
			assertThatThrownBy(() -> commands.required("TEST", missing, null, Body.class, () -> {
				runs.incrementAndGet();
				return ResponseEntity.ok(new Body("ran"));
			})).isInstanceOfSatisfying(DomainException.class,
					ex -> assertThat(ex.code()).isEqualTo(CommonErrorCode.IDEMPOTENCY_KEY_REQUIRED));
		}
		assertThat(runs).hasValue(0);
	}

	private record Burst(AtomicInteger runs, AtomicInteger replayed, AtomicInteger refused,
			List<Throwable> unexpected) {
	}

	/** {@code threads} calls with one key released together; each command takes {@code workMillis}. */
	private Burst burst(IdempotentRequest request, int threads, long workMillis) throws Exception {
		Burst burst = new Burst(new AtomicInteger(), new AtomicInteger(), new AtomicInteger(),
				new CopyOnWriteArrayList<>());
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			CountDownLatch start = new CountDownLatch(1);
			List<CompletableFuture<Void>> calls = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				calls.add(CompletableFuture.runAsync(() -> {
					await(start);
					try {
						ResponseEntity<Body> response = this.idempotency.execute(request, Body.class,
								UnaryOperator.identity(), () -> {
									burst.runs().incrementAndGet();
									sleep(workMillis);
									return ResponseEntity.ok(new Body("ran"));
								});
						if ("true".equals(response.getHeaders().getFirst(Idempotency.REPLAYED_HEADER))) {
							burst.replayed().incrementAndGet();
						}
					}
					catch (ThrottledException ex) {
						burst.refused().incrementAndGet();
					}
					catch (Throwable ex) {
						burst.unexpected().add(ex);
					}
				}, pool));
			}
			start.countDown();
			CompletableFuture.allOf(calls.toArray(CompletableFuture[]::new)).get(60, TimeUnit.SECONDS);
		}
		finally {
			pool.shutdown();
		}
		return burst;
	}

	private static IdempotentRequest request(String body) {
		return new IdempotentRequest("TEST", UUID.randomUUID(), UUID.randomUUID(),
				RequestFingerprint.of("POST", "/test", new Body(body), JsonMapper.builder().build()));
	}

	private static void await(CountDownLatch latch) {
		try {
			assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(ex);
		}
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

}
