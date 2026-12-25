package dev.clipsplatform.app.visibility.ops;

// /api/v1/ops/listeners{,/{id}} — 저장한다(S5, IC-R2). spec/openapi/ops-metrics.yaml.
//
// S4까지는 server가 ingest의 POST·DELETE /internal/listeners로 위임했고(ListenerControl) 저장하지 않았다. 그 경로는 S5에서
// 없어졌다: server가 PostgreSQL에 쓰고 리비전을 올리며, ingest는 설정 스냅샷으로만 리스너를 연다. 그래서 응답은 "저장했다"이고
// 상태는 보통 pending이다(반영은 비동기, 목표 5초 IC-N8). instance 질의 인자는 받아도 무시한다(spec 호환 방침).

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.ingestconfig.ConfigRejection;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.ingestconfig.ListenerSpec;
import dev.clipsplatform.data.ingestconfig.Listeners;
import dev.clipsplatform.data.ingestconfig.StoredListener;
import dev.clipsplatform.data.query.json.Json;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** 리스너 엔드포인트. 스레드 안전하다(상태는 저장소와 수집기에 있다). */
final class ListenerEndpoints {

    private static final Set<String> PROTOCOLS = Set.of("udp", "tcp", "tls", "http");

    /** spec ListenerSpec.recv_buffer_bytes.maximum. */
    private static final long MAX_RECV_BUFFER = 268_435_456L;

    private final IngestConfig config;
    private final Supplier<Optional<CollectedSnapshot>> latest;
    private final ChangeAudit audit;
    private final TestLogSender testLogs;

    ListenerEndpoints(IngestConfig config, Supplier<Optional<CollectedSnapshot>> latest, ChangeAudit audit,
            TestLogSender testLogs) {
        this.config = config;
        this.latest = latest;
        this.audit = audit;
        this.testLogs = testLogs;
    }

    /** {@code GET /api/v1/ops/listeners}. */
    ApiResponse list(String requestId) {
        Listeners.Listed listed = config.listeners().list();
        return OpsProblems.json(200, ListenerView.list(listed.listeners(), listed.revision(), latest.get(),
                config.reports().listenerErrors()).toJson(), requestId);
    }

    /** {@code GET /api/v1/ops/listeners/{id}}. 저장되지 않은 id는 404, 저장소를 못 읽으면 503(있는 것을 없다고 말하지 않는다). */
    ApiResponse get(String id, String requestId) {
        return config.listeners().get(id)
                .map(listener -> OpsProblems.json(200, ListenerView.listener(listener, latest.get(),
                        config.reports().listenerErrors()).toJson(), requestId))
                .orElseGet(() -> OpsProblems.problem(OpsProblems.NOT_FOUND, "그런 리스너가 없다", requestId));
    }

    /** {@code POST /api/v1/ops/listeners}. */
    ApiResponse create(ApiRequest request, String requestId, String actor) {
        Spec spec = spec(request, requestId);
        if (spec.rejected().isPresent()) {
            return spec.rejected().get();
        }
        try {
            StoredListener created = audit.change(who(actor, requestId), StoredListener.class,
                    stored -> Optional.of(entry("ingest.listener.create", stored.id(), Optional.empty(),
                            Optional.of(view(stored).audit()))),
                    () -> config.listeners().create(spec.value().orElseThrow(), actor));
            JsonViews view = view(created);
            Map<String, String> headers = OpsProblems.requestIdHeader(requestId);
            headers.put("Location", OpsApi.LISTENER_PREFIX + created.id());
            return new ApiResponse(201, ApiResponse.JSON, headers, view.response());
        } catch (ConfigRejection e) {
            return ConfigProblems.of(e, requestId);
        }
    }

    /** {@code PUT /api/v1/ops/listeners/{id}}. 없는 id는 404(PUT으로 새로 만들지 않는다). */
    ApiResponse update(String id, ApiRequest request, String requestId, String actor) {
        Spec spec = spec(request, requestId);
        if (spec.rejected().isPresent()) {
            return spec.rejected().get();
        }
        try {
            Listeners.Change change = audit.change(who(actor, requestId), Listeners.Change.class,
                    result -> Optional.of(entry("ingest.listener.update", id, Optional.of(view(result.before()).audit()),
                            Optional.of(view(result.after()).audit()))),
                    () -> config.listeners().update(id, spec.value().orElseThrow(), actor));
            JsonViews after = view(change.after());
            return OpsProblems.json(200, after.response(), requestId);
        } catch (ConfigRejection e) {
            return ConfigProblems.of(e, requestId);
        }
    }

