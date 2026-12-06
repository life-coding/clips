package dev.clipsplatform.app.visibility.ops;

// 대상별 ProcessMetrics → PipelineSnapshot 하나 (ops-metrics.yaml PipelineSnapshot).
//
// 합치는 규칙(README "스냅샷 조립"):
//  - processes[]: 대상마다 하나. 화면은 이것을 먼저 본다.
//  - ok가 아닌 대상은 지표 값에 아무것도 보태지 않는다(명세 규칙 1). 그 대상의 단계·자원 행은 빠지고, 그 대상만이
//    원천인 값은 나오지 않는다. 0으로 채우지 않는다.
//  - 배열(stages, consumers, resources, journal.streams, ingest.listeners)은 이어 붙인다. 행마다 원천의
//    process·instance를 채운다(S4 규칙 4) — ingest Go·Java를 함께 띄우면 같은 이름의 행이 둘이다. 합산하지 않는다.
//  - by_device_type·by_module은 코드값별로 더한다(ingest가 둘이면 분포를 합친다).
//  - 한 값을 여러 프로세스가 내면(ingest Go·Java를 함께 띄운 경우의 io·latency): 이름이 _total이면 더하고,
//    그 밖에는 값이 모두 같을 때만 그 값, 다르면 null(어느 쪽인지 모른다). 하나라도 null이면 합도 null이다.

import com.sun.management.OperatingSystemMXBean;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 스냅샷 조립. 상태가 없고 스레드 안전하다. */
final class SnapshotAssembler {

    /** 단계도의 순서 (ops-metrics.yaml PipelineSnapshot.stages). */
    private static final List<String> STAGE_ORDER = List.of("recv", "parse", "journal_append", "store_insert");

    private SnapshotAssembler() {
    }

    /**
     * @param collectedAt 스냅샷 시각
     * @param windowSeconds 비율 값의 창 길이(수집 주기)
     * @param scrapes 대상별 결과. server 자신을 포함한다(비어 있지 않다)
     * @param host 호스트 자원. 모르면 빈 값
     */
    static JsonObject assemble(Instant collectedAt, double windowSeconds, List<Scrape> scrapes,
            Optional<JsonObject> host) {
        List<Scrape> usable = scrapes.stream().filter(Scrape::usable).toList();
        JsonObject.Builder out = JsonObject.builder()
                .put("collected_at", collectedAt.toString())
                .put("window_seconds", Json.of(windowSeconds));
        List<Json> processes = new ArrayList<>(scrapes.size());
        for (Scrape scrape : scrapes) {
            processes.add(processStatus(scrape));
        }
        out.put("processes", new JsonArray(processes));
        host.ifPresent(value -> out.put("host", value));
        ingest(usable).ifPresent(value -> out.put("ingest", value));
        out.put("stages", new JsonArray(stages(usable)));
        journal(usable).ifPresent(value -> out.put("journal", value));
        out.put("consumers", new JsonArray(concat(usable, "consumers")));
        out.put("resources", new JsonArray(resources(usable)));
        mergeScalars(sections(usable, "io")).ifPresent(value -> out.put("io", value));
        mergeScalars(sections(usable, "latency")).ifPresent(value -> out.put("latency", value));
        query(usable).ifPresent(value -> out.put("query", value));
        return out.build();
    }

    /** {@code ProcessStatus} 하나. {@code ok}가 아니면 지표에서 온 값({@code started_at} 등)은 {@code null}이다. */
    private static Json processStatus(Scrape scrape) {
        ScrapeTarget target = scrape.target();
        JsonObject.Builder out = JsonObject.builder().put("process", target.process());
        instanceOf(scrape).ifPresent(value -> out.put("instance", value));
        out.put("status", scrape.status().wire());
        out.put("collected_at", scrape.processCollectedAt().<Json>map(at -> Json.of(at.toString()))
                .orElse(JsonNull.INSTANCE));
        out.put("age_ms", scrape.ageMillis().<Json>map(Json::of).orElse(JsonNull.INSTANCE));
        Optional<JsonObject> usable = scrape.usable() ? scrape.metrics() : Optional.empty();
        out.put("started_at", member(usable, "started_at"));
        out.put("last_recovery_ms", member(usable, "last_recovery_ms"));
        // runtime은 지표 값이 아니라 프로세스의 성질이다. stale이어도 알면 알린다.
        scrape.metrics().flatMap(metrics -> metrics.find("resources"))
                .flatMap(resources -> resources instanceof JsonObject object ? object.find("runtime")
                        : Optional.empty())
                .ifPresent(runtime -> out.put("runtime", runtime));
        out.put("scrape_error", scrape.error().<Json>map(Json::of).orElse(JsonNull.INSTANCE));
        return out.build();
    }

