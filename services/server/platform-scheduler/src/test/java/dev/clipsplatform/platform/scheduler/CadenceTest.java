package dev.clipsplatform.platform.scheduler;

// 주기 계산(RP-R4·RP-N9): 다음 시각, 말일, 일광 절약 시간, 직전 달력 기간.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CadenceTest {

    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @Test
    @DisplayName("매주 월 09:00: 다음 시각과 지난주(월 0시 ~ 월 0시)")
    void weekly() {
        Cadence cadence = Cadence.weekly(DayOfWeek.MONDAY, LocalTime.of(9, 0));
        // 2026-12-25(금) 12:00 KST → 다음 실행 2026-12-28(월) 09:00 KST.
        Instant next = cadence.nextAfter(Instant.parse("2026-12-25T03:00:00Z"), SEOUL);
        assertEquals(Instant.parse("2026-12-28T00:00:00Z"), next);
        // 그 시각 바로 그때는 "뒤"가 아니다 — 다음 주로.
        assertEquals(Instant.parse("2027-01-04T00:00:00Z"), cadence.nextAfter(next, SEOUL));
        Cadence.Period period = cadence.previousPeriod(next, SEOUL);
        assertEquals(Instant.parse("2026-12-20T15:00:00Z"), period.from(), "12-21(월) 0시 KST");
        assertEquals(Instant.parse("2026-12-27T15:00:00Z"), period.to(), "12-28(월) 0시 KST");
        assertEquals(7, period.days());
    }

    @Test
    @DisplayName("매월 말일: 2월은 28일, 지난달은 1일 ~ 다음 달 1일")
    void monthlyLastDay() {
        Cadence cadence = Cadence.monthly(Cadence.LAST_DAY, LocalTime.of(23, 30));
        Instant next = cadence.nextAfter(Instant.parse("2027-02-01T00:00:00Z"), SEOUL);
        assertEquals(Instant.parse("2027-02-28T14:30:00Z"), next);
        Cadence first = Cadence.monthly(1, LocalTime.of(8, 0));
        Cadence.Period period = first.previousPeriod(Instant.parse("2027-03-01T00:00:00Z"), SEOUL);
        assertEquals(Instant.parse("2027-01-31T15:00:00Z"), period.from());
        assertEquals(Instant.parse("2027-02-28T15:00:00Z"), period.to());
        assertEquals(28, period.days());
    }

    @Test
    @DisplayName("직전 실행 시각(놓친 실행 판단)")
    void latest() {
        Cadence daily = Cadence.daily(LocalTime.of(9, 0));
        assertEquals(Instant.parse("2026-12-25T00:00:00Z"), daily.latestAtOrBefore(Instant.parse("2026-12-25T00:00:00Z"), SEOUL));
        assertEquals(Instant.parse("2026-12-24T00:00:00Z"), daily.latestAtOrBefore(Instant.parse("2026-12-24T23:59:00Z"), SEOUL));
        Cadence.Period yesterday = daily.previousPeriod(Instant.parse("2026-12-25T00:00:00Z"), SEOUL);
        assertEquals(Instant.parse("2026-12-23T15:00:00Z"), yesterday.from());
        assertEquals(1, yesterday.days());
    }

    @Test
    @DisplayName("일광 절약 시간: 없는 시각은 그 뒤 첫 시각, 두 번 있는 시각은 앞의 것")
    void daylightSaving() {
        ZoneId newYork = ZoneId.of("America/New_York");
        // 2027-03-14 02:30은 없다(02:00 → 03:00) → 03:30 EDT = 07:30Z.
        Cadence gap = Cadence.daily(LocalTime.of(2, 30));
        assertEquals(Instant.parse("2027-03-14T07:30:00Z"), gap.nextAfter(Instant.parse("2027-03-14T05:00:00Z"), newYork));
        // 2027-11-07 01:30은 두 번 → 앞의 것(EDT, UTC-4) = 05:30Z.
        Cadence overlap = Cadence.daily(LocalTime.of(1, 30));
        assertEquals(Instant.parse("2027-11-07T05:30:00Z"), overlap.nextAfter(Instant.parse("2027-11-07T04:00:00Z"), newYork));
    }

    @Test
    @DisplayName("칸 짝이 안 맞으면 거절")
    void rejectsMismatch() {
        assertThrows(IllegalArgumentException.class, () -> Cadence.monthly(29, LocalTime.NOON));
        assertThrows(IllegalArgumentException.class, () -> Cadence.daily(LocalTime.of(9, 0, 30)));
        assertThrows(IllegalArgumentException.class, () -> new Cadence(Cadence.Kind.WEEKLY, LocalTime.NOON,
                java.util.Optional.empty(), java.util.Optional.empty()));
    }
}
