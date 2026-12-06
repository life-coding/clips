package dev.clipsplatform.app.visibility.ops;

// GET /api/v1/ops/listeners{,/{id}} (S5): 저장된 리스너(PostgreSQL data.listener)에 ingest가 알려 준 실제 상태를 붙인다.
//
// 상태의 원천: 1초 수집의 ingest 지표(ingest.listeners[] — ingest는 연 리스너만 담는다)와 적용 보고의 listener_errors
// (열지 못한 리스너와 이유, ingest-config.yaml ConfigApplyReport). 지표에 없는 ingest는 아직 모른다 — 0으로 꾸미지 않고
// pending으로 둔다(ops-metrics.yaml "ingest 상태를 아직 받지 못했으면 status: pending").

import dev.clipsplatform.data.ingestconfig.ApplyReports;
import dev.clipsplatform.data.ingestconfig.StoredListener;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** 리스너 응답 모양 만들기. 상태가 없고 스레드 안전하다. */
final class ListenerView {

    /** 리스너를 내놓는 역할 이름 (ops-metrics.yaml ProcessName 예시 {@code ingest}). */
    static final String INGEST = "ingest";

    /** ops-metrics.yaml {@code Listener.id}. */
    static final Pattern LISTENER_ID = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");

    /** 못 받은 이유의 심각한 순서. 대상이 여럿이면 가장 심각한 것을 목록의 상태로 낸다. */
    private static final List<Scrape.Status> SEVERITY =
            List.of(Scrape.Status.UNREACHABLE, Scrape.Status.ERROR, Scrape.Status.STALE);

    private ListenerView() {
    }

    /**
     * {@code ListenerListResponse}.
     *
     * @param snapshot 최신 수집(없으면 첫 수집 전 — 모든 행이 pending)
     * @param errors 적용 보고의 "열지 못한 리스너"
     */
    static JsonObject list(List<StoredListener> listeners, long revision, Optional<CollectedSnapshot> snapshot,
            Map<ApplyReports.Key, Map<String, String>> errors) {
        List<Json> rows = new ArrayList<>();
        for (StoredListener listener : listeners) {
            rows.add(listener(listener, snapshot, errors));
        }
        JsonObject.Builder out = JsonObject.builder();
        snapshot.ifPresent(collected -> out.put("collected_at", collected.collectedAt().toString()));
        return out.put("status", snapshot.map(collected -> status(collected.scrapes()))
                        .orElse(Scrape.Status.NOT_CONFIGURED).wire())
                .put("revision", revision)
                .put("listeners", new JsonArray(rows))
                .build();
    }

    /**
     * 리스너 하나({@code Listener}): 설정 칸 + ingest마다의 상태와 그 합.
     *
     * <p>합치기(spec Listener): 하나라도 {@code error}면 {@code error}, 모두 {@code listening}이면 {@code listening},
     * 모두 {@code stopped}면 {@code stopped}, 그 밖(적용 전·모름)은 {@code pending}. 여는 ingest가 하나면 그 ingest의
     * {@code counters}·{@code process}·{@code instance}를 최상위에도 둔다(S4 호환).
     */
    static JsonObject listener(StoredListener listener, Optional<CollectedSnapshot> snapshot,
            Map<ApplyReports.Key, Map<String, String>> errors) {
        List<JsonObject> instances = new ArrayList<>();
        for (Scrape scrape : snapshot.map(CollectedSnapshot::scrapes).orElse(List.of())) {
            if (!INGEST.equals(scrape.target().process()) || scrape.status() == Scrape.Status.NOT_CONFIGURED) {
                continue;
            }
            Optional<String> instance = SnapshotAssembler.instanceOf(scrape);
            if (listener.openedBy(instance)) {
                instances.add(instanceState(listener, scrape, instance, errors));
            }
        }
        String status = combined(listener, instances);
        JsonObject.Builder out = ConfigJson.listenerSpec(listener).put("status", status);
        instances.stream().filter(state -> "error".equals(text(state, "status"))).findFirst()
                .flatMap(state -> state.find("error")).ifPresent(error -> out.put("error", error));
        if (instances.size() == 1) {
            JsonObject only = instances.get(0);
            only.find("counters").ifPresent(counters -> out.put("counters", counters));
            out.put("process", only.find("process").orElseThrow());
            only.find("instance").ifPresent(name -> out.put("instance", name));
        }
        if (!instances.isEmpty()) {
            out.put("instances", new JsonArray(new ArrayList<>(instances)));
        }
        return out.build();
    }

