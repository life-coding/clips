package dev.clipsplatform.app.visibility.report;

// 비교 기간(RP-D4 달력 단위)과 머리 글자.

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ReportPeriodsTest {

    private static WidgetQuery.Range range(String from, String to) {
        return new WidgetQuery.Range(Instant.parse(from), Instant.parse(to));
    }

    @Test
    @DisplayName("하루·월요일 주·달이면 바로 앞 같은 달력 단위, 그 밖은 같은 길이 앞")
    void compare() {
        // 어제(12-28 KST) ↔ 그제
        assertEquals(range("2026-12-26T15:00:00Z", "2026-12-27T15:00:00Z"),
                ReportPeriods.compare(range("2026-12-27T15:00:00Z", "2026-12-28T15:00:00Z"), ReportFixture.SEOUL));
        // 지난달(11월 30일) ↔ 10월(31일) — 길이가 달라도
        assertEquals(range("2026-09-30T15:00:00Z", "2026-10-31T15:00:00Z"),
                ReportPeriods.compare(range("2026-10-31T15:00:00Z", "2026-11-30T15:00:00Z"), ReportFixture.SEOUL));
        // 화요일 시작 7일은 달력 주가 아니다 → 같은 길이 앞
        assertEquals(range("2026-12-15T15:00:00Z", "2026-12-22T15:00:00Z"),
                ReportPeriods.compare(range("2026-12-22T15:00:00Z", "2026-12-29T15:00:00Z"), ReportFixture.SEOUL));
        // 날 경계가 아니면 같은 길이 앞
        assertEquals(range("2026-12-27T01:00:00Z", "2026-12-27T02:00:00Z"),
                ReportPeriods.compare(range("2026-12-27T02:00:00Z", "2026-12-27T03:00:00Z"), ReportFixture.SEOUL));
    }

    @Test
    @DisplayName("머리 글자: 날 경계면 날짜(끝은 하루 앞), 아니면 분까지 — 시스템 시간대")
    void describe() {
        assertEquals("2026-12-21 ~ 2026-12-27",
                ReportPeriods.describe(range("2026-12-20T15:00:00Z", "2026-12-27T15:00:00Z"), ReportFixture.SEOUL));
        assertEquals("2026-12-28",
                ReportPeriods.describe(range("2026-12-27T15:00:00Z", "2026-12-28T15:00:00Z"), ReportFixture.SEOUL));
        assertEquals("2026-12-27 11:00 ~ 2026-12-27 12:00",
                ReportPeriods.describe(range("2026-12-27T02:00:00Z", "2026-12-27T03:00:00Z"), ReportFixture.SEOUL));
        assertEquals(Optional.of(30L), ReportPeriods.dayCount(range("2026-10-31T15:00:00Z", "2026-11-30T15:00:00Z"),
                ReportFixture.SEOUL));
    }
}
