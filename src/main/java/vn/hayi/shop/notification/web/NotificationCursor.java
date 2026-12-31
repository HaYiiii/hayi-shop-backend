package vn.hayi.shop.notification.web;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import vn.hayi.shop.notification.application.NotificationCenter.Position;
import vn.hayi.shop.platform.web.InvalidFieldsException;

/**
 * The opaque {@code cursor} of the Notification Center (API README §5): the keyset position ({@code createdAt}, id)
 * of the previous page's last notification, URL-safe Base64. Clients must not build or read it.
 */
public final class NotificationCursor {

	private static final String VERSION = "n1";

	/** The range of a MySQL {@code DATETIME}. */
	private static final Instant EARLIEST = Instant.parse("1000-01-01T00:00:00Z");

	private static final Instant LATEST = Instant.parse("9999-12-31T23:59:59Z");

	private NotificationCursor() {
	}

	public static String encode(Position position) {
		if (position == null) {
			return null;
		}
		String raw = VERSION + "|" + position.createdAt() + "|" + position.notificationId();
		return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * @return {@code null} for the first page
	 * @throws InvalidFieldsException {@code 400} on a cursor this endpoint did not give out
	 */
	public static Position decode(String cursor) {
		if (cursor == null || cursor.isEmpty()) {
			return null;
		}
		try {
			String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|");
			if (parts.length != 3 || !VERSION.equals(parts[0])) {
				throw invalid();
			}
			Instant createdAt = Instant.parse(parts[1]);
			if (createdAt.isBefore(EARLIEST) || createdAt.isAfter(LATEST)) {
				throw invalid(); // outside what the DATETIME column holds: never given out
			}
			return new Position(createdAt, UUID.fromString(parts[2]));
		}
		catch (IllegalArgumentException | DateTimeParseException ex) {
			throw invalid();
		}
	}

	private static InvalidFieldsException invalid() {
		return new InvalidFieldsException(List.of(new InvalidFieldsException.Violation("cursor", "INVALID")));
	}

}
