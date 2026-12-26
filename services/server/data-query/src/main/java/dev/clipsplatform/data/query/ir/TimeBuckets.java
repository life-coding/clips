package dev.clipsplatform.data.query.ir;

// 시계열 버킷 경계(spec/ir/README.md §3.8·3.8a). 시간대가 없으면 UTC 내림(옛 뜻), 있으면 그 시간대의 자정에서 간격씩 자른다.
// 기준 구현·Lucene 엔진·보고서 버킷 목록이 같은 규칙을 쓰도록 한 곳에 둔다. ClickHouse 엔진은 같은 식을 SQL로 쓴다
// (ClickHouseEngine bucketExpression — 두 벌이라 엔진 대조 시험이 같은 결과를 본다).

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.Optional;
import java.util.regex.Pattern;

/** 버킷 경계 계산. 상태가 없고 스레드 안전하다. */
public final class TimeBuckets {

    /** spec/ir common.schema.json {@code TimeZone} 모양. 고정 오프셋({@code +09:00})은 받지 않는다. */
    private static final Pattern ZONE_NAME = Pattern.compile("^[A-Za-z][A-Za-z0-9_+-]*(/[A-Za-z0-9_+-]+){0,3}$");
    /** common.schema.json {@code TimeZone.maxLength}. */
    public static final int ZONE_NAME_MAX = 64;
    private static final long DAY_SECONDS = 86_400L;
    private static final long MICROS_PER_SECOND = 1_000_000L;
    /** 롤업 정렬 검사에서 넘겨 볼 오프셋 전이 수 상한 — 기간 상한(수백 일)의 여름 시간 전이는 몇 개뿐이다. 끝없는 반복을 막는다. */
    private static final int MAX_TRANSITIONS = 1_000;

    private TimeBuckets() {
    }

    /**
     * IR {@code time_zone} 값을 시간대로 읽는다.
     *
     * @return 시간대. 모양이 틀리거나 이 JVM이 모르는 이름이면 빈 값(호출자가 400으로 거절한다 — 4.21)
     */
    public static Optional<ZoneId> parseZone(String name) {
        if (name == null || name.isEmpty() || name.length() > ZONE_NAME_MAX || !ZONE_NAME.matcher(name).matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(ZoneId.of(name));
        } catch (DateTimeException e) {
            // 모르는 이름은 거절 사유다 — 예외를 빈 값으로 바꿔 호출자가 위치와 함께 400을 낸다.
            return Optional.empty();
        }
    }

    /** 4.21: 시간대가 있으면 s·m·h 간격은 하루를 나눠떨어뜨려야 한다(버킷이 자정에서 다시 시작해 길이가 들쭉날쭉해지지 않게). */
    public static boolean dividesDay(Interval interval) {
        return interval.unit() == 'd' || DAY_SECONDS % interval.duration().toSeconds() == 0;
    }

    /**
     * 행 시각이 든 버킷의 시작(마이크로초).
     *
     * @param micros 행 시각(유닉스 마이크로초)
     * @param zone 비어 있으면 UTC 내림(3.8), 있으면 그 시간대 자정 기준(3.8a)
     */
    public static long startMicros(long micros, Interval interval, Optional<ZoneId> zone) {
        long width = interval.micros();
        if (zone.isEmpty()) {
            return Math.floorDiv(micros, width) * width;
        }
        ZoneId id = zone.get();
        Instant at = Instant.ofEpochSecond(Math.floorDiv(micros, MICROS_PER_SECOND),
                Math.floorMod(micros, MICROS_PER_SECOND) * 1_000L);
        LocalDate date = LocalDate.ofInstant(at, id);
        if (interval.unit() == 'd') {
            long day = Math.floorDiv(date.toEpochDay(), interval.amount()) * interval.amount();
            return midnightMicros(LocalDate.ofEpochDay(day), id);
        }
        long midnight = midnightMicros(date, id);
        return midnight + Math.floorDiv(micros - midnight, width) * width;
    }

    /**
     * {@code start}(버킷 시작) 다음 버킷의 시작. 빈 버킷을 채우는 버킷 목록(보고서·화면)이 쓴다. 시간대가 있으면 버킷이 날을 넘지 않으므로
     * 다음 날 자정에서 끊는다 — 여름 시간으로 25시간인 날에 {@code start + 간격}이 같은 날 안에 머물러 같은 버킷을 되풀이하지 않게.
     */
    public static long nextStartMicros(long start, Interval interval, Optional<ZoneId> zone) {
        if (zone.isEmpty()) {
            return start + interval.micros();
        }
        ZoneId id = zone.get();
        LocalDate date = LocalDate.ofInstant(Instant.ofEpochSecond(Math.floorDiv(start, MICROS_PER_SECOND)), id);
        if (interval.unit() == 'd') {
            return midnightMicros(date.plusDays(interval.amount()), id);
        }
        return Math.min(start + interval.micros(), midnightMicros(date.plusDays(1), id));
    }

    /** 그날 처음 있는 순간(자정이 여름 시간으로 없는 날은 그 뒤 첫 시각 — {@link LocalDate#atStartOfDay(ZoneId)}). */
    private static long midnightMicros(LocalDate date, ZoneId zone) {
        return date.atStartOfDay(zone).toEpochSecond() * MICROS_PER_SECOND;
    }

    /**
     * 롤업 단위로 이 시계열에 답할 수 있나(3.8a "롤업"): 간격이 단위의 배수이고, 시간대가 있으면 기간 안 그 시간대의 UTC 오프셋이 모두
     * 단위의 배수여야 한다 — 그래야 모든 버킷 경계(자정 + 간격의 배수)가 롤업 버킷 경계와 겹친다.
     *
     * @param rollupMicros 롤업 버킷 길이
     */
    public static boolean rollupAligned(Interval interval, Optional<ZoneId> zone, long rollupMicros, Instant from,
            Instant to) {
        if (interval.micros() % rollupMicros != 0) {
            return false;
        }
        if (zone.isEmpty()) {
            return true;
        }
        ZoneRules rules = zone.get().getRules();
        if (!aligned(rules.getOffset(from), rollupMicros)) {
            return false;
        }
        ZoneOffsetTransition next = rules.nextTransition(from);
        for (int i = 0; next != null && next.getInstant().isBefore(to) && i < MAX_TRANSITIONS; i++) {
            if (!aligned(next.getOffsetAfter(), rollupMicros)) {
                return false;
            }
            next = rules.nextTransition(next.getInstant());
        }
        return next == null || !next.getInstant().isBefore(to);
    }

    private static boolean aligned(ZoneOffset offset, long rollupMicros) {
        return offset.getTotalSeconds() * MICROS_PER_SECOND % rollupMicros == 0;
    }
}
