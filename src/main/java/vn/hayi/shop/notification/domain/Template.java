package vn.hayi.shop.notification.domain;

import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A stored notification template (Notification §14.8, ERD 14): keyed by type, channel and locale, versioned. Logic-less:
 * {@code {{name}}} is replaced by a value and nothing in a template is ever executed; an unknown name renders empty.
 */
public record Template(UUID id, String subject, String body) {

	private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([A-Za-z][A-Za-z0-9]*)\\s*}}");

	public String renderSubject(Map<String, String> values) {
		return (this.subject != null) ? render(this.subject, values) : "";
	}

	public String renderBody(Map<String, String> values) {
		return render(this.body, values);
	}

	static String render(String text, Map<String, String> values) {
		Matcher matcher = PLACEHOLDER.matcher(text);
		StringBuilder out = new StringBuilder();
		while (matcher.find()) {
			String value = values.getOrDefault(matcher.group(1), "");
			matcher.appendReplacement(out, Matcher.quoteReplacement((value != null) ? value : ""));
		}
		matcher.appendTail(out);
		return out.toString();
	}

}
