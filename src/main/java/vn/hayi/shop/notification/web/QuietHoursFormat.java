package vn.hayi.shop.notification.web;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;

import vn.hayi.shop.shared.error.CommonErrorCode;
import vn.hayi.shop.shared.error.RuleViolationsException;
import vn.hayi.shop.shared.error.RuleViolationsException.Violation;

/** A quiet-hours time as both surfaces write it (API 15 §2): {@code HH:mm}. */
public final class QuietHoursFormat {

	private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

	private QuietHoursFormat() {
	}

	/** @throws RuleViolationsException {@code VALIDATION_FAILED} for a malformed time */
	public static LocalTime parse(String field, String value) {
		try {
			return LocalTime.parse(value, HH_MM);
		}
		catch (DateTimeParseException | NullPointerException ex) {
			throw new RuleViolationsException(CommonErrorCode.VALIDATION_FAILED,
					List.of(new Violation(field, "INVALID")));
		}
	}

	/** {@code null} for {@code null}. */
	public static String format(LocalTime time) {
		return (time != null) ? time.format(HH_MM) : null;
	}

}