    /** {@code DELETE /api/v1/ops/listeners/{id}}. 멱등이다. */
    ApiResponse delete(String id, String requestId, String actor) {
        if (!Listeners.ID.matcher(id).matches()) {
            return OpsProblems.problem(OpsProblems.BAD_REQUEST, "리스너 id 규칙에 맞지 않는다", requestId);
        }
        audit.change(who(actor, requestId), ChangeAudit.OPTIONAL, removed -> removed
                .filter(StoredListener.class::isInstance).map(StoredListener.class::cast)
                .map(before -> entry("ingest.listener.delete", id, Optional.of(view(before).audit()), Optional.empty())),
                () -> config.listeners().delete(id, actor));
        return new ApiResponse(204, ApiResponse.JSON, OpsProblems.requestIdHeader(requestId), "");
    }

    /** 리스너는 테넌트에 속하지 않는다(어플라이언스 하나의 수신 포트) — 감사 범위는 기본 테넌트 0이다(ADR-0002). */
    private static ChangeAudit.Who who(String actor, String requestId) {
        return new ChangeAudit.Who(0, actor, requestId);
    }

    private static ChangeAudit.Entry entry(String legacy, String id, Optional<Json> before, Optional<Json> after) {
        Optional<Json> named = after.isPresent() ? after : before;
        return new ChangeAudit.Entry(ChangeAudit.INGEST_WRITE, "listener", id, ChangeAudit.nameOf(named), before,
                after, legacy);
    }

    /** {@code POST /api/v1/ops/listeners/{id}/test-logs}. */
    ApiResponse testLogs(String id, ApiRequest request, String requestId, String actor) {
        return testLogs.start(id, request, requestId, actor);
    }

    /** 응답(상태 포함)과 감사(설정 칸만 — 수치는 변경이 아니다). */
    private JsonViews view(StoredListener listener) {
        String response = ListenerView.listener(listener, latest.get(), config.reports().listenerErrors()).toJson();
        return new JsonViews(response, ConfigJson.listenerSpec(listener).build());
    }

    private record JsonViews(String response, Json audit) {
    }

    /**
     * 본문 → {@link ListenerSpec}. {@code ListenerSpec}은 열린 가지라 모르는 칸(옛 {@code device_type}·
     * {@code format_version} 포함)은 무시한다(spec 호환 방침).
     */
    static Spec spec(ApiRequest request, String requestId) {
        BodyReader.Parsed parsed = BodyReader.parse(request.body(), false, requestId);
        if (parsed.rejected().isPresent()) {
            return new Spec(Optional.empty(), parsed.rejected());
        }
        BodyReader body = parsed.reader().orElseThrow();
        Optional<String> name = body.text("name", 0, 64, Optional.empty(), false);
        Optional<String> protocol = body.oneOf("protocol", PROTOCOLS, true);
        Optional<String> bind = body.text("bind", 1, 64, Optional.empty(), false);
        Optional<Long> port = body.integer("port", 1, 65_535, true);
        Optional<String> tlsProfile = body.text("tls_profile", 1, 64, Optional.empty(), false);
        Optional<Long> buffer = body.integer("recv_buffer_bytes", 0, MAX_RECV_BUFFER, false);
        Optional<Boolean> enabled = body.bool("enabled");
        Optional<String> instance = body.text("target_instance", 1, 64, Optional.empty(), false);
        Optional<ApiResponse> rejected = body.rejection(requestId);
        if (rejected.isPresent()) {
            return new Spec(Optional.empty(), rejected);
        }
        return new Spec(Optional.of(new ListenerSpec(name, protocol.orElseThrow(),
                bind.orElse(ListenerSpec.DEFAULT_BIND), port.orElseThrow().intValue(), tlsProfile,
                buffer.map(Long::intValue), enabled.orElse(true), instance)), Optional.empty());
    }

    /**
     * 본문 읽기 결과.
     *
     * @param value 읽은 설정
     * @param rejected 읽지 못했을 때의 응답
     */
    record Spec(Optional<ListenerSpec> value, Optional<ApiResponse> rejected) {
    }
}
