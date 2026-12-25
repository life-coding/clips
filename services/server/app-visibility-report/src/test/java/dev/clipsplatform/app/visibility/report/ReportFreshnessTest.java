package dev.clipsplatform.app.visibility.report;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** 보고서 머리의 자료 기준 줄(H39, RP-R10 "롤업 숫자의 최대 지연"). 시간대는 ReportFixture.labels()의 Asia/Seoul. */
class ReportFreshnessTest {

    private static final Instant GENERATED = Instant.parse("2026-12-26T03:00:00Z");

    @Test
    void openPeriodShowsRollupBasisAndMaxDelay() {
        assertEquals("롤업 기준 2026-12-26 11:57(최대 3분 지연) — 그 뒤 로그는 숫자에 없다.",
                line(Instant.parse("2026-12-26T04:00:00Z"), Optional.of(GENERATED.minus(Duration.ofSeconds(150)))));
        assertEquals("롤업 기준 2026-12-26 11:59(1분 안 지연) — 그 뒤 로그는 숫자에 없다.",
                line(Instant.parse("2026-12-26T04:00:00Z"), Optional.of(GENERATED.minusSeconds(20))));
    }

    @Test
    void closedPeriodSaysFullyStored() {
        assertEquals("자료 기준 2026-12-26 11:55 — 기간 끝까지 저장된 뒤 만들었다.",
                line(Instant.parse("2026-12-26T00:00:00Z"), Optional.of(GENERATED.minus(Duration.ofMinutes(5)))));
    }

    @Test
    void unknownLagIsSaidSo() {
        assertEquals("자료 기준 시각을 모른다(저장 지연 지표가 없다) — 기간 끝 무렵 숫자는 모자랄 수 있다.",
                line(Instant.parse("2026-12-26T04:00:00Z"), Optional.empty()));
    }

    @Test
    void outageLineCountsDevicesAndHours() {
        WidgetQuery.Range range = new WidgetQuery.Range(Instant.parse("2026-12-19T00:00:00Z"), GENERATED);
        var totals = new dev.clipsplatform.device.registry.DeviceOutages.Totals(java.util.List.of(
                new dev.clipsplatform.device.registry.DeviceOutages.DeviceTotal(1, "FW-A", 1, 3 * 3600, 2, false),
                new dev.clipsplatform.device.registry.DeviceOutages.DeviceTotal(2, "IPS-B", 5, 1800, 1, true)),
                Optional.of(Instant.parse("2026-12-01T00:00:00Z")));
        assertEquals("기간 안 2대 수신 끊김(합계 3.5시간).", ReportBuilder.outages(new ReportBuilder.Header("t", "r", "v0",
                range, range, GENERATED, Optional.empty(), Optional.of(totals)), ReportFixture.labels()));
        var none = new dev.clipsplatform.device.registry.DeviceOutages.Totals(java.util.List.of(),
                Optional.of(Instant.parse("2026-12-20T00:00:00Z")));
        assertEquals("기간 안 수신 끊김 없음 — 끊김 기록은 2026-12-20 09:00부터다.", ReportBuilder.outages(
                new ReportBuilder.Header("t", "r", "v0", range, range, GENERATED, Optional.empty(), Optional.of(none)),
                ReportFixture.labels()));
        assertEquals("25분", ReportBuilder.duration(1500));
        assertEquals("2시간", ReportBuilder.duration(7200));
    }

    private static String line(Instant to, Optional<Instant> dataAsOf) {
        WidgetQuery.Range range = new WidgetQuery.Range(to.minus(Duration.ofDays(1)), to);
        return ReportBuilder.freshness(new ReportBuilder.Header("t", "report.summary", "v0", range, range, GENERATED,
                dataAsOf, Optional.empty()), ReportFixture.labels());
    }
}