    /** 설정의 instance가 우선이다. 없으면 프로세스가 적은 값. */
    static Optional<String> instanceOf(Scrape scrape) {
        if (scrape.target().instance().isPresent()) {
            return scrape.target().instance();
        }
        return scrape.metrics().flatMap(metrics -> metrics.find("instance"))
                .filter(JsonString.class::isInstance).map(value -> ((JsonString) value).value());
    }

    private static Json member(Optional<JsonObject> object, String name) {
        return object.flatMap(value -> value.find(name)).orElse(JsonNull.INSTANCE);
    }

    private static Optional<JsonObject> ingest(List<Scrape> usable) {
        List<JsonObject> sections = sections(usable, "ingest");
        if (sections.isEmpty()) {
            return Optional.empty();
        }
        List<Json> listeners = new ArrayList<>();
        for (Scrape scrape : usable) {
            Optional<Json> section = scrape.metrics().orElseThrow().find("ingest");
            if (section.isPresent()) {
                listeners.addAll(sourced(array((JsonObject) section.get(), "listeners"), scrape));
            }
        }
        JsonObject.Builder out = JsonObject.builder().put("listeners", new JsonArray(listeners));
        out.put("by_device_type", new JsonArray(mergeCounters(sections, "by_device_type", "device_type")));
        out.put("by_module", new JsonArray(mergeCounters(sections, "by_module", "module_id")));
        mergeScalars(sections).ifPresent(scalars -> scalars.members().forEach(out::put));
        // S5 표의 개수·격리 사용량: ingest마다 따로 센 값이라 더한다(_total·tracked·lines·bytes_used·files). 상한·기간·
        // 시각은 같을 때만 그 값이다(mergeValues).
        for (String table : List.of("unregistered", "candidates", "quarantine")) {
            List<JsonObject> parts = children(sections, table);
            if (!parts.isEmpty()) {
                out.put(table, mergeTable(parts));
            }
        }
        return Optional.of(out.build());
    }

    /** 단계는 단계도 순서로, 같은 단계 안에서는 대상 순서로 놓는다. 비어 있는 {@code process}·{@code instance}는 채운다. */
    private static List<Json> stages(List<Scrape> usable) {
        List<JsonObject> stages = new ArrayList<>();
        for (Scrape scrape : usable) {
            for (Json stage : sourced(array(scrape.metrics().orElseThrow(), "stages"), scrape)) {
                stages.add((JsonObject) stage);
            }
        }
        stages.sort(Comparator.comparingInt(stage -> STAGE_ORDER.indexOf(text(stage, "stage"))));
        return new ArrayList<>(stages);
    }

    private static Optional<JsonObject> journal(List<Scrape> usable) {
        List<JsonObject> sections = sections(usable, "journal");
        if (sections.isEmpty()) {
            return Optional.empty();
        }
        List<Json> streams = new ArrayList<>();
        for (Scrape scrape : usable) {
            Optional<Json> section = scrape.metrics().orElseThrow().find("journal");
            if (section.isPresent()) {
                streams.addAll(sourced(array((JsonObject) section.get(), "streams"), scrape));
            }
        }
        return Optional.of(JsonObject.builder().put("streams", new JsonArray(streams)).build());
    }

    /** 자원 행: 대상 이름(process·instance)을 설정 값으로 맞춘다. 같은 역할이 둘이어도 행을 가를 수 있게. */
    private static List<Json> resources(List<Scrape> usable) {
        List<Json> rows = new ArrayList<>();
        for (Scrape scrape : usable) {
            scrape.metrics().orElseThrow().find("resources").ifPresent(value -> {
                JsonObject row = with((JsonObject) value, "process", Json.of(scrape.target().process()));
                Optional<String> instance = instanceOf(scrape);
                rows.add(instance.isPresent() ? with(row, "instance", Json.of(instance.get())) : row);
            });
        }
        return rows;
    }

    private static List<Json> concat(List<Scrape> usable, String name) {
        List<Json> items = new ArrayList<>();
        for (Scrape scrape : usable) {
            items.addAll(sourced(array(scrape.metrics().orElseThrow(), name), scrape));
        }
        return items;
    }

    private static List<Json> sourced(List<Json> rows, Scrape scrape) {
        Optional<String> instance = instanceOf(scrape);
        List<Json> out = new ArrayList<>(rows.size());
        for (Json row : rows) {
            out.add(withSource((JsonObject) row, scrape.target().process(), instance));
        }
        return out;
    }

