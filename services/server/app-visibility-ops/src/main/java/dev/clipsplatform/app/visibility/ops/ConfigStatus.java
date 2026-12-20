package dev.clipsplatform.app.visibility.ops;

// 설정 리비전 상태 (IC-R15): GET /api/v1/ingest/config/revision(ingest-config.yaml ConfigRevisionStatus)과
// PipelineSnapshot.config(ops-metrics.yaml ConfigRevisionSummary). 둘이 같은 값을 다른 자세함으로 보인다.
//
// ingest마다의 값 = 적용 보고(POST /internal/config/applied)와 ingest 지표(ProcessMetrics.config) 중 늦은 것(ApplyReports).

import dev.clipsplatform.data.ingestconfig.ApplyReports;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 리비전 상태 만들기. 상태가 없다. */
final class ConfigStatus {

    private ConfigStatus() {
    }

    /** {@code ConfigRevisionStatus}. */
    static JsonObject revision(IngestConfig config, List<Scrape> scrapes) {
        long server = config.serverRevision();
        List<Json> ingests = new ArrayList<>();
        for (ApplyReports.IngestState state : config.reports().status(server, observations(scrapes))) {
            Optional<ApplyReports.Observation> latest = state.latest();
            JsonObject.Builder row = JsonObject.builder().put("process", state.key().process());
            state.key().instance().ifPresent(name -> row.put("instance", name));
            ingests.add(row.put("state", state.state())
                    .put("applied_revision", latest.map(o -> Json.of(o.appliedRevision())).orElse(Json.ofNull()))
                    .put("source", latest.flatMap(ApplyReports.Observation::source).map(Json::of).orElse(Json.ofNull()))
                    .put("last_attempted_revision", latest.flatMap(ApplyReports.Observation::attemptedRevision)
                            .map(Json::of).orElse(Json.ofNull()))
                    .put("last_error", latest.flatMap(ApplyReports.Observation::error).map(Json::of)
                            .orElse(Json.ofNull()))
                    .put("last_report_at", latest.map(o -> Json.of(o.at().toString())).orElse(Json.ofNull()))
                    .put("last_poll_at", state.lastPollAt().map(at -> Json.of(at.toString())).orElse(Json.ofNull()))
                    .build());
        }
        return JsonObject.builder()
                .put("server_revision", server)
                .put("content_schema_version", config.content().schemaVersion())
                .put("ingests", new JsonArray(ingests))
                .build();
    }

    /** {@code ConfigRevisionSummary}(PipelineSnapshot.config). 저장소를 읽지 못하면 server_revision은 null이다. */
    static JsonObject summary(IngestConfig config, List<Scrape> scrapes) {
        Optional<Long> server;
        try {
            server = Optional.of(config.serverRevision());
        } catch (RuntimeException e) {
            // spec: PostgreSQL을 읽을 수 없으면 null. 지표 조립을 멈추지 않는다.
            server = Optional.empty();
        }
        List<Json> ingests = new ArrayList<>();
        for (ApplyReports.IngestState state : config.reports().status(server.orElse(-1L), observations(scrapes))) {
            JsonObject.Builder row = JsonObject.builder().put("process", state.key().process());
            state.key().instance().ifPresent(name -> row.put("instance", name));
            row.put("state", server.isPresent() ? state.state() : "unknown");
            state.latest().ifPresent(latest -> row.put("applied", applied(latest)));
            ingests.add(row.build());
        }
        return JsonObject.builder()
                .put("server_revision", server.map(Json::of).orElse(Json.ofNull()))
                .put("ingests", new JsonArray(ingests))
                .build();
    }

    private static JsonObject applied(ApplyReports.Observation observation) {
        return JsonObject.builder()
                .put("applied_revision", observation.appliedRevision())
                .put("source", observation.source().orElse("none"))
                .put("last_attempted_revision", observation.attemptedRevision().map(Json::of).orElse(Json.ofNull()))
                .put("last_result", observation.failed().map(failed -> Json.of(failed ? "failed" : "applied"))
                        .orElse(Json.ofNull()))
                .put("last_error", observation.error()
                        .map(text -> Json.of(text.length() <= 512 ? text : text.substring(0, 512)))
                        .orElse(Json.ofNull()))
                .build();
    }

    /** 수집 대상 ingest마다 지표의 {@code config}(없거나 못 받았으면 빈 값). */
    static Map<ApplyReports.Key, Optional<ApplyReports.Observation>> observations(List<Scrape> scrapes) {
        Map<ApplyReports.Key, Optional<ApplyReports.Observation>> out = new LinkedHashMap<>();
        for (Scrape scrape : scrapes) {
            if (!ListenerView.INGEST.equals(scrape.target().process())
                    || scrape.status() == Scrape.Status.NOT_CONFIGURED) {
                continue;
            }
            ApplyReports.Key key = new ApplyReports.Key(scrape.target().process(), SnapshotAssembler.instanceOf(scrape));
            out.put(key, scrape.usable() ? observation(scrape) : Optional.empty());
        }
        return out;
    }

    private static Optional<ApplyReports.Observation> observation(Scrape scrape) {
        Optional<JsonObject> config = scrape.metrics().flatMap(metrics -> metrics.find("config"))
                .filter(JsonObject.class::isInstance).map(JsonObject.class::cast);
        Optional<Long> applied = config.flatMap(c -> number(c, "applied_revision"));
        if (applied.isEmpty() || scrape.processCollectedAt().isEmpty()) {
            return Optional.empty();
        }
        JsonObject state = config.get();
        Optional<String> result = text(state, "last_result");
        return Optional.of(new ApplyReports.Observation(applied.get(), text(state, "source"),
                number(state, "last_attempted_revision"), result.map("failed"::equals), text(state, "last_error"),
                Map.of(), scrape.processCollectedAt().get()));
    }

    private static Optional<Long> number(JsonObject object, String name) {
        return object.find(name).filter(JsonNumber.class::isInstance).map(v -> ((JsonNumber) v).longValue());
    }

    private static Optional<String> text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(v -> ((JsonString) v).value());
    }
}