    private static JsonObject instanceState(StoredListener listener, Scrape scrape, Optional<String> instance,
            Map<ApplyReports.Key, Map<String, String>> errors) {
        JsonObject.Builder out = JsonObject.builder().put("process", scrape.target().process());
        instance.ifPresent(name -> out.put("instance", name));
        Optional<JsonObject> counters = scrape.usable() ? counters(scrape, listener.id()) : Optional.empty();
        Optional<String> error = Optional.ofNullable(errors.get(new ApplyReports.Key(scrape.target().process(),
                instance))).map(byId -> byId.get(listener.id()));
        if (counters.isPresent()) {
            out.put("status", "listening")
                    .put("counters", SnapshotAssembler.withSource(counters.get(), scrape.target().process(), instance));
        } else if (!listener.enabled()) {
            out.put("status", "stopped");
        } else if (error.isPresent()) {
            // 이유는 ingest가 적은 글이다(포트 사용 중 등). 512자 상한(spec)으로 자른다.
            String text = error.get();
            out.put("status", "error").put("error", text.length() <= 512 ? text : text.substring(0, 512));
        } else {
            out.put("status", "pending");
        }
        return out.build();
    }

    private static String combined(StoredListener listener, List<JsonObject> instances) {
        if (instances.isEmpty()) {
            return listener.enabled() ? "pending" : "stopped";
        }
        List<String> states = instances.stream().map(state -> text(state, "status")).toList();
        if (states.contains("error")) {
            return "error";
        }
        if (states.stream().allMatch("listening"::equals)) {
            return "listening";
        }
        if (states.stream().allMatch("stopped"::equals)) {
            return "stopped";
        }
        return "pending";
    }

    /** 그 ingest 지표의 {@code ingest.listeners[]}에서 이 id의 행. */
    private static Optional<JsonObject> counters(Scrape scrape, String id) {
        Optional<Json> rows = scrape.metrics().orElseThrow().find("ingest")
                .flatMap(ingest -> ((JsonObject) ingest).find("listeners"));
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        for (Json item : ((JsonArray) rows.get()).items()) {
            JsonObject row = (JsonObject) item;
            if (id.equals(text(row, "id"))) {
                return Optional.of(row);
            }
        }
        return Optional.empty();
    }

    /** ingest 대상이 지금 이 리스너를 열고 있는가(지표에 행이 있다). 테스트 로그가 보낼 ingest를 고를 때 쓴다. */
    static boolean listening(Scrape scrape, String id) {
        return INGEST.equals(scrape.target().process()) && scrape.usable() && counters(scrape, id).isPresent();
    }

    /**
     * 목록의 {@code status}: ingest 대상이 하나도 설정되지 않았으면 {@code not_configured}, 모두 {@code ok}면 {@code ok},
     * 아니면 못 받은 대상 중 가장 심각한 상태다.
     */
    static Scrape.Status status(List<Scrape> scrapes) {
        List<Scrape> configured = scrapes.stream()
                .filter(scrape -> INGEST.equals(scrape.target().process()))
                .filter(scrape -> scrape.status() != Scrape.Status.NOT_CONFIGURED)
                .toList();
        if (configured.isEmpty()) {
            return Scrape.Status.NOT_CONFIGURED;
        }
        for (Scrape.Status severe : SEVERITY) {
            if (configured.stream().anyMatch(scrape -> scrape.status() == severe)) {
                return severe;
            }
        }
        return Scrape.Status.OK;
    }

    private static String text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(value -> ((JsonString) value).value())
                .orElse("");
    }
}