    /**
     * 행에 원천의 {@code process}·{@code instance}를 채운다. 행이 이미 적었으면 그대로 둔다 — {@code /internal/metrics}의
     * 행은 생략하거나 최상위와 같은 값을 적는다(ops-metrics.yaml "프로세스 구분" 규칙 3).
     */
    static JsonObject withSource(JsonObject row, String process, Optional<String> instance) {
        JsonObject out = row.has("process") ? row : with(row, "process", Json.of(process));
        if (instance.isPresent() && !out.has("instance")) {
            out = with(out, "instance", Json.of(instance.get()));
        }
        return out;
    }

    /**
     * 질의 지표(S4). v0에서 질의를 실행하는 프로세스는 server 하나이므로 server의 묶음을 그대로 옮긴다. 다른 프로세스가
     * 같은 묶음을 내도 섞지 않는다 — 합치는 규칙(엔진별 몫을 어떻게 더할지)이 명세에 없다.
     */
    private static Optional<JsonObject> query(List<Scrape> usable) {
        for (Scrape scrape : usable) {
            if (ScrapeTarget.SERVER_PROCESS.equals(scrape.target().process())) {
                return scrape.metrics().orElseThrow().find("query").map(JsonObject.class::cast);
            }
        }
        return Optional.empty();
    }

    private static List<JsonObject> sections(List<Scrape> usable, String name) {
        List<JsonObject> sections = new ArrayList<>();
        for (Scrape scrape : usable) {
            scrape.metrics().orElseThrow().find(name).ifPresent(value -> sections.add((JsonObject) value));
        }
        return sections;
    }

    /** 같은 이름의 하위 객체들(ingest 묶음마다의 unregistered 등). */
    private static List<JsonObject> children(List<JsonObject> parents, String name) {
        List<JsonObject> out = new ArrayList<>();
        for (JsonObject parent : parents) {
            parent.find(name).filter(JsonObject.class::isInstance).ifPresent(value -> out.add((JsonObject) value));
        }
        return out;
    }

    /** 개수는 더하는 칸(ingest마다 따로 센 것). 나머지(상한·기간·시각)는 같을 때만 그 값이다. */
    private static final java.util.Set<String> ADDITIVE = java.util.Set.of("tracked", "lines", "files", "bytes_used");

