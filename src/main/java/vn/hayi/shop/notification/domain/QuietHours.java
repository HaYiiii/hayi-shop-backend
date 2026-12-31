package vn.hayi.shop.notification.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Optional;

/**
 * A user's quiet hours (§14.6), local time, {@code start} inclusive and {@code end} exclusive; when {@code start} is
 * after {@code end} they cross midnight ({@code 22:00–07:00}). A non-critical notification created inside waits until
 * the next {@code end}.
 */
public record QuietHours(LocalTime start, LocalTime end) {

	public QuietHours {
		if (start == null || end == null || start.equals(end)) {
			throw new IllegalArgumentException("Quiet hours need a start and an end that differ");
		}
	}

	/** Whether the local time {@code time} falls inside. */
	public boolean contains(LocalTime time) {
		return this.start.isBefore(this.end) ? !time.isBefore(this.start) && time.isBefore(this.end)
				: !time.isBefore(this.start) || time.isBefore(this.end);
	}

	/** When a notification created at {@code now} may go out: the next {@code end}, or empty when not inside. */
	public Optional<Instant> releaseAt(Instant now, ZoneId zone) {
		LocalDateTime local = LocalDateTime.ofInstant(now, zone);
		if (!contains(local.toLocalTime())) {
			return Optional.empty();
		}
		LocalDate day = local.toLocalTime().isBefore(this.end) ? local.toLocalDate() : local.toLocalDate().plusDays(1);
		return Optional.of(day.atTime(this.end).atZone(zone).toInstant());
	}

}
