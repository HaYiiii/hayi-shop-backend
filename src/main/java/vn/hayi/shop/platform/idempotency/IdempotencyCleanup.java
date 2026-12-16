package vn.hayi.shop.platform.idempotency;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Deletes idempotency records past {@code expires_at} (Decision AY3, BE #156): a record that may no longer be replayed
 * ({@code expires_at <= now}, as {@link Idempotency} reads it) is gone; a live one stays. In batches, so one run never
 * holds a long lock on the table; the index {@code ix_plt_idempotency_record__expires_at} finds them.
 */
@Service
public class IdempotencyCleanup {

	static final int BATCH = 1000;

	private final JdbcClient jdbc;

	private final Clock clock;

	IdempotencyCleanup(JdbcClient jdbc, Clock clock) {
		this.jdbc = jdbc;
		this.clock = clock;
	}

	/** @return how many records were deleted */
	public int deleteExpired() {
		LocalDateTime now = LocalDateTime.ofInstant(this.clock.instant(), ZoneOffset.UTC);
		int total = 0;
		int deleted;
		do {
			// Each statement commits on its own (no surrounding transaction): a batch is a short lock.
			deleted = this.jdbc.sql("DELETE FROM plt_idempotency_record WHERE expires_at <= ? LIMIT " + BATCH)
				.param(now)
				.update();
			total += deleted;
		}
		while (deleted == BATCH);
		return total;
	}

}
