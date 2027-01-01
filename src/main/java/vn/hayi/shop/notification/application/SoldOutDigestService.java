package vn.hayi.shop.notification.application;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import vn.hayi.shop.branch.api.BranchDirectory;
import vn.hayi.shop.branch.api.BranchDirectory.BranchLabel;
import vn.hayi.shop.catalog.api.SoldOutSummaries;
import vn.hayi.shop.identity.api.StaffRecipients;
import vn.hayi.shop.notification.application.NotificationWriter.NewNotification;
import vn.hayi.shop.platform.persistence.UuidBinary;
import vn.hayi.shop.platform.realtime.RealtimeHub.Channel;
import vn.hayi.shop.platform.security.Permission;
import vn.hayi.shop.shared.actor.Persona;
import vn.hayi.shop.shared.id.UuidV7;
import vn.hayi.shop.shared.time.BranchTime;

/**
 * The sold-out digest (Notification §14.10, Decision BQ4): at 09:00 and 21:00 Branch time, each {@code ACTIVE} Branch
 * with anything stopped tells every Staff with {@code SOLD_OUT_MANAGE} there (§14.4) how many items are sold out or
 * paused, and how many reopened since its previous digest. {@code STANDARD}, category {@code DIGEST}: the recipient's
 * settings and quiet hours apply. The framework runs it every minute under a lock ({@code SoldOutDigestJob}).
 *
 * <p>
 * A run sends the latest slot that has come, if it is at most {@link #MAX_DELAY} old (after downtime an old digest
 * is not worth sending). {@code ntf_sold_out_digest} holds one row per Branch + date + slot, written after its
 * notices: an existing row means done, and a run that stops before it repeats the notices harmlessly (dedup key). The
 * row keeps the set of stopped items, also when nothing was stopped, for the next {@code reopenedCount}.
 */
@Service
public class SoldOutDigestService {

	static final String TYPE = "SOLD_OUT_DIGEST";

	static final String PRIORITY = "STANDARD";

	static final String SOURCE = "BRANCH";

	static final List<LocalTime> SLOTS = List.of(LocalTime.of(9, 0), LocalTime.of(21, 0));

	static final Duration MAX_DELAY = Duration.ofHours(1);

	private static final Logger LOG = LoggerFactory.getLogger(SoldOutDigestService.class);

	private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

	private static final TypeReference<List<String>> KEYS = new TypeReference<>() {
	};

	private final BranchDirectory branches;

	private final SoldOutSummaries soldOut;

	private final StaffRecipients staff;

	private final NotificationWriter writer;

	private final JdbcClient jdbc;

	private final JsonMapper mapper;

	private final Clock clock;

	SoldOutDigestService(BranchDirectory branches, SoldOutSummaries soldOut, StaffRecipients staff,
			NotificationWriter writer, JdbcClient jdbc, JsonMapper mapper, Clock clock) {
		this.branches = branches;
		this.soldOut = soldOut;
		this.staff = staff;
		this.writer = writer;
		this.jdbc = jdbc;
		this.mapper = mapper;
		this.clock = clock;
	}

	/** What one run did: digests recorded (one per Branch and slot) and notices created. */
	public record Result(int digests, int notices) {
	}

	public Result run() {
		Instant now = this.clock.instant();
		int digests = 0;
		int notices = 0;
		for (BranchLabel branch : this.branches.activeBranches()) {
			ZonedDateTime slot = latestSlot(now, zoneOf(branch));
			int sent = guarded(branch, () -> {
				if (Duration.between(slot.toInstant(), now).compareTo(MAX_DELAY) > 0
						|| done(branch.branchId(), slot)) {
					return -1;
				}
				return digest(branch, slot, now);
			});
			if (sent >= 0) {
				digests++;
				notices += sent;
			}
		}
		return new Result(digests, notices);
	}

	/**
	 * One Branch's digest; a failure is logged and skips only that Branch, which the next run retries while its slot
	 * is within {@link #MAX_DELAY}.
	 */
	private static int guarded(BranchLabel branch, IntSupplier work) {
		try {
			return work.getAsInt();
		}
		catch (RuntimeException ex) {
			LOG.warn("Sold-out digest failed for Branch {}, left for the next run", branch.branchId(), ex);
			return -1;
		}
	}

