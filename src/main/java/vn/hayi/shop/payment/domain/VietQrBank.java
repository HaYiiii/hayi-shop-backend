package vn.hayi.shop.payment.domain;

import java.util.Arrays;
import java.util.Optional;

/**
 * The banks a Branch's QR receiver can be at, by VietQR short code, with their NAPAS BIN (the acquirer id in the
 * payload). The same list as the Backoffice payment config (FE #121, user decision 2026-12-14); keep both in step.
 */
public enum VietQrBank {

	VCB("970436", "Vietcombank"),
	BIDV("970418", "BIDV"),
	ICB("970415", "VietinBank"),
	TCB("970407", "Techcombank"),
	MB("970422", "MB Bank"),
	ACB("970416", "ACB"),
	VPB("970432", "VPBank"),
	TPB("970423", "TPBank"),
	STB("970403", "Sacombank"),
	VIB("970441", "VIB");

	private final String bin;

	private final String displayName;

	VietQrBank(String bin, String displayName) {
		this.bin = bin;
		this.displayName = displayName;
	}

	/** The bank with this short code; empty when it is not in the list. */
	public static Optional<VietQrBank> of(String code) {
		return Arrays.stream(values()).filter(bank -> bank.name().equals(code)).findFirst();
	}

	public String code() {
		return name();
	}

	public String bin() {
		return this.bin;
	}

	public String displayName() {
		return this.displayName;
	}

}
