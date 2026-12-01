package vn.hayi.shop.shared.hash;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Builds a SHA-256 fingerprint from fields in a fixed order, each written with its length ({@code 5:Ngọc;}) and
 * {@code null} as {@code ~;}, so no value — a name with {@code |} or a newline, say — can be mistaken for a field
 * boundary: two different field lists never write the same text. Shared by the checkout fingerprint (Decision AZ5)
 * and the idempotency request fingerprint (Decision AY3).
 */
public final class Fingerprint {

	private final StringBuilder text = new StringBuilder();

	private Fingerprint() {
	}

	/** @param scheme names the field layout, so two layouts never collide */
	public static Fingerprint of(String scheme) {
		return new Fingerprint().add(scheme);
	}

	public Fingerprint add(Object value) {
		if (value == null) {
			this.text.append("~;");
		}
		else {
			String string = String.valueOf(value);
			this.text.append(string.length()).append(':').append(string).append(';');
		}
		return this;
	}

	/** Lowercase hex, 64 characters. */
	public String sha256Hex() {
		try {
			return HexFormat.of()
				.formatHex(MessageDigest.getInstance("SHA-256")
					.digest(this.text.toString().getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 is always available", ex);
		}
	}

}
