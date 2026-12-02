package dev.clipsplatform.app.visibility.ops;

// GET /api/v1/ops/listeners{,/{id}} — ingest의 /internal/metrics(ingest.listeners[])에서 만든 읽기 전용 목록.
//
// 왜 ingest에 따로 묻지 않는가: ingest(D1·E1)에는 리스너 관리 API가 없다. 대신 수집기가 1초마다 받아 둔 지표에
// 리스너마다 id·protocol·port와 수치가 있다. 그것을 그대로 쓰면 추가 요청 없이 목록이 스냅샷과 같은 시점을 가리킨다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/** 리스너 목록 만들기. 상태가 없고 스레드 안전하다. */
final class ListenerView {

    /** 리스너를 내놓는 역할 이름 (ops-metrics.yaml ProcessName 예시 {@code ingest}). */
    static final String INGEST = "ingest";

    /** ops-metrics.yaml {@code Listener.id}. 지표의 {@code ListenerCounters.id}는 길이만 정해져 있어 더 좁다. */
    static final Pattern LISTENER_ID = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");

    /** 못 받은 이유의 심각한 순서. 대상이 여럿이면 가장 심각한 것을 목록의 상태로 낸다. */
    private static final List<Scrape.Status> SEVERITY =
            List.of(Scrape.Status.UNREACHABLE, Scrape.Status.ERROR, Scrape.Status.STALE);

    private ListenerView() {
    }

    /**
     * {@code ListenerListResponse}.
     *
     * <p>{@code status}: ingest 대상이 하나도 설정되지 않았으면 {@code not_configured}, 설정된 대상이 모두
     * {@code ok}면 {@code ok}, 아니면 못 받은 대상 중 가장 심각한 상태다. {@code ok}가 아닌 대상의 리스너는
     * 목록에 없다(오래된 목록을 그대로 보이지 않는다, 명세 규칙 3).
     */
    static JsonObject list(CollectedSnapshot snapshot) {
        return JsonObject.builder()
                .put("collected_at", snapshot.collectedAt().toString())
                .put("status", status(snapshot.scrapes()).wire())
                .put("listeners", new JsonArray(new ArrayList<>(listeners(snapshot))))
                .build();
    }

    /** {@code Listener} 하나. 없으면 빈 값. */
    static Optional<JsonObject> find(CollectedSnapshot snapshot, String id) {
        return listeners(snapshot).stream().filter(listener -> id.equals(text(listener, "id"))).findFirst();
    }

    private static Scrape.Status status(List<Scrape> scrapes) {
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

    private static List<JsonObject> listeners(CollectedSnapshot snapshot) {
        List<JsonObject> listeners = new ArrayList<>();
        for (Scrape scrape : snapshot.scrapes()) {
            if (!INGEST.equals(scrape.target().process()) || !scrape.usable()) {
                continue;
            }
            Optional<Json> counters = scrape.metrics().orElseThrow().find("ingest")
                    .flatMap(ingest -> ((JsonObject) ingest).find("listeners"));
            if (counters.isEmpty()) {
                continue;
            }
            for (Json item : ((JsonArray) counters.get()).items()) {
                listener((JsonObject) item).ifPresent(listeners::add);
            }
        }
        return listeners;
    }

    /**
     * 지표의 {@code ListenerCounters} → {@code Listener}. {@code Listener}는 {@code protocol}·{@code port}가 필수라
     * 그 둘을 모르는 항목, 그리고 id가 {@code Listener.id} 규칙에 맞지 않는 항목은 목록에 넣지 않는다.
     *
     * <p>{@code status}는 {@code listening}이다: ingest는 연 리스너만 지표에 담는다(열지 못하면 기동을 멈춘다, D1·E1).
     */
    private static Optional<JsonObject> listener(JsonObject counters) {
        String id = text(counters, "id");
        Optional<Json> protocol = counters.find("protocol").filter(JsonString.class::isInstance);
        Optional<Json> port = counters.find("port").filter(JsonNumber.class::isInstance);
        if (!LISTENER_ID.matcher(id).matches() || protocol.isEmpty() || port.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(JsonObject.builder()
                .put("id", id)
                .put("protocol", protocol.get())
                .put("port", port.get())
                .put("status", "listening")
                .put("counters", counters)
                .build());
    }

    private static String text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(value -> ((JsonString) value).value())
                .orElse("");
    }
}
