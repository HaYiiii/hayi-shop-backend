package vn.hayi.shop.platform.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import tools.jackson.databind.json.JsonMapper;

/**
 * The fingerprint of a request (Decision AY3): SHA-256 hex of the method, the path and the body as JSON with every
 * object's keys sorted, each part length-prefixed so no two different requests write the same text.
 */
public final class RequestFingerprint {

	private RequestFingerprint() {
	}

	/** @param body the parsed request body, or {@code null} when there is none */
	public static String of(String method, String path, Object body, JsonMapper mapper) {
		String json = (body != null) ? mapper.writeValueAsString(sorted(mapper.convertValue(body, Object.class))) : "";
		StringBuilder text = new StringBuilder();
		for (String part : List.of(method, path, json)) {
			text.append(part.length()).append(':').append(part).append('\n');
		}
		try {
			return HexFormat.of()
				.formatHex(MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(StandardCharsets.UTF_8)));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 is always available", ex);
		}
	}

	private static Object sorted(Object value) {
		if (value instanceof Map<?, ?> map) {
			Map<String, Object> keys = new TreeMap<>();
			map.forEach((key, child) -> keys.put(String.valueOf(key), sorted(child)));
			return keys;
		}
		if (value instanceof List<?> list) {
			List<Object> items = new ArrayList<>(list.size());
			list.forEach(item -> items.add(sorted(item)));
			return items;
		}
		return value;
	}

}
