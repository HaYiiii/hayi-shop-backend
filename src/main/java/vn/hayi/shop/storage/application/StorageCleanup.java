package vn.hayi.shop.storage.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * The two Storage cleanup jobs' rules (File Storage §18.8, Decision W7, BE #166), on both buckets. The delete flow is
 * {@code → DELETION_PENDING → provider delete → DELETED}: the row is marked before the provider is called, and only
 * marked {@code DELETED} after the provider answered, so a provider error leaves it {@code DELETION_PENDING} for the
 * next run and no object is lost track of.
 *
 * <ul>
 * <li><b>Orphan File Cleanup</b>: an upload never finalized ({@code PENDING_UPLOAD} past {@code upload_expires_at} +
 * {@code hayi.storage.cleanup.orphan-threshold}, default 1 hour) or {@code FAILED} that long ago.</li>
 * <li><b>Storage Deletion Cleanup</b>: {@code ARCHIVED} (the business dropped its link, W7 / AG) for
 * {@code hayi.storage.cleanup.deletion-grace}, default 7 days, counted from when it was archived.</li>
 * </ul>
 * Nothing else is touched: an {@code ACTIVE} object is in use (a product image, payment evidence, ...), and a
 * {@code QUARANTINED} one waits for a person. Every change is a conditional statement on the status, so a run that
 * overlaps a finalize or another run changes nothing twice.
 */
@Service
public class StorageCleanup {

	static final int BATCH = 200;

	private static final Logger LOG = LoggerFactory.getLogger(StorageCleanup.class);

	private final JdbcClient jdbc;

	private final ObjectStore store;

	private final Clock clock;

	private final Duration orphanThreshold;

	private final Duration deletionGrace;

	StorageCleanup(JdbcClient jdbc, ObjectStore store, Clock clock,
			@Value("${hayi.storage.cleanup.orphan-threshold:1h}") Duration orphanThreshold,
			@Value("${hayi.storage.cleanup.deletion-grace:7d}") Duration deletionGrace) {
		this.jdbc = jdbc;
		this.store = store;
		this.clock = clock;
		this.orphanThreshold = orphanThreshold;
		this.deletionGrace = deletionGrace;
	}

	/** What one run did. */
	public record Result(int marked, int deleted, int failed) {
	}

	/** Orphan File Cleanup: marks the orphans for deletion, then purges what is marked. */
	public Result cleanOrphans() {
		LocalDateTime before = utc(this.clock.instant().minus(this.orphanThreshold));
		int marked = mark("""
				(status = 'PENDING_UPLOAD' AND upload_expires_at <= ?) OR (status = 'FAILED' AND updated_at <= ?)
				""", before, before);
		return purge(marked);
	}

	/** Storage Deletion Cleanup: marks what was archived long enough ago, then purges what is marked. */
	public Result purgeArchived() {
		// An ARCHIVED row is not changed after archive(), so updated_at is when it was archived.
		LocalDateTime before = utc(this.clock.instant().minus(this.deletionGrace));
		int marked = mark("status = 'ARCHIVED' AND updated_at <= ?", before);
		return purge(marked);
	}

	private int mark(String condition, Object... params) {
		LocalDateTime now = utc(this.clock.instant());
		int total = 0;
		int updated;
		do {
			Object[] all = new Object[params.length + 2];
			all[0] = now;
			all[1] = now;
			System.arraycopy(params, 0, all, 2, params.length);
			updated = this.jdbc.sql("""
					UPDATE sto_stored_object
					SET status = 'DELETION_PENDING', deletion_requested_at = ?, updated_at = ?, version = version + 1
					WHERE %s
					LIMIT %d
					""".formatted(condition, BATCH)).params(all).update();
			total += updated;
		}
		while (updated == BATCH);
		return total;
	}

	/** Every {@code DELETION_PENDING} row, also those a failed run left behind. */
	private Result purge(int marked) {
		int deleted = 0;
		int failed = 0;
		byte[] after = new byte[16];
		List<Pending> pending;
		do {
			pending = this.jdbc.sql("""
					SELECT id, bucket, object_key FROM sto_stored_object
					WHERE status = 'DELETION_PENDING' AND id > ?
					ORDER BY id
					LIMIT %d
					""".formatted(BATCH))
				.param(after)
				.query((rs, n) -> new Pending(rs.getBytes("id"), rs.getString("bucket"), rs.getString("object_key")))
				.list();
			for (Pending object : pending) {
				after = object.id();
				try {
					this.store.delete(object.bucket(), object.key());
				}
				catch (RuntimeException ex) {
					failed++;
					LOG.warn("Storage cleanup: {}/{} not deleted, kept for the next run: {}", object.bucket(),
							object.key(), ex.toString());
					continue;
				}
				LocalDateTime now = utc(this.clock.instant());
				deleted += this.jdbc.sql("""
						UPDATE sto_stored_object SET status = 'DELETED', deleted_at = ?, updated_at = ?,
						  version = version + 1
						WHERE id = ? AND status = 'DELETION_PENDING'
						""").params(now, now, object.id()).update();
			}
		}
		while (pending.size() == BATCH);
		return new Result(marked, deleted, failed);
	}

	private record Pending(byte[] id, String bucket, String key) {
	}

	private static LocalDateTime utc(Instant instant) {
		return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
	}

}