	/** @return the notices created, or -1 when another run recorded this digest first */
	private int digest(BranchLabel branch, ZonedDateTime slot, Instant now) {
		Set<String> stopped = this.soldOut.stoppedTargets(branch.branchId());
		// Reopened = stopped last time, still on the menu, no longer stopped; an item taken off the menu is not (BQ5).
		Set<String> reopened = new HashSet<>(previous(branch.branchId()));
		reopened.retainAll(this.soldOut.onMenuTargets(branch.branchId()));
		reopened.removeAll(stopped);
		int sent = 0;
		if (!stopped.isEmpty()) {
			String time = slot.toLocalTime().format(HH_MM);
			Map<String, String> values = Map.of("digestTime", time, "branchName", branch.name(), "soldOutCount",
					Integer.toString(stopped.size()), "reopenedCount", Integer.toString(reopened.size()));
			String slotKey = slot.toLocalDate() + "|" + time;
			sent = this.writer.notifyAll(this.staff.withPermissionAt(Permission.SOLD_OUT_MANAGE, branch.branchId())
				.stream()
				.map(userId -> new NewNotification(TYPE, PRIORITY, userId, Persona.STAFF, Channel.staffUser(userId),
						branch.branchId(), SOURCE, branch.branchId(),
						TYPE + "|" + SOURCE + "|" + branch.branchId() + "|" + slotKey + "|" + userId, values,
						"/branches/" + branch.branchId() + "/sold-out"))
				.toList());
		}
		return record(branch.branchId(), slot, stopped, reopened.size(), now) ? sent : -1;
	}

	/** The latest 09:00 or 21:00 at or before {@code now} in {@code zone} (yesterday's 21:00 before 09:00). */
	static ZonedDateTime latestSlot(Instant now, ZoneId zone) {
		ZonedDateTime local = now.atZone(zone);
		LocalDate today = local.toLocalDate();
		for (int i = SLOTS.size() - 1; i >= 0; i--) {
			ZonedDateTime slot = today.atTime(SLOTS.get(i)).atZone(zone);
			if (!slot.isAfter(local)) {
				return slot;
			}
		}
		return today.minusDays(1).atTime(SLOTS.getLast()).atZone(zone);
	}

	private static ZoneId zoneOf(BranchLabel branch) {
		try {
			return (branch.timezone() != null) ? ZoneId.of(branch.timezone()) : BranchTime.DEFAULT_ZONE;
		}
		catch (DateTimeException ex) {
			return BranchTime.DEFAULT_ZONE;
		}
	}

	private boolean done(UUID branchId, ZonedDateTime slot) {
		return this.jdbc.sql("""
				SELECT COUNT(*) FROM ntf_sold_out_digest
				WHERE branch_id = :branch AND digest_date = :date AND digest_slot = :slot""")
			.param("branch", UuidBinary.toBytes(branchId))
			.param("date", slot.toLocalDate())
			.param("slot", slot.toLocalTime().format(HH_MM))
			.query(Long.class)
			.single() > 0;
	}

	/** The stopped items of the Branch's previous digest; none before its first. */
	private List<String> previous(UUID branchId) {
		return this.jdbc.sql("""
				SELECT stopped_targets FROM ntf_sold_out_digest WHERE branch_id = :branch
				ORDER BY digest_date DESC, digest_slot DESC LIMIT 1""")
			.param("branch", UuidBinary.toBytes(branchId))
			.query(String.class)
			.optional()
			.map(json -> this.mapper.readValue(json, KEYS))
			.orElse(List.of());
	}

	private boolean record(UUID branchId, ZonedDateTime slot, Set<String> stopped, int reopened, Instant now) {
		try {
			this.jdbc.sql("""
					INSERT INTO ntf_sold_out_digest (id, branch_id, digest_date, digest_slot, stopped_targets,
					  sold_out_count, reopened_count, created_at)
					VALUES (:id, :branch, :date, :slot, :targets, :soldOut, :reopened, :now)""")
				.param("id", UuidBinary.toBytes(UuidV7.generate()))
				.param("branch", UuidBinary.toBytes(branchId))
				.param("date", slot.toLocalDate())
				.param("slot", slot.toLocalTime().format(HH_MM))
				.param("targets", this.mapper.writeValueAsString(stopped.stream().sorted().toList()))
				.param("soldOut", stopped.size())
				.param("reopened", reopened)
				.param("now", LocalDateTime.ofInstant(now, java.time.ZoneOffset.UTC))
				.update();
			return true;
		}
		catch (DuplicateKeyException ex) {
			return false; // recorded meanwhile
		}
	}

}
