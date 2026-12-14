package vn.hayi.shop.payment.domain;

/** The bank account a {@code MANUAL_QR_TRANSFER} pays into (ERD 09 {@code qr_receiver_info}, API 05 §3.5). */
public record QrReceiver(String bankCode, String accountNo, String accountName) {

}
