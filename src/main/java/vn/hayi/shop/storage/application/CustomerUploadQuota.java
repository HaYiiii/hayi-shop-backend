package vn.hayi.shop.storage.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.platform.security.FixedWindowRateLimiter;
import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.ThrottledException;

/**
 * Per-Customer limits on upload intents (BE #173, API 06 §1), answered {@code 429 RATE_LIMITED} with
 * {@code Retry-After} like the other limits (API README §6):
 * <ul>
 * <li>{@code hayi.storage.customer-upload.per-hour} (default 20) intents per hour, in a window that starts at the
 * first one, counted in this instance's memory as the public rate limit is (W9);</li>
 * <li>{@code hayi.storage.customer-upload.max-open} (default 5) intents still open ({@code PENDING_UPLOAD} before
 * {@code upload_expires_at}) at once, counted in the database, so it holds across instances.</li>
 * </ul>
 * The open count is read before the new intent is written, so requests sent at the very same moment may pass it
 * together; the hourly limit still bounds them.
 */
@Component
class CustomerUploadQuota {

	static final Duration WINDOW = Duration.ofHours(1);

	private final JdbcClient jdbc;

	private final Clock clock;

	private final FixedWindowRateLimiter hourly;

	private final int perHour;

	private final int maxOpen;

	CustomerUploadQuota(JdbcClient jdbc, Clock clock,
			@Value("${hayi.storage.customer-upload.per-hour:20}") int perHour,
			@Value("${hayi.storage.customer-upload.max-open:5}") int maxOpen,
			@Value("${hayi.storage.customer-upload.max-tracked-customers:100000}") long maxTracked) {
		this.jdbc = jdbc;
		this.clock = clock;
		this.hourly = new FixedWindowRateLimiter(WINDOW, maxTracked, clock);
		this.perHour = perHour;
		this.maxOpen = maxOpen;
	}

	/**
	 * Counts one intent for {@code customerUserId}, or refuses it.
	 * @throws ThrottledException {@code RATE_LIMITED} with the time until an intent is allowed again
	 */
	void acquire(UUID customerUserId) {
		Instant now = this.clock.instant();
		LocalDateTime utcNow = LocalDateTime.ofInstant(now, ZoneOffset.UTC);
		// The earliest expiry among the open intents; none (null) means nothing is open.
		record Open(long count, LocalDateTime firstExpiry) {
		}
		Open open = this.jdbc.sql("""
				SELECT COUNT(*), MIN(upload_expires_at) FROM sto_stored_object
				WHERE status = 'PENDING_UPLOAD' AND upload_expires_at > ? AND uploaded_by_user_id = ?
				""")
			.params(utcNow, UuidBinary.toBytes(customerUserId))
			.query((rs, n) -> new Open(rs.getLong(1), rs.getObject(2, LocalDateTime.class)))
			.single();
		if (open.count() >= this.maxOpen) {
			Duration wait = Duration.between(utcNow, open.firstExpiry());
			throw new ThrottledException(CommonErrorCode.RATE_LIMITED,
					"Customer " + customerUserId + " has " + open.count() + " open uploads", atLeastOneSecond(wait));
		}
		FixedWindowRateLimiter.Decision decision = this.hourly.acquire(customerUserId.toString(), this.perHour);
		if (!decision.allowed()) {
			throw new ThrottledException(CommonErrorCode.RATE_LIMITED,
					"Customer " + customerUserId + " asked for more than " + this.perHour + " uploads in an hour",
					atLeastOneSecond(decision.retryAfter()));
		}
	}

	private static Duration atLeastOneSecond(Duration wait) {
		return (wait.compareTo(Duration.ofSeconds(1)) < 0) ? Duration.ofSeconds(1) : wait;
	}

}
