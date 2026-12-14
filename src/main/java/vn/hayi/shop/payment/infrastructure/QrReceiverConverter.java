package vn.hayi.shop.payment.infrastructure;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;

import tools.jackson.databind.json.JsonMapper;
import vn.hayi.shop.payment.domain.QrReceiver;

/** Stores a {@link QrReceiver} in the JSON column {@code qr_receiver_info} (ERD 09). */
@Converter(autoApply = true)
class QrReceiverConverter implements AttributeConverter<QrReceiver, String> {

	private static final JsonMapper JSON = JsonMapper.builder().build();

	@Override
	public String convertToDatabaseColumn(QrReceiver receiver) {
		return (receiver != null) ? JSON.writeValueAsString(receiver) : null;
	}

	@Override
	public QrReceiver convertToEntityAttribute(String json) {
		return (json != null) ? JSON.readValue(json, QrReceiver.class) : null;
	}

}
