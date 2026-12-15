package vn.hayi.shop.payment.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

/**
 * The VietQR (NAPAS, EMVCo merchant-presented) payload a Customer's banking app scans (API 05 §2): account transfer to
 * the Branch's receiver, with the amount and the transaction code as transfer content, sealed by a CRC.
 */
class VietQrPayloadTest {

	@Test
	void checksumIsCrc16CcittFalse() {
		// The published check value of CRC-16/CCITT-FALSE (poly 0x1021, init 0xFFFF): "123456789" → 29B1.
		assertThat(VietQrPayload.crc16("123456789")).isEqualTo("29B1");
	}

	@Test
	void transferToAVietcombankAccountWithAmountAndContent() {
		String payload = VietQrPayload.transfer(VietQrBank.of("VCB").orElseThrow(), "0123456789", 117_000,
				"HYPAY7K2M9");

		assertThat(payload).isEqualTo("000201" + "010212"
				+ "3854" + "0010A000000727" + "0124" + "0006970436" + "01100123456789" + "0208QRIBFTTA"
				+ "5303704" + "5406117000" + "5802VN" + "6214" + "0810HYPAY7K2M9" + "63044236");
	}

	@Test
	void theChecksumCoversEverythingBeforeIt() {
		String payload = VietQrPayload.transfer(VietQrBank.of("MB").orElseThrow(), "9704229999", 58_500, "HYPAYABCDEFGH");

		String body = payload.substring(0, payload.length() - 4);
		assertThat(body).endsWith("6304").contains("0006970422");
		assertThat(payload).endsWith(VietQrPayload.crc16(body));
	}

	@Test
	void banksAreTheShortCodesTheBackofficeOffers() {
		// The same ten codes as the Backoffice payment config (FE #121, PR hayi-shop-frontend#129).
		assertThat(VietQrBank.values()).extracting(VietQrBank::code)
			.containsExactly("VCB", "BIDV", "ICB", "TCB", "MB", "ACB", "VPB", "TPB", "STB", "VIB");
		assertThat(VietQrBank.of("ICB").orElseThrow().bin()).isEqualTo("970415");
		assertThat(VietQrBank.of("XYZ")).isEmpty();
	}

	@Test
	void noAmountIsNoTransfer() {
		assertThatThrownBy(() -> VietQrPayload.transfer(VietQrBank.VCB, "0123456789", 0, "HYPAY7K2M9"))
			.isInstanceOf(IllegalArgumentException.class);
	}

}
