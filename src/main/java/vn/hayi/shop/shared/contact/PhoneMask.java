package vn.hayi.shop.shared.contact;

/**
 * How Backoffice shows a phone to Staff without {@code CUSTOMER_PII_VIEW} (API README §10, API 04 §3.1): the national
 * form with only the first 3 and last 3 digits kept, e.g. {@code +84901234567} → {@code 090****567}.
 */
public final class PhoneMask {

	private PhoneMask() {
	}

	/** The national form of an E.164 Vietnamese phone ({@code +84…} → {@code 0…}); anything else as given. */
	public static String national(String phone) {
		if (phone == null) {
			return null;
		}
		return phone.startsWith("+84") ? "0" + phone.substring(3) : phone;
	}

	/** {@code null} stays {@code null}; 6 digits or fewer are fully masked. */
	public static String mask(String phone) {
		String national = national(phone);
		if (national == null) {
			return null;
		}
		if (national.length() <= 6) {
			return "*".repeat(national.length());
		}
		return national.substring(0, 3) + "*".repeat(national.length() - 6) + national.substring(national.length() - 3);
	}

}
