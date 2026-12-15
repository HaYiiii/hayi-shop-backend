package vn.hayi.shop.payment.domain;

import java.nio.charset.StandardCharsets;

/**
 * Builds VietQR payloads (NAPAS 247, EMVCo merchant-presented QR): every field is {@code id + 2-digit length + value},
 * the last one a CRC-16/CCITT-FALSE over everything before it, its own {@code 6304} header included.
 */
public final class VietQrPayload {

	/** NAPAS's globally unique identifier in field 38. */
	private static final String NAPAS_GUID = "A000000727";

	/** Field 38 service code: transfer to a bank account. */
	private static final String ACCOUNT_TRANSFER = "QRIBFTTA";

	private VietQrPayload() {
	}

	/**
	 * A one-time (dynamic) QR paying {@code amount} VND into {@code accountNo} at {@code bank}, with {@code content} as
	 * the transfer content (field 62, purpose of transaction).
	 */
	public static String transfer(VietQrBank bank, String accountNo, long amount, String content) {
		if (amount <= 0) {
			throw new IllegalArgumentException("A VietQR transfer needs a positive amount, got " + amount);
		}
		String beneficiary = field("00", bank.bin()) + field("01", accountNo);
		String merchantAccount = field("00", NAPAS_GUID) + field("01", beneficiary) + field("02", ACCOUNT_TRANSFER);
		String body = field("00", "01") // payload format indicator
				+ field("01", "12") // point of initiation: dynamic, used once
				+ field("38", merchantAccount) + field("53", "704") // VND
				+ field("54", Long.toString(amount)) + field("58", "VN") + field("62", field("08", content))
				+ "6304";
		return body + crc16(body);
	}

	/** CRC-16/CCITT-FALSE (poly 0x1021, init 0xFFFF) of the UTF-8 bytes, as 4 upper-case hex digits. */
	static String crc16(String text) {
		int crc = 0xFFFF;
		for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
			crc ^= (b & 0xFF) << 8;
			for (int bit = 0; bit < 8; bit++) {
				crc = ((crc & 0x8000) != 0) ? (crc << 1) ^ 0x1021 : crc << 1;
				crc &= 0xFFFF;
			}
		}
		return String.format("%04X", crc);
	}

	private static String field(String id, String value) {
		if (value.length() > 99) {
			throw new IllegalArgumentException("VietQR field " + id + " is longer than 99 characters");
		}
		return id + String.format("%02d", value.length()) + value;
	}

}
