package dev.clipsplatform.app.visibility.report;

// 보고서 기간 규칙 (reports.yaml §2, RP-N9·RP-D3·RP-D4): 시스템 시간대 하나로 센다.
// 비교 기간 = 기간이 그 시간대의 하루·월요일 시작 한 주·한 달과 꼭 맞으면 바로 앞 같은 달력 단위(길이가 달라도),
// 그 밖이면 바로 앞 같은 길이(화면 previousRange, README §4.3). 머리 글자는 화면 describeRange와 같은 모양이다.

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Optional;

/** 기간 계산. 상태가 없다. */
final class ReportPeriods {

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private ReportPeriods() {
    }

    /** 비교 기간(RP-D4). */
    static WidgetQuery.Range compare(WidgetQuery.Range range, ZoneId zone) {
        Optional<LocalDate[]> days = calendarDays(range, zone);
        if (days.isPresent()) {
            LocalDate from = days.get()[0];
            LocalDate to = days.get()[1];
            if (to.equals(from.plusDays(1))) {
                return days(from.minusDays(1), from, zone);
            }
            if (from.getDayOfWeek() == DayOfWeek.MONDAY && to.equals(from.plusWeeks(1))) {
                return days(from.minusWeeks(1), from, zone);
            }
            if (from.getDayOfMonth() == 1 && to.equals(from.plusMonths(1))) {
                return days(from.minusMonths(1), from, zone);
            }
        }
        Duration span = Duration.between(range.from(), range.to());
        return new WidgetQuery.Range(range.from().minus(span), range.from());
    }

    /** 달력 날 수. 날 경계가 아니면 빈 값. */
    static Optional<Long> dayCount(WidgetQuery.Range range, ZoneId zone) {
        return calendarDays(range, zone).map(days -> ChronoUnit.DAYS.between(days[0], days[1]));
    }

    /** 머리 글자: 날 경계면 날짜만("2026-12-21 ~ 2026-12-27", 끝은 포함하지 않아 하루 앞으로), 아니면 분까지. */
    static String describe(WidgetQuery.Range range, ZoneId zone) {
        Optional<LocalDate[]> days = calendarDays(range, zone);
        if (days.isPresent()) {
            LocalDate first = days.get()[0];
            LocalDate last = days.get()[1].minusDays(1);
            return first.equals(last) ? DAY.format(first) : DAY.format(first) + " ~ " + DAY.format(last);
        }
        return MINUTE.format(range.from().atZone(zone)) + " ~ " + MINUTE.format(range.to().atZone(zone));
    }

    /** 시각 하나(분까지, 시간대 기준). */
    static String minute(java.time.Instant at, ZoneId zone) {
        return MINUTE.format(at.atZone(zone));
    }

    /** 벽시계 값(xlsx 날짜 칸). */
    static LocalDateTime local(java.time.Instant at, ZoneId zone) {
        return LocalDateTime.ofInstant(at, zone);
    }

    private static Optional<LocalDate[]> calendarDays(WidgetQuery.Range range, ZoneId zone) {
        ZonedDateTime from = range.from().atZone(zone);
        ZonedDateTime to = range.to().atZone(zone);
        if (!isMidnight(from) || !isMidnight(to)) {
            return Optional.empty();
        }
        return Optional.of(new LocalDate[] {from.toLocalDate(), to.toLocalDate()});
    }

    private static boolean isMidnight(ZonedDateTime at) {
        return at.toLocalTime().equals(java.time.LocalTime.MIDNIGHT)
                || at.toInstant().equals(at.toLocalDate().atStartOfDay(at.getZone()).toInstant());
    }

    private static WidgetQuery.Range days(LocalDate from, LocalDate to, ZoneId zone) {
        return new WidgetQuery.Range(from.atStartOfDay(zone).toInstant(), to.atStartOfDay(zone).toInstant());
    }
}