    private static JsonObject mergeTable(List<JsonObject> parts) {
        Map<String, List<Json>> byName = new LinkedHashMap<>();
        for (JsonObject part : parts) {
            part.members().forEach((name, value) -> byName.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value));
        }
        JsonObject.Builder out = JsonObject.builder();
        byName.forEach((name, values) -> {
            if (values.size() < parts.size()) {
                // 어떤 ingest가 그 칸을 내지 않았다. 일부만의 합·값은 모른다(null)로 둔다.
                out.put(name, JsonNull.INSTANCE);
            } else {
                out.put(name, ADDITIVE.contains(name) && values.size() > 1 ? sum(values) : mergeValues(name, values));
            }
        });
        return out.build();
    }

    /** 분포(코드값별 건수·EPS)를 코드값으로 묶어 더한다. 이름(label)은 처음 나온 null 아닌 값이다. */
    private static List<Json> mergeCounters(List<JsonObject> sections, String arrayName, String keyName) {
        Map<Long, List<JsonObject>> byKey = new LinkedHashMap<>();
        for (JsonObject section : sections) {
            for (Json item : array(section, arrayName)) {
                JsonObject counter = (JsonObject) item;
                long key = ((JsonNumber) counter.find(keyName).orElseThrow()).longValue();
                byKey.computeIfAbsent(key, ignored -> new ArrayList<>()).add(counter);
            }
        }
        List<Json> merged = new ArrayList<>(byKey.size());
        byKey.forEach((key, counters) -> {
            JsonObject.Builder out = JsonObject.builder().put(keyName, key);
            counters.stream().map(counter -> counter.find("label").orElse(JsonNull.INSTANCE))
                    .filter(label -> !(label instanceof JsonNull)).findFirst()
                    .ifPresentOrElse(label -> out.put("label", label), () -> out.put("label", JsonNull.INSTANCE));
            // 모듈 행의 출처(origin·log_type_id)는 처음 나온 null 아닌 값이다(같은 모듈이면 같다).
            for (String text : List.of("origin", "log_type_id")) {
                counters.stream().map(counter -> counter.find(text).orElse(JsonNull.INSTANCE))
                        .filter(value -> !(value instanceof JsonNull)).findFirst().ifPresent(value -> out.put(text, value));
            }
            for (String metric : List.of("events_total", "eps", "parse_failed_total", "parse_partial_total")) {
                List<Json> values = counters.stream().map(counter -> counter.find(metric))
                        .flatMap(Optional::stream).toList();
                if (!values.isEmpty()) {
                    // 어떤 원천이 그 값을 빠뜨렸다면 합은 일부만의 합이다 — 모른다(null)로 둔다.
                    out.put(metric, values.size() == counters.size() ? sum(values) : JsonNull.INSTANCE);
                }
            }
            merged.add(out.build());
        });
        return merged;
    }

    /**
     * 스칼라 필드만 합친다(객체·배열 필드는 호출자가 따로 다룬다).
     *
     * @return 합친 값. 원천이 없으면 빈 값
     */
    private static Optional<JsonObject> mergeScalars(List<JsonObject> sections) {
        if (sections.isEmpty()) {
            return Optional.empty();
        }
        Map<String, List<Json>> byName = new LinkedHashMap<>();
        for (JsonObject section : sections) {
            section.members().forEach((name, value) -> {
                if (!(value instanceof JsonArray) && !(value instanceof JsonObject)) {
                    byName.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
                }
            });
        }
        JsonObject.Builder out = JsonObject.builder();
        byName.forEach((name, values) -> out.put(name, mergeValues(name, values)));
        return Optional.of(out.build());
    }

    private static Json mergeValues(String name, List<Json> values) {
        if (values.size() == 1) {
            return values.get(0);
        }
        if (name.endsWith("_total")) {
            return sum(values);
        }
        String first = values.get(0).toJson();
        for (Json value : values) {
            if (!value.toJson().equals(first)) {
                // 두 프로세스가 다른 값을 낸 비율·지연·플래그다. 어느 쪽이 맞는지 모른다.
                return JsonNull.INSTANCE;
            }
        }
        return values.get(0);
    }

    /** 수의 합. 하나라도 null(모른다)이면 합도 모른다. 모두 정수면 정수로 더한다. */
    private static Json sum(List<Json> values) {
        boolean integral = true;
        long longSum = 0;
        double doubleSum = 0;
        for (Json value : values) {
            if (!(value instanceof JsonNumber number)) {
                return JsonNull.INSTANCE;
            }
            integral &= number.integral();
            if (number.integral()) {
                longSum = saturatingAdd(longSum, number.longValue());
            }
            doubleSum += number.doubleValue();
        }
        return integral ? Json.of(longSum) : Json.of(doubleSum);
    }

    private static long saturatingAdd(long a, long b) {
        long result = a + b;
        // 둘 다 0 이상이다(MetricsShape가 음수를 null로 바꾼다). 넘치면 음수가 된다.
        return result < 0 ? Long.MAX_VALUE : result;
    }

    private static List<Json> array(JsonObject object, String name) {
        return object.find(name).filter(JsonArray.class::isInstance).map(value -> ((JsonArray) value).items())
                .orElse(List.of());
    }

    private static String text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(value -> ((JsonString) value).value())
                .orElse("");
    }

    private static JsonObject with(JsonObject object, String name, Json value) {
        Map<String, Json> members = new LinkedHashMap<>(object.members());
        members.put(name, value);
        return new JsonObject(members);
    }

    /**
     * 호스트 자원 ({@code HostMetrics}). server가 파이프라인과 같은 호스트에 있다고 본다(어플라이언스 단일 호스트, PoC).
     *
     * <p>{@code mem_available_bytes}는 {@code null}이다: JVM은 "빈 메모리"(free)만 주는데, 리눅스에서 그것은 페이지
     * 캐시를 뺀 값이라 "쓸 수 있는 메모리"(available)보다 훨씬 작다. 다른 값을 같은 이름으로 내지 않는다.
     */
    static Optional<JsonObject> host() {
        JsonObject.Builder out = JsonObject.builder()
                .put("cpu_cores", Runtime.getRuntime().availableProcessors());
        double load = ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage();
        out.put("load_avg_1m", load >= 0 ? Json.of(load) : JsonNull.INSTANCE);
        if (ManagementFactory.getOperatingSystemMXBean() instanceof OperatingSystemMXBean os) {
            double cpu = os.getCpuLoad();
            out.put("cpu_percent", cpu >= 0 && cpu <= 1 ? Json.of(cpu * 100.0) : JsonNull.INSTANCE);
            long total = os.getTotalMemorySize();
            out.put("mem_total_bytes", total > 0 ? Json.of(total) : JsonNull.INSTANCE);
        } else {
            out.put("cpu_percent", JsonNull.INSTANCE).put("mem_total_bytes", JsonNull.INSTANCE);
        }
        out.put("mem_available_bytes", JsonNull.INSTANCE);
        return Optional.of(out.build());
    }
}
