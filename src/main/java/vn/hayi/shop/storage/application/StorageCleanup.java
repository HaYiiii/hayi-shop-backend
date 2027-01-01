package vn.hayi.shop.storage.application;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.storage.api.StoredObjectLinks;

/**
 * The two Storage cleanup jobs' rules (File Storage §18.8, Decision W7, BE #166, BE #182), on both buckets. The
 * delete flow is {@code → DELETION_PENDING → provider delete → DELETED}: the row is marked before the provider is
 * called, and only marked {@code DELETED} after the provider answered, so a provider error leaves it
 * {@code DELETION_PENDING} for the next run and no object is lost track of.
 *
 * <ul>
 * <li><b>Orphan File Cleanup</b>: an upload never finalized ({@code PENDING_UPLOAD} past {@code upload_expires_at} +
 * {@code hayi.storage.cleanup.orphan-threshold}, default 1 hour), one that {@code FAILED} that long ago, and an
 * {@code ACTIVE} object of a purpose with {@link StoredObjectLinks} (evidence, expense receipts) that nothing links
 * {@code hayi.storage.cleanup.unlinked-age} (default 7 days) after its finalize, in the private bucket only.</li>
 * <li><b>Storage Deletion Cleanup</b>: {@code ARCHIVED} (the business dropped its link, W7 / AG) for
 * {@code hayi.storage.cleanup.deletion-grace}, default 7 days, counted from {@code archived_at}.</li>
 * </ul>
 * Nothing else is touched: a linked {@code ACTIVE} object is in use (a product image, payment evidence, ...), and a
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

	private final List<StoredObjectLinks> links;

	private final TransactionTemplate transactions;

	private final Duration orphanThreshold;

	private final Duration deletionGrace;

	private final Duration unlinkedAge;

	StorageCleanup(JdbcClient jdbc, ObjectStore store, Clock clock, List<StoredObjectLinks> links,
			PlatformTransactionManager transactionManager,
			@Value("${hayi.storage.cleanup.orphan-threshold:1h}") Duration orphanThreshold,
			@Value("${hayi.storage.cleanup.deletion-grace:7d}") Duration deletionGrace,
			@Value("${hayi.storage.cleanup.unlinked-age:7d}") Duration unlinkedAge) {
		this.jdbc = jdbc;
		this.store = store;
		this.clock = clock;
		this.links = List.copyOf(links);
		this.transactions = new TransactionTemplate(transactionManager);
		// The links are read after the row locks are taken, and must see what committed while waiting for them.
		this.transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
		this.orphanThreshold = orphanThreshold;
		this.deletionGrace = deletionGrace;
		this.unlinkedAge = unlinkedAge;
	}

	/** What one run did. */
	public record Result(int marked, int deleted, int failed) {
	}

	/** Orphan File Cleanup: marks the orphans and the unlinked objects for deletion, then purges what is marked. */
	public Result cleanOrphans() {
		LocalDateTime before = utc(this.clock.instant().minus(this.orphanThreshold));
		// Two statements, each on the (status, ...) index, so neither scans or locks the rest of the table.
		int marked = mark("status = 'PENDING_UPLOAD' AND upload_expires_at <= ?", before);
		marked += mark("status = 'FAILED' AND finalized_at <= ?", before);
		marked += markUnlinked();
		return purge(marked);
	}

	/** Storage Deletion Cleanup: marks what was archived long enough ago, then purges what is marked. */
	public Result purgeArchived() {
		LocalDateTime before = utc(this.clock.instant().minus(this.deletionGrace));
		int marked = mark("status = 'ARCHIVED' AND archived_at <= ?", before);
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

	/** {@code ACTIVE} objects of a linked purpose that nothing links, one batch per transaction. */
	private int markUnlinked() {
		LocalDateTime before = utc(this.clock.instant().minus(this.unlinkedAge));
		int total = 0;
		for (StoredObjectLinks purposeLinks : this.links) {
			byte[] after = new byte[16];
			List<byte[]> candidates;
			do {
				candidates = this.jdbc.sql("""
						SELECT id FROM sto_stored_object
						WHERE status = 'ACTIVE' AND purpose = ? AND bucket = ? AND finalized_at <= ? AND id > ?
						ORDER BY id
						LIMIT %d
						""".formatted(BATCH))
					.params(purposeLinks.purpose().name(), this.store.privateBucket(), before, after)
					.query((rs, n) -> rs.getBytes(1))
					.list();
				if (candidates.isEmpty()) {
					break;
				}
				after = candidates.getLast();
				List<byte[]> batch = candidates;
				Integer marked = this.transactions.execute(status -> markIfUnlinked(purposeLinks, batch));
				total += (marked != null) ? marked : 0;
			}
			while (candidates.size() == BATCH);
		}
		return total;
	}

	/**
	 * Locks the rows first, so a link being written under {@code findForUse} either commits before the links are read
	 * here, or finds the object no longer {@code ACTIVE}.
	 */
	private int markIfUnlinked(StoredObjectLinks purposeLinks, List<byte[]> candidates) {
		List<UUID> locked = this.jdbc
			.sql("SELECT id FROM sto_stored_object WHERE id IN (:ids) AND status = 'ACTIVE' FOR UPDATE")
			.param("ids", candidates)
			.query((rs, n) -> UuidBinary.fromBytes(rs.getBytes(1)))
			.list();
		if (locked.isEmpty()) {
			return 0;
		}
		Set<UUID> linked = purposeLinks.linked(locked);
		List<byte[]> unlinked = new ArrayList<>();
		for (UUID id : locked) {
			if (!linked.contains(id)) {
				unlinked.add(UuidBinary.toBytes(id));
			}
		}
		if (unlinked.isEmpty()) {
			return 0;
		}
		LocalDateTime now = utc(this.clock.instant());
		return this.jdbc.sql("""
				UPDATE sto_stored_object
				SET status = 'DELETION_PENDING', deletion_requested_at = :now, updated_at = :now, version = version + 1
				WHERE id IN (:ids) AND status = 'ACTIVE'
				""").param("now", now).param("ids", unlinked).update();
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
