package vn.hayi.shop.order.web.customer;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import vn.hayi.shop.order.application.CustomerOrderQueries.Position;
import vn.hayi.shop.platform.web.InvalidFieldsException;

/**
 * The opaque {@code cursor} of the order history (API README §5): the keyset position ({@code placedAt}, id) of the
 * previous page's last Order, URL-safe Base64. Clients must not build or read it.
 */
final class OrderCursor {

	private static final String VERSION = "o1";

	private OrderCursor() {
	}

	static String encode(Position position) {
		if (position == null) {
			return null;
		}
		String raw = VERSION + "|" + position.placedAt() + "|" + position.orderId();
		return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * @return {@code null} for the first page
	 * @throws InvalidFieldsException {@code 400} on a cursor this endpoint did not give out
	 */
	static Position decode(String cursor) {
		if (cursor == null || cursor.isEmpty()) {
			return null;
		}
		try {
			String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|");
			if (parts.length != 3 || !VERSION.equals(parts[0])) {
				throw invalid();
			}
			return new Position(Instant.parse(parts[1]), UUID.fromString(parts[2]));
		}
		catch (IllegalArgumentException | DateTimeParseException ex) {
			throw invalid();
		}
	}

	private static InvalidFieldsException invalid() {
		return new InvalidFieldsException(List.of(new InvalidFieldsException.Violation("cursor", "INVALID")));
	}

}
