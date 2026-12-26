package dev.clipsplatform.data.query.ir;

// FX12: 시계열 버킷 시간대(spec/ir README §3.8 3.8a, §4 4.21). 엔진·보고서가 같이 쓰는 경계 규칙과 IR 읽기·쓰기를 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.json.Json;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class TimeBucketsTest {

    private static final Optional<ZoneId> SEOUL = Optional.of(ZoneId.of("Asia/Seoul"));
    private static final Optional<ZoneId> NEW_YORK = Optional.of(ZoneId.of("America/New_York"));

    private static String bucket(String at, String interval, Optional<ZoneId> zone) {
        long micros = Instant.parse(at).toEpochMilli() * 1000L;
        long start = TimeBuckets.startMicros(micros, Interval.parse(interval), zone);
        return Instant.ofEpochMilli(start / 1000L).toString();
    }

    @Test
    @DisplayName("Asia/Seoul 1일 버킷은 서울 00:00(전날 15:00Z) 경계다 — 서울 하루 안의 두 시각이 한 버킷")
    void seoulDays() {
        assertEquals("2026-12-19T15:00:00Z", bucket("2026-12-19T15:30:00Z", "1d", SEOUL), "12-20 00:30 KST");
        assertEquals("2026-12-19T15:00:00Z", bucket("2026-12-20T14:30:00Z", "1d", SEOUL), "12-20 23:30 KST");
        assertEquals("2026-12-20T15:00:00Z", bucket("2026-12-20T15:00:00Z", "1d", SEOUL), "다음 날 자정은 새 버킷");
        // 시간대가 없으면 옛 뜻(UTC 내림) — 같은 두 시각이 두 버킷으로 갈린다.
        assertEquals("2026-12-19T00:00:00Z", bucket("2026-12-19T15:30:00Z", "1d", Optional.empty()));
        assertEquals("2026-12-20T00:00:00Z", bucket("2026-12-20T14:30:00Z", "1d", Optional.empty()));
    }

    @Test
    @DisplayName("Asia/Seoul 6시간 버킷은 서울 00·06·12·18시(15·21·03·09Z) 경계다")
    void seoulSixHours() {
        assertEquals("2026-12-19T15:00:00Z", bucket("2026-12-19T20:59:59Z", "6h", SEOUL));
        assertEquals("2026-12-19T21:00:00Z", bucket("2026-12-19T21:00:00Z", "6h", SEOUL));
        assertEquals("2026-12-20T09:00:00Z", bucket("2026-12-20T14:59:00Z", "6h", SEOUL));
        assertEquals("2026-12-19T18:00:00Z", bucket("2026-12-19T20:59:59Z", "6h", Optional.empty()), "옛 뜻");
    }

    @Test
    @DisplayName("짧은 간격은 정시 오프셋 시간대에서 UTC와 같다(대시보드·관제 추이에 영향 없음)")
    void shortIntervalsUnchanged() {
        for (String interval : new String[] {"1m", "5m", "15m", "1h"}) {
            assertEquals(bucket("2026-12-20T03:17:42Z", interval, Optional.empty()),
                    bucket("2026-12-20T03:17:42Z", interval, SEOUL), interval);
        }
    }

    @Test
    @DisplayName("n일 버킷은 그 시간대 날짜 번호(1970-01-01부터)를 n의 배수로 내린다")
    void multiDay() {
        // 2026-12-20(KST)은 날짜 번호 20807 = 7×2972 + 3 → 12-17(KST) 자정.
        assertEquals("2026-12-16T15:00:00Z", bucket("2026-12-20T03:00:00Z", "7d", SEOUL));
        assertEquals("2026-12-17T00:00:00Z", bucket("2026-12-20T03:00:00Z", "7d", Optional.empty()));
    }

    @Test
    @DisplayName("여름 시간이 시작하는 날(America/New_York 2026-03-08, 23시간)은 자정에서 재고 마지막 버킷이 짧다")
    void daylightSavingDay() {
        // 자정 = 05:00Z(EST). 6h 버킷: 05·11·17·23Z. 다음 날 자정은 04:00Z(EDT) — 마지막 버킷은 23Z~04Z(5시간).
        assertEquals("2026-03-08T05:00:00Z", bucket("2026-03-08T06:00:00Z", "1d", NEW_YORK));
        assertEquals("2026-03-08T11:00:00Z", bucket("2026-03-08T12:00:00Z", "6h", NEW_YORK));
        assertEquals("2026-03-08T23:00:00Z", bucket("2026-03-09T03:59:00Z", "6h", NEW_YORK));
        assertEquals("2026-03-09T04:00:00Z", bucket("2026-03-09T04:00:00Z", "6h", NEW_YORK), "다음 날 자정");
    }

    @Test
    @DisplayName("다음 버킷: 여름 시간이 끝나는 25시간인 날(America/New_York 2026-11-01)도 날마다 하나, 6h는 자정에서 끊는다")
    void nextStart() {
        Interval day = Interval.parse("1d");
        long first = Instant.parse("2026-11-01T04:00:00Z").toEpochMilli() * 1000L; // 11-01 00:00 EDT
        long second = TimeBuckets.nextStartMicros(first, day, NEW_YORK);
        assertEquals("2026-11-02T05:00:00Z", Instant.ofEpochMilli(second / 1000L).toString(), "다음 자정(EST)");
        // 6h: 04·10·16·22Z, 04Z(그날 23시 EST — 25시간째), 그다음은 다음 날 자정 05Z에서 끊긴다(마지막 버킷 1시간).
        long at = Instant.parse("2026-11-01T22:00:00Z").toEpochMilli() * 1000L;
        assertEquals("2026-11-02T04:00:00Z", Instant.ofEpochMilli(
                TimeBuckets.nextStartMicros(at, Interval.parse("6h"), NEW_YORK) / 1000L).toString());
        long last = Instant.parse("2026-11-02T04:00:00Z").toEpochMilli() * 1000L;
        assertEquals("2026-11-02T05:00:00Z", Instant.ofEpochMilli(
                TimeBuckets.nextStartMicros(last, Interval.parse("6h"), NEW_YORK) / 1000L).toString());
        assertEquals(TimeBuckets.startMicros(last, Interval.parse("6h"), NEW_YORK), last, "25시간째 버킷이 있다");
        assertEquals(first + 86_400_000_000L, TimeBuckets.nextStartMicros(first, day, Optional.empty()), "시간대 없음");
    }

    @Test
    @DisplayName("롤업: 서울은 1h 롤업으로 답할 수 있고 1d 롤업으로는 못 한다(경계 15:00Z), 시간대가 없으면 옛 규칙")
    void rollupAlignment() {
        Instant from = Instant.parse("2026-12-19T15:00:00Z");
        Instant to = Instant.parse("2026-12-26T15:00:00Z");
        long hour = 3_600_000_000L;
        long day = 24 * hour;
        assertTrue(TimeBuckets.rollupAligned(Interval.parse("1d"), SEOUL, hour, from, to));
        assertFalse(TimeBuckets.rollupAligned(Interval.parse("1d"), SEOUL, day, from, to));
        assertTrue(TimeBuckets.rollupAligned(Interval.parse("1d"), Optional.empty(), day, from, to));
        assertTrue(TimeBuckets.rollupAligned(Interval.parse("1d"), Optional.of(ZoneId.of("UTC")), day, from, to));
        // 30분 오프셋(인도)은 1h 롤업 경계와 맞지 않는다.
        assertFalse(TimeBuckets.rollupAligned(Interval.parse("1d"), Optional.of(ZoneId.of("Asia/Kolkata")), hour, from,
                to));
        assertFalse(TimeBuckets.rollupAligned(Interval.parse("30m"), SEOUL, hour, from, to), "간격이 롤업 배수가 아니다");
    }

    @Test
    @DisplayName("IR time_zone: 읽고 다시 쓰면 같다, 없으면 빈 값(옛 질의 그대로)")
    void readWrite() throws Exception {
        Aggregation read = IrReader.readAggregation(Json.parse(
                "{\"kind\":\"time_series\",\"interval\":\"1d\",\"time_zone\":\"Asia/Seoul\",\"metrics\":[{\"op\":\"count\"}]}"),
                "/aggregation");
        Aggregation.TimeSeries series = (Aggregation.TimeSeries) read;
        assertEquals(SEOUL, series.timeZone());
        assertEquals("Asia/Seoul", IrWriter.write(read).find("time_zone").orElseThrow().toJson().replace("\"", ""));
        Aggregation old = IrReader.readAggregation(Json.parse(
                "{\"kind\":\"time_series\",\"interval\":\"1d\",\"metrics\":[{\"op\":\"count\"}]}"), "/aggregation");
        assertEquals(Optional.empty(), ((Aggregation.TimeSeries) old).timeZone());
        assertFalse(IrWriter.write(old).find("time_zone").isPresent());
    }

    @Test
    @DisplayName("4.21: 모르는 시간대·고정 오프셋·하루를 못 나누는 간격은 400")
    void rejections() {
        for (String body : new String[] {
                "{\"kind\":\"time_series\",\"interval\":\"1d\",\"time_zone\":\"Mars/Base\",\"metrics\":[{\"op\":\"count\"}]}",
                "{\"kind\":\"time_series\",\"interval\":\"1d\",\"time_zone\":\"+09:00\",\"metrics\":[{\"op\":\"count\"}]}",
                "{\"kind\":\"time_series\",\"interval\":\"1d\",\"time_zone\":\"../../etc\",\"metrics\":[{\"op\":\"count\"}]}",
                "{\"kind\":\"time_series\",\"interval\":\"7h\",\"time_zone\":\"Asia/Seoul\",\"metrics\":[{\"op\":\"count\"}]}",
                "{\"kind\":\"time_series\",\"interval\":\"11m\",\"time_zone\":\"UTC\",\"metrics\":[{\"op\":\"count\"}]}"}) {
            IrException e = assertThrows(IrException.class,
                    () -> IrReader.readAggregation(Json.parse(body), "/aggregation"), body);
            assertEquals(ProblemTypes.BAD_REQUEST, e.problemType(), body);
        }
        // 시간대가 없으면 7h는 지금처럼 받는다(하위 호환).
        assertTrue(assertDoesNotThrow7h());
    }

    private static boolean assertDoesNotThrow7h() {
        try {
            IrReader.readAggregation(Json.parse(
                    "{\"kind\":\"time_series\",\"interval\":\"7h\",\"metrics\":[{\"op\":\"count\"}]}"), "/aggregation");
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
