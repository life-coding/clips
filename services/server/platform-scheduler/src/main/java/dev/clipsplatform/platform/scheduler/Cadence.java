package dev.clipsplatform.platform.scheduler;

// 주기 — 매일 HH:mm / 매주 요일 HH:mm / 매월 n일(1~28 또는 말일) HH:mm (docs/spec/report.md RP-R4, spec/openapi/reports.yaml Cadence).
//
// 시각은 시간대 하나로 센다(RP-N9 — 시스템 시간대). 일광 절약 시간: 두 번 있는 시각은 앞의 것, 없는 시각은 그 뒤 첫 시각이다
// (ZonedDateTime.of의 규칙과 같다 — reports.yaml Cadence 설명).

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.TemporalAdjusters;
import java.util.Objects;
import java.util.Optional;

/**
 * 주기 하나. 불변이다.
 *
 * @param kind 종류
 * @param time 그날의 시각(분 단위 — 초는 0)
 * @param weekday {@link Kind#WEEKLY}의 요일. 다른 종류면 빈 값
 * @param dayOfMonth {@link Kind#MONTHLY}의 날(1~28). 말일이면 {@link #LAST_DAY}. 다른 종류면 빈 값
 */
public record Cadence(Kind kind, LocalTime time, Optional<DayOfWeek> weekday, Optional<Integer> dayOfMonth) {

    /** 매월 말일. */
    public static final int LAST_DAY = 0;

    /** 매월 날의 상한(29~31일은 없는 달이 있어 받지 않는다 — 말일을 쓴다, RP-R4). */
    public static final int MAX_DAY_OF_MONTH = 28;

    /** 다음 시각을 찾을 때 거슬러 오르거나 나아가는 상한(무한 고리 방지). 매월이 가장 길다 — 두 달이면 충분하다. */
    private static final int MAX_STEPS = 400;

    /** 주기 종류. */
    public enum Kind {
        DAILY, WEEKLY, MONTHLY
    }

    public Cadence {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(time, "time");
        Objects.requireNonNull(weekday, "weekday");
        Objects.requireNonNull(dayOfMonth, "dayOfMonth");
        if (time.getSecond() != 0 || time.getNano() != 0) {
            throw new IllegalArgumentException("주기 시각은 분 단위다");
        }
        if ((kind == Kind.WEEKLY) != weekday.isPresent()) {
            throw new IllegalArgumentException("요일은 매주에만, 매주에는 꼭 있다");
        }
        if ((kind == Kind.MONTHLY) != dayOfMonth.isPresent()) {
            throw new IllegalArgumentException("날은 매월에만, 매월에는 꼭 있다");
        }
        if (dayOfMonth.isPresent() && (dayOfMonth.get() < LAST_DAY || dayOfMonth.get() > MAX_DAY_OF_MONTH)) {
            throw new IllegalArgumentException("매월 날은 1~28 또는 말일이다: " + dayOfMonth.get());
        }
    }

    public static Cadence daily(LocalTime time) {
        return new Cadence(Kind.DAILY, time, Optional.empty(), Optional.empty());
    }

    public static Cadence weekly(DayOfWeek weekday, LocalTime time) {
        return new Cadence(Kind.WEEKLY, time, Optional.of(weekday), Optional.empty());
    }

    /** @param day 1~28 또는 {@link #LAST_DAY} */
    public static Cadence monthly(int day, LocalTime time) {
        return new Cadence(Kind.MONTHLY, time, Optional.empty(), Optional.of(day));
    }

    /** {@code after}보다 뒤의 첫 실행 시각. */
    public Instant nextAfter(Instant after, ZoneId zone) {
        LocalDate day = after.atZone(zone).toLocalDate();
        for (int i = 0; i < MAX_STEPS; i++, day = day.plusDays(1)) {
            Optional<Instant> slot = slotOn(day, zone);
            if (slot.isPresent() && slot.get().isAfter(after)) {
                return slot.get();
            }
        }
        throw new IllegalStateException("다음 실행 시각을 찾지 못했다: " + this);
    }

    /** {@code now}와 같거나 앞의 마지막 실행 시각(놓친 실행 판단 — RP-R4 "가장 최근 기간 한 번"). */
    public Instant latestAtOrBefore(Instant now, ZoneId zone) {
        LocalDate day = now.atZone(zone).toLocalDate();
        for (int i = 0; i < MAX_STEPS; i++, day = day.minusDays(1)) {
            Optional<Instant> slot = slotOn(day, zone);
            if (slot.isPresent() && !slot.get().isAfter(now)) {
                return slot.get();
            }
        }
        throw new IllegalStateException("앞선 실행 시각을 찾지 못했다: " + this);
    }

    /** 그날이 실행하는 날이면 그 시각. */
    private Optional<Instant> slotOn(LocalDate day, ZoneId zone) {
        boolean runs = switch (kind) {
            case DAILY -> true;
            case WEEKLY -> day.getDayOfWeek() == weekday.orElseThrow();
            case MONTHLY -> {
                int wanted = dayOfMonth.orElseThrow();
                yield wanted == LAST_DAY ? day.equals(day.with(TemporalAdjusters.lastDayOfMonth()))
                        : day.getDayOfMonth() == wanted;
            }
        };
        return runs ? Optional.of(ZonedDateTime.of(day, time, zone).toInstant()) : Optional.empty();
    }

    /**
     * 실행 시각 직전의 달력 기간(RP-R4): 매일 → 어제, 매주 → 지난주(월 0시 ~ 월 0시), 매월 → 지난달(1일 ~ 다음 달 1일).
     * 기준은 실행 시각이 든 날(시간대 기준)이다.
     *
     * @return {@code [from, to)}
     */
    public Period previousPeriod(Instant slot, ZoneId zone) {
        LocalDate today = slot.atZone(zone).toLocalDate();
        return switch (kind) {
            case DAILY -> Period.of(today.minusDays(1), today, zone);
            case WEEKLY -> {
                LocalDate thisMonday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
                yield Period.of(thisMonday.minusWeeks(1), thisMonday, zone);
            }
            case MONTHLY -> {
                LocalDate thisMonth = YearMonth.from(today).atDay(1);
                yield Period.of(thisMonth.minusMonths(1), thisMonth, zone);
            }
        };
    }

    /**
     * 반열린 기간 {@code [from, to)}.
     *
     * @param days 날 수(시간대 기준 달력 날 — 23·25시간 날도 하루)
     */
    public record Period(Instant from, Instant to, long days) {

        static Period of(LocalDate from, LocalDate to, ZoneId zone) {
            return new Period(from.atStartOfDay(zone).toInstant(), to.atStartOfDay(zone).toInstant(),
                    ChronoUnit.DAYS.between(from, to));
        }
    }
}
