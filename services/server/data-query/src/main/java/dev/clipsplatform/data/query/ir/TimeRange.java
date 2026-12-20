package dev.clipsplatform.data.query.ir;

import java.time.Instant;
import java.util.Objects;

/**
 * 시간 범위. 반열린 구간 {@code [from, to)}다. 빼놓을 수 없다 (docs/architecture.md §5.2).
 *
 * @param field 시간 축
 * @param from 시작(포함)
 * @param to 끝(제외)
 */
public record TimeRange(TimeField field, Instant from, Instant to) {

    public TimeRange {
        Objects.requireNonNull(field, "field");
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
    }

    /** {@code field}를 생략한 범위. 기본 축은 {@code event_time}이다. */
    public static TimeRange of(Instant from, Instant to) {
        return new TimeRange(TimeField.DEFAULT, from, to);
    }

    /** 이 시각이 범위 안인가. {@code [from, to)}. */
    public boolean contains(Instant instant) {
        return !instant.isBefore(from) && instant.isBefore(to);
    }
}
