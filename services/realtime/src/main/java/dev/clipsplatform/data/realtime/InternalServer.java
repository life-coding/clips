package dev.clipsplatform.data.realtime;

// realtime 내부 포트(기본 9301, alerting.yaml getRealtimeRuleState servers): GET /internal/alerting/state(realtime-alerting.md §5),
// GET /internal/metrics(ops-metrics.yaml ProcessMetrics — consumers[]에 소비자 지연, realtime에 평가·발동·넘김 지표(S29 RealtimeMetrics)). /internal/...은 외부 노출 금지라 루프백에만
// 묶는다(ADR-0008). 상태 경로는 내부 토큰을 요구하고(FX10, common.yaml internalToken), 지표는 조회만이라 토큰 없이 연다.

import com.sun.net.httpserver.HttpExchange;
import dev.clipsplatform.platform.internalauth.InternalToken;
import com.sun.net.httpserver.HttpServer;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 내부 HTTP. 요청마다 가상 스레드 하나. {@link #close()}로 닫는다. */
final class InternalServer implements AutoCloseable {

    static final String STATE_PATH = "/internal/alerting/state";
    static final String METRICS_PATH = "/internal/metrics";

    /** 기본 포트(alerting.yaml getRealtimeRuleState servers.port.default). */
    static final int DEFAULT_PORT = 9301;

    /** ProcessMetrics.window_seconds — 비율 값을 내지 않으므로 수집 간격(1초)을 적는다. */
    private static final double WINDOW_SECONDS = 1.0;

    private final HttpServer server;
    private final ExecutorService executor;

    /** 상태·지표의 원천. */
    record Sources(RuleEngine engine, RuleLoader rules, GapLog gaps, RealtimeMetrics metrics, Optional<String> instance,
            Instant startedAt, Clock clock) {
    }

    private InternalServer(HttpServer server, ExecutorService executor) {
        this.server = server;
        this.executor = executor;
    }

    /**
     * @param port 0이면 빈 포트(테스트)
     * @param token 상태 경로가 요구할 공유 토큰
     * @throws IOException 묶을 수 없다
     */
    static InternalServer start(int port, Sources sources, InternalToken token) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(executor);
        server.createContext(STATE_PATH, exchange -> {
            if (token.matches(Optional.ofNullable(exchange.getRequestHeaders().getFirst(InternalToken.HEADER)))) {
                respond(exchange, () -> state(sources));
            } else {
                unauthorized(exchange);
            }
        });
        server.createContext(METRICS_PATH, exchange -> respond(exchange, () -> metrics(sources)));
        server.start();
        return new InternalServer(server, executor);
    }

    int port() {
        return server.getAddress().getPort();
    }

    /** 401 problem. 없음과 틀림을 가르지 않고 이유를 적지 않는다(common.yaml internalToken). */
    private static void unauthorized(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] bytes = JsonObject.builder().put("type", "urn:problem:common.unauthorized")
                    .put("title", "인증이 없거나 유효하지 않다").put("status", 401).build().toJson()
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/problem+json");
            exchange.sendResponseHeaders(401, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    private interface Body {
        JsonObject build();
    }

    private static void respond(HttpExchange exchange, Body body) throws IOException {
        try (exchange) {
            if (!"GET".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            byte[] bytes = body.build().toJson().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }

    /** alerting.yaml RealtimeRuleState. */
    static JsonObject state(Sources sources) {
        OptionalLong revision = sources.engine().appliedRevision();
        List<Json> rules = new ArrayList<>();
        for (RuleStatus status : sources.engine().statuses()) {
            rules.add(status.toJson());
        }
        List<Json> gaps = new ArrayList<>();
        for (GapLog.Gap gap : sources.gaps().recent()) {
            gaps.add(gap.toJson());
        }
        JsonObject.Builder body = JsonObject.builder().put("process", FiringSender.PROCESS);
        sources.instance().ifPresent(name -> body.put("instance", name));
        return body.put("collected_at", sources.clock().instant().toString())
                .put("applied_revision", revision.isPresent() ? Json.of(revision.getAsLong()) : Json.ofNull())
                .put("last_error", sources.rules().lastError().map(Json::of).orElse(Json.ofNull()))
                .put("gaps_total", sources.gaps().total())
                .put("gaps", JsonArray.of(gaps))
                .put("rules", JsonArray.of(rules))
                .build();
    }

    /** ops-metrics.yaml ProcessMetrics — 이 프로세스가 아는 묶음(consumers, realtime)만 담는다. */
    static JsonObject metrics(Sources sources) {
        RealtimeMetrics.Snapshot snapshot = sources.metrics().snapshot();
        Instant now = sources.clock().instant();
        JsonObject.Builder consumer = JsonObject.builder()
                .put("stream", "received")
                .put("consumer", "realtime")
                .put("required", false);
        if (snapshot.committedNextOffset() >= 0) {
            long lag = Math.max(0, snapshot.headNextOffset() - snapshot.committedNextOffset());
            consumer.put("committed_next_offset", snapshot.committedNextOffset())
                    .put("head_next_offset", snapshot.headNextOffset())
                    .put("lag_records", lag);
            // ConsumerLag.lag_seconds = 마지막으로 커밋한 레코드의 event_time과 지금의 차. 모르면(0) null.
            if (snapshot.committedEventTimeUs() > 0) {
                double seconds = (now.toEpochMilli() * 1_000L - snapshot.committedEventTimeUs()) / 1_000_000.0;
                consumer.put("lag_seconds", Json.of(Math.max(0, seconds)));
            } else {
                consumer.put("lag_seconds", Json.ofNull());
            }
            consumer.put("status", "ok");
        } else {
            consumer.put("committed_next_offset", Json.ofNull()).put("head_next_offset", Json.ofNull())
                    .put("lag_records", Json.ofNull()).put("lag_seconds", Json.ofNull());
        }
        JsonObject.Builder body = JsonObject.builder().put("process", FiringSender.PROCESS);
        sources.instance().ifPresent(name -> body.put("instance", name));
        return body.put("collected_at", now.toString())
                .put("started_at", sources.startedAt().toString())
                .put("window_seconds", Json.of(WINDOW_SECONDS))
                .put("consumers", JsonArray.of(List.of(consumer.build())))
                .put("realtime", realtime(snapshot))
                .build();
    }

    /**
     * ops-metrics.yaml RealtimeMetrics(S29). 소비자 지연은 consumers[]에만 싣는다(계약: 두 번 싣지 않는다).
     * {@code recv_lag_ms}는 아직 평가한 레코드가 없으면(-1) 생략한다(계약 "모르면 생략").
     */
    static JsonObject realtime(RealtimeMetrics.Snapshot snapshot) {
        JsonObject.Builder body = JsonObject.builder()
                .put("records_evaluated_total", snapshot.recordsEvaluated())
                .put("batches_total", snapshot.batches())
                .put("batch_ms_avg", Json.of(snapshot.batchMillisAvg()))
                .put("batch_ms_max", Json.of(snapshot.batchMillisMax()))
                .put("fires_total", snapshot.fires())
                .put("updates_total", snapshot.updates())
                .put("clears_total", snapshot.clears())
                .put("keys_dropped_total", snapshot.keysDropped())
                .put("handover_total", snapshot.handedOver())
                .put("handover_ms_last", Json.of(snapshot.handoverMillisLast()))
                .put("handover_ms_max", Json.of(snapshot.handoverMillisMax()))
                .put("send_failures_total", snapshot.sendFailures())
                .put("updates_dropped_total", snapshot.updatesDropped())
                .put("batches_rejected_total", snapshot.batchesRejected())
                .put("records_skipped_total", snapshot.recordsSkipped());
        if (snapshot.recvLagMillis() >= 0) {
            body.put("recv_lag_ms", Json.of((double) snapshot.recvLagMillis()));
        }
        return body.build();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
