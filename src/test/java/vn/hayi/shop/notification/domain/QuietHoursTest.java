package vn.hayi.shop.notification.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;

import org.junit.jupiter.api.Test;

/** Quiet hours (§14.6): local time, start inclusive, end exclusive, possibly across midnight. */
class QuietHoursTest {

	private static final ZoneId HCM = ZoneId.of("Asia/Ho_Chi_Minh");

	private static final QuietHours NIGHT = new QuietHours(LocalTime.of(22, 0), LocalTime.of(7, 0));

	@Test
	void aNoticeLateInTheEveningWaitsUntilTheNextMorning() {
		assertThat(NIGHT.releaseAt(at("2027-01-05T23:30"), HCM)).contains(at("2027-01-06T07:00"));
	}

	@Test
	void aNoticeAfterMidnightWaitsUntilTheSameMorning() {
		assertThat(NIGHT.releaseAt(at("2027-01-06T03:00"), HCM)).contains(at("2027-01-06T07:00"));
	}

	@Test
	void theStartIsInsideAndTheEndIsNot() {
		assertThat(NIGHT.releaseAt(at("2027-01-05T22:00"), HCM)).contains(at("2027-01-06T07:00"));
		assertThat(NIGHT.releaseAt(at("2027-01-06T07:00"), HCM)).isEmpty();
		assertThat(NIGHT.releaseAt(at("2027-01-06T12:00"), HCM)).isEmpty();
	}

	@Test
	void quietHoursWithinOneDayHoldOnlyBetweenThem() {
		QuietHours lunch = new QuietHours(LocalTime.of(12, 0), LocalTime.of(13, 30));
		assertThat(lunch.releaseAt(at("2027-01-06T12:15"), HCM)).contains(at("2027-01-06T13:30"));
		assertThat(lunch.releaseAt(at("2027-01-06T11:59"), HCM)).isEmpty();
		assertThat(lunch.releaseAt(at("2027-01-06T23:00"), HCM)).isEmpty();
	}

	@Test
	void quietHoursNeedAStartAndADifferentEnd() {
		assertThatIllegalArgumentException().isThrownBy(() -> new QuietHours(LocalTime.NOON, LocalTime.NOON));
		assertThatIllegalArgumentException().isThrownBy(() -> new QuietHours(null, LocalTime.NOON));
	}

	private static Instant at(String local) {
		return LocalDateTime.parse(local).atZone(HCM).toInstant();
	}

}
