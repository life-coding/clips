package dev.clipsplatform.data.realtime;

// /internal/metrics의 realtime 묶음이 spec/openapi/ops-metrics.yaml RealtimeMetrics(S29)와 같은 칸을 내는지 대조한다(작업 H33).
// 계약은 additionalProperties: false라 모르는 칸을 내면 server 수집기가 거절할 수 있고, 빠진 칸은 화면이 비어 보인다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

class RealtimeMetricsContractTest {

    @Test
    void realtimeBlockHasExactlyContractProperties() throws IOException {
        RealtimeMetrics metrics = new RealtimeMetrics();
        metrics.batch(512, 3_000_000L);
        metrics.batch(10, 1_000_000L);
        metrics.firing(Firing.Kind.FIRE);
        metrics.firing(Firing.Kind.UPDATE);
        metrics.handedOver(40_000_000L);
        metrics.recvLag(120);

        JsonObject body = InternalServer.metrics(sources(metrics));
        JsonObject realtime = (JsonObject) body.find("realtime").orElseThrow();
        assertEquals(contractProperties("RealtimeMetrics"), new TreeSet<>(realtime.members().keySet()),
                "realtime 묶음의 칸 = ops-metrics.yaml RealtimeMetrics의 칸");
        assertTrue(contractProperties("ProcessMetrics").containsAll(body.members().keySet()),
                "ProcessMetrics에 없는 칸을 내지 않는다: " + body.members().keySet());

        assertEquals(522, number(realtime, "records_evaluated_total"));
        assertEquals(2, number(realtime, "batches_total"));
        assertEquals(2.0, number(realtime, "batch_ms_avg"), 1e-9);
        assertEquals(3.0, number(realtime, "batch_ms_max"), 1e-9);
        assertEquals(1, number(realtime, "fires_total"));
        assertEquals(1, number(realtime, "updates_total"));
        assertEquals(40.0, number(realtime, "handover_ms_max"), 1e-9);
        assertEquals(120.0, number(realtime, "recv_lag_ms"), 1e-9);
    }

    @Test
    void recvLagIsOmittedWhileUnknown() {
        JsonObject body = InternalServer.metrics(sources(new RealtimeMetrics()));
        JsonObject realtime = (JsonObject) body.find("realtime").orElseThrow();
        assertFalse(realtime.find("recv_lag_ms").isPresent(), "평가한 레코드가 없으면 recv_lag_ms를 생략한다(계약 \"모르면 생략\")");
        assertEquals(0, number(realtime, "records_evaluated_total"));
    }

    private static InternalServer.Sources sources(RealtimeMetrics metrics) {
        Instant now = Instant.parse("2026-12-22T00:00:10Z");
        // metrics()는 지표·이름·시각만 읽는다 — 룰 엔진·적재기·잃은 구간 기록은 쓰지 않아 비워 둔다.
        return new InternalServer.Sources(null, null, null, metrics, Optional.empty(),
                Instant.parse("2026-12-22T00:00:00Z"), Clock.fixed(now, ZoneOffset.UTC));
    }

    private static double number(JsonObject object, String name) {
        return ((JsonNumber) object.find(name).orElseThrow()).doubleValue();
    }

    @SuppressWarnings("unchecked")
    private static Set<String> contractProperties(String schema) throws IOException {
        Path spec = Path.of(System.getProperty("spec.dir"), "openapi", "ops-metrics.yaml");
        try (InputStream in = Files.newInputStream(spec)) {
            Map<String, Object> root = new Yaml().load(in);
            Map<String, Object> schemas = (Map<String, Object>) ((Map<String, Object>) root.get("components"))
                    .get("schemas");
            Map<String, Object> properties = (Map<String, Object>) ((Map<String, Object>) schemas.get(schema))
                    .get("properties");
            return new TreeSet<>(properties.keySet());
        }
    }
}
