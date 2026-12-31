package vn.hayi.shop.notification.web.backoffice;

import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

import vn.hayi.shop.notification.application.NotificationSettings;
import vn.hayi.shop.notification.application.NotificationSettings.PreferenceChange;
import vn.hayi.shop.notification.application.NotificationSettings.Settings;
import vn.hayi.shop.notification.web.QuietHoursFormat;
import vn.hayi.shop.platform.security.AuthenticatedSession;
import vn.hayi.shop.platform.web.VersionTags;
import vn.hayi.shop.platform.web.spec.backoffice.api.NotificationSettingsApi;
import vn.hayi.shop.platform.web.spec.backoffice.model.NotificationCategoryDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.NotificationChannelDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.NotificationPreferenceDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.NotificationSettingsDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.NotificationSettingsUpdateDto;
import vn.hayi.shop.platform.web.spec.backoffice.model.QuietHoursDto;

/** The signed-in Staff user's notification settings (API 15 §2): the user's own, as on their Customer side. */
@RestController
class BackofficeNotificationSettingsController implements NotificationSettingsApi {

	private final NotificationSettings settings;

	BackofficeNotificationSettingsController(NotificationSettings settings) {
		this.settings = settings;
	}

	@Override
	public ResponseEntity<NotificationSettingsDto> getMyStaffNotificationSettings() {
		return respond(this.settings.get(userId()));
	}

	@Override
	public ResponseEntity<NotificationSettingsDto> updateMyStaffNotificationSettings(NotificationSettingsUpdateDto body,
			String ifMatch, String xCSRFToken) {
		var expected = VersionTags.require(ifMatch);
		QuietHoursFormat.requireNoNullItems("preferences", body.getPreferences());
		QuietHoursDto quiet = body.getQuietHours();
		LocalTime start = (quiet != null) ? QuietHoursFormat.parse("quietHours.start", quiet.getStart()) : null;
		LocalTime end = (quiet != null) ? QuietHoursFormat.parse("quietHours.end", quiet.getEnd()) : null;
		List<PreferenceChange> changes = body.getPreferences()
			.stream()
			.map(change -> new PreferenceChange(change.getCategory().getValue(), change.getChannel().getValue(),
					change.getEnabled()))
			.toList();
		return respond(this.settings.update(userId(), expected, body.getLocale().getValue(), start, end, changes));
	}

	private static UUID userId() {
		return AuthenticatedSession.require().userId();
	}

	private static ResponseEntity<NotificationSettingsDto> respond(Settings settings) {
		NotificationSettingsDto dto = new NotificationSettingsDto(
				NotificationSettingsDto.LocaleEnum.fromValue(settings.locale()),
				(settings.quietStart() != null) ? new QuietHoursDto(QuietHoursFormat.format(settings.quietStart()),
						QuietHoursFormat.format(settings.quietEnd())) : null,
				settings.preferences()
					.stream()
					.map(preference -> new NotificationPreferenceDto(
							NotificationCategoryDto.fromValue(preference.category()),
							NotificationChannelDto.fromValue(preference.channel()), preference.enabled(),
							preference.mandatory()))
					.toList());
		return ResponseEntity.ok().eTag(VersionTags.of(settings.version())).body(dto);
	}

}
