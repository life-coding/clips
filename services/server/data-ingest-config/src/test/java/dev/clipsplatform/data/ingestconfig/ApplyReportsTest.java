package dev.clipsplatform.data.ingestconfig;

// ingest마다의 적용 상태(IC-R15): 보고와 지표 중 늦은 것, in_sync·applying·failed·unknown, 추적 상한.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ApplyReportsTest {

    private static final Instant T0 = Instant.parse("2026-12-07T00:00:00Z");
    private static final ApplyReports.Key GO = new ApplyReports.Key("ingest", Optional.of("go"));

    private static ApplyReports.Observation observed(long applied, Optional<Long> attempted, boolean failed,
            Instant at) {
        return new ApplyReports.Observation(applied, Optional.of("server"), attempted, Optional.of(failed),
                failed ? Optional.of("compile_failed: mappings[0] 모르는 칸") : Optional.empty(), Map.of(), at);
    }

    @Test
    void laterSourceWinsAndStatesFollowServerRevision() {
        ApplyReports reports = new ApplyReports();
        Map<ApplyReports.Key, Optional<ApplyReports.Observation>> metrics = new LinkedHashMap<>();
        metrics.put(GO, Optional.of(observed(5, Optional.of(5L), false, T0)));
        assertEquals("applying", reports.status(6, metrics).get(0).state());
        assertEquals("in_sync", reports.status(5, metrics).get(0).state());

        // 보고가 지표보다 늦다 → 보고가 이긴다: 6을 시도했다 실패하고 5로 돈다.
        reports.report(GO, observed(5, Optional.of(6L), true, T0.plus(Duration.ofSeconds(2))));
        ApplyReports.IngestState state = reports.status(6, metrics).get(0);
        assertEquals("failed", state.state());
        assertTrue(state.latest().orElseThrow().error().orElseThrow().startsWith("compile_failed"));

        // 더 늦은 지표가 성공을 알린다.
        metrics.put(GO, Optional.of(observed(7, Optional.of(7L), false, T0.plus(Duration.ofSeconds(5)))));
        assertEquals("in_sync", reports.status(7, metrics).get(0).state());
    }

    @Test
    void unknownWithoutAnySourceAndPollTimeIsKept() {
        ApplyReports reports = new ApplyReports();
        reports.polled(GO, T0);
        List<ApplyReports.IngestState> states = reports.status(4, Map.of());
        assertEquals("unknown", states.get(0).state());
        assertEquals(Optional.of(T0), states.get(0).lastPollAt());
    }

    @Test
    void forgetsOldestBeyondLimit() {
        ApplyReports reports = new ApplyReports();
        for (int i = 0; i <= ApplyReports.MAX_INGESTS; i++) {
            reports.polled(new ApplyReports.Key("ingest", Optional.of("i" + i)), T0.plusSeconds(i));
        }
        List<ApplyReports.IngestState> states = reports.status(4, Map.of());
        assertEquals(ApplyReports.MAX_INGESTS, states.size());
        assertTrue(states.stream().noneMatch(s -> s.key().instance().equals(Optional.of("i0"))), "가장 오래된 것을 잊는다");
    }

    @Test
    void errorLineJoinsReasonAndFirstProblems() {
        assertEquals(Optional.of("compile_failed: a; b; c"),
                ApplyReports.errorLine(Optional.of("compile_failed"), List.of("a", "b", "c", "d")));
        assertEquals(Optional.empty(), ApplyReports.errorLine(Optional.empty(), List.of()));
    }
}
