package vn.hayi.shop.platform.seed;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code hayi.seed.staging.*} (BE #198): {@code enabled} runs the seed at startup. The VietQR receiver (Decision BF5:
 * {@code qrBankCode} from the VietQR bank list) comes from the environment because it is the shop's real account; while
 * any of the three is blank, {@code MANUAL_QR_TRANSFER} is not seeded. {@code staffEmailDomain} is the domain of the
 * seeded staff logins.
 */
@ConfigurationProperties("hayi.seed.staging")
public record StagingSeedProperties(boolean enabled, String qrBankCode, String qrAccountNo, String qrAccountName,
		String staffEmailDomain) {

	public boolean hasQrReceiver() {
		return notBlank(this.qrBankCode) && notBlank(this.qrAccountNo) && notBlank(this.qrAccountName);
	}

	public String staffEmail(String localPart) {
		return localPart + "@" + (notBlank(this.staffEmailDomain) ? this.staffEmailDomain : "uat.hayi.vn");
	}

	private static boolean notBlank(String value) {
		return value != null && !value.isBlank();
	}

}
