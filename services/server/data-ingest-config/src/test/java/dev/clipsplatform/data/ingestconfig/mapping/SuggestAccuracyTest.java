package dev.clipsplatform.data.ingestconfig.mapping;

// 붙여넣은 샘플로 낸 제안이 사람이 확정한 매핑(schema/model/mappings/*.json)과 얼마나 맞나 (작업 J44 완료 기준, MG IN-K4 "80% 이상").
//
// 표본: 확정 매핑이 있는 모듈 전부. 모듈마다 관리자가 붙여넣을 글을 만든다 — CSV 칸 이름 줄(원천 칸 이름) + 값 줄(원천 example,
// AGENTS.md §6: 샘플은 log-schema.json의 example에서만 만든다). 글은 server와 같은 경로로 간다: PastedSamples(줄·형식·이름 줄) →
// MappingSuggester.suggestPasted(A7 엔진) → 매핑 문서. 대조 규칙은 A7 보고서(schema/model/mappings-draft/REPORT.md §2)와 같다:
// 칸의 확정 대상 집합 T가 비었고 제안도 승격하지 않았으면, 또는 제안이 승격한 저장 이름이 T 안에 있으면 일치. 펼치기(expand)만 쓰는
// 칸은 세지 않는다. A7의 95.5%와 다른 점: 원천 description·displayName·타입 없이 **이름과 값만** 본다(화면에서 관리자가 주는 것).

import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.schema.suggest.content.SourceSchema;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SuggestAccuracyTest {

    /** MG IN-K4: 샘플을 붙여넣으면 80% 이상 자동 매핑. */
    private static final double TARGET = 0.80;

    private static Path schemaDir;
    private static MappingSuggester suggester;
    private static SourceSchema source;

    @BeforeAll
    static void load() {
        schemaDir = Path.of(System.getProperty("schema.dir"));
        suggester = new MappingSuggester(MappingContent.load(), SuggestEngine.load());
        source = SourceSchema.load(schemaDir.resolve("log-schema.json"));
    }

    /** 모듈 여러 개의 합. */
    private record Tally(int modules, int columns, int agree, int confirmedPromoted, int recalled, int toolPromoted,
            int toolCorrect, int classMatch, int headerDetected) {

        Tally plus(Tally o) {
            return new Tally(modules + o.modules, columns + o.columns, agree + o.agree,
                    confirmedPromoted + o.confirmedPromoted, recalled + o.recalled, toolPromoted + o.toolPromoted,
                    toolCorrect + o.toolCorrect, classMatch + o.classMatch, headerDetected + o.headerDetected);
        }

        String line(String label) {
            return "%s: 모듈 %d, 칸 %d, 일치 %s, 재현율 %s, 정밀도 %s, class_uid %d/%d, 이름 줄 자동 인식 %d/%d".formatted(label,
                    modules, columns, pct(agree, columns), pct(recalled, confirmedPromoted), pct(toolCorrect, toolPromoted),
                    classMatch, modules, headerDetected, modules);
        }
    }

    private static String pct(int numerator, int denominator) {
        return denominator == 0 ? "-" : "%.1f%%".formatted(numerator * 100.0 / denominator);
    }

    @Test
    void pastedExamplesAgreeWithConfirmedMappingsAtLeastTarget() throws IOException, JsonParseException {
        Tally withName = new Tally(0, 0, 0, 0, 0, 0, 0, 0, 0);
        Tally withoutName = withName;
        Tally metrics = withName;
        Tally others = withName;
        for (Path file : mappingFiles()) {
            JsonObject confirmed = (JsonObject) Json.parse(Files.readString(file, StandardCharsets.UTF_8));
            String module = text(confirmed, "module");
            SourceSchema.SourceModule sourceModule = source.modules().get(module);
            if (sourceModule == null) {
                continue;
            }
            Tally one = measure(confirmed, sourceModule, Optional.of(sourceModule.logName()));
            withName = withName.plus(one);
            withoutName = withoutName.plus(measure(confirmed, sourceModule, Optional.empty()));
            // 장비 지표(metrics, 확장 class 5999) 모듈과 그 밖을 따로 본다 — 지표 로그는 칸 이름이 장비마다 제각각이라 다르게 움직인다.
            if ("metrics".equals(text(confirmed, "category"))) {
                metrics = metrics.plus(one);
            } else {
                others = others.plus(one);
            }
        }
        // 결과 절(docs/plan/tasks/J44.md)에 옮겨 적는 수. CI 로그에도 남는다.
        System.out.println("[J44 제안 일치율] " + withName.line("로그 이름 있음"));
        System.out.println("[J44 제안 일치율] " + withoutName.line("로그 이름 없음"));
        System.out.println("[J44 제안 일치율] " + others.line("지표 밖 모듈(로그 이름 있음)"));
        System.out.println("[J44 제안 일치율] " + metrics.line("장비 지표 모듈, class 5999(로그 이름 있음)"));
        assertTrue(withName.modules() >= 40, "확정 매핑 표본이 너무 적다: " + withName.modules());
        assertTrue(withName.agree() >= TARGET * withName.columns(), withName.line("로그 이름 있음"));
        assertTrue(withoutName.agree() >= TARGET * withoutName.columns(), withoutName.line("로그 이름 없음"));
    }

    private static List<Path> mappingFiles() throws IOException {
        try (Stream<Path> files = Files.list(schemaDir.resolve("model").resolve("mappings"))) {
            return files.filter(p -> String.valueOf(p.getFileName()).endsWith(".json")).sorted().toList();
        }
    }

    private static Tally measure(JsonObject confirmed, SourceSchema.SourceModule module, Optional<String> logName) {
        List<String> names = distinctNames(module);
        String text = csvLine(names) + "\n" + csvLine(module.fields().stream().map(f -> f.example().orElse("")).toList())
                + "\n";
        PastedSamples.Split split = PastedSamples.split(text.getBytes(StandardCharsets.UTF_8), "udp", 514,
                Instant.parse("2026-12-25T00:00:00Z"), Optional.empty(), PastedSamples.HeaderMode.AUTO);
        boolean headerDetected = !split.columnNames().isEmpty();
        if (!headerDetected) {
            // 값 줄이 이름 모양뿐이라 자동 판별이 이름 줄을 못 알아봤다. 화면에서 관리자가 "첫 줄은 칸 이름"을 고른 것과 같게 다시 나눈다.
            split = PastedSamples.split(text.getBytes(StandardCharsets.UTF_8), "udp", 514,
                    Instant.parse("2026-12-25T00:00:00Z"), Optional.of("csv"), PastedSamples.HeaderMode.FIRST_LINE);
        }
        JsonObject suggestion = suggester.suggestPasted(split, logName, Optional.empty());
        JsonObject mapping = (JsonObject) suggestion.find("mapping").orElseThrow();

        Map<String, Set<String>> truth = targetsByColumn(confirmed);
        Set<String> expand = expandColumns(confirmed);
        Map<String, Optional<String>> chosen = new LinkedHashMap<>();
        JsonArray fields = (JsonArray) mapping.find("fields").orElseThrow();
        for (int i = 0; i < fields.size(); i++) {
            JsonObject field = (JsonObject) fields.get(i);
            String from = text(field, "from", 0);
            int column = Integer.parseInt(from.substring("col_".length())) - 1;
            boolean promoted = "promote".equals(text(field, "disposition"));
            chosen.put(names.get(column), promoted ? Optional.of(text(field, "flat_name")) : Optional.empty());
        }
        int columns = 0;
        int agree = 0;
        int confirmedPromoted = 0;
        int recalled = 0;
        int toolPromoted = 0;
        int toolCorrect = 0;
        for (String name : names) {
            Set<String> t = truth.getOrDefault(name, Set.of());
            if (t.isEmpty() && expand.contains(name)) {
                continue;
            }
            columns++;
            Optional<String> pick = chosen.getOrDefault(name, Optional.empty());
            boolean hit = pick.map(t::contains).orElse(false);
            if (t.isEmpty() && pick.isEmpty() || hit) {
                agree++;
            }
            if (!t.isEmpty()) {
                confirmedPromoted++;
                recalled += hit ? 1 : 0;
            }
            if (pick.isPresent()) {
                toolPromoted++;
                toolCorrect += hit ? 1 : 0;
            }
        }
        long classUid = ((JsonNumber) ((JsonObject) mapping.find("event_class").orElseThrow())
                .find("class_uid").orElseThrow()).longValue();
        long confirmedClass = classOf(confirmed);
        return new Tally(1, columns, agree, confirmedPromoted, recalled, toolPromoted, toolCorrect,
                classUid == confirmedClass ? 1 : 0, headerDetected ? 1 : 0);
    }

    private static long classOf(JsonObject confirmed) {
        return ((JsonNumber) ((JsonObject) confirmed.find("ocsf").orElseThrow()).find("class_uid").orElseThrow())
                .longValue();
    }

    /** 확정 매핑의 {@code from}과 같은 이름: 원천 uniqueName, 같은 이름이 두 번이면 {@code 이름@칸번호}(A7 SourceInputs와 같다). */
    private static List<String> distinctNames(SourceSchema.SourceModule module) {
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (SourceSchema.SourceField field : module.fields()) {
            String name = field.uniqueName();
            if (!seen.add(name)) {
                name = name + "@" + field.columnIndex();
                seen.add(name);
            }
            out.add(name);
        }
        return out;
    }

    /** 칸마다 큰따옴표로 감싼다(값에 쉼표가 있어도 칸이 어긋나지 않게, RFC 4180). */
    private static String csvLine(List<String> values) {
        List<String> quoted = new ArrayList<>();
        for (String value : values) {
            quoted.add("\"" + value.replace("\n", " ").replace("\"", "\"\"") + "\"");
        }
        return String.join(",", quoted);
    }

    private static Map<String, Set<String>> targetsByColumn(JsonObject confirmed) {
        Map<String, Set<String>> out = new LinkedHashMap<>();
        for (String section : List.of("common", "category_fields")) {
            Optional<Json> lines = confirmed.find(section);
            if (lines.isEmpty()) {
                continue;
            }
            JsonArray array = (JsonArray) lines.get();
            for (int i = 0; i < array.size(); i++) {
                JsonObject line = (JsonObject) array.get(i);
                String target = text(line, "target");
                for (String column : fromColumns(line.find("from"))) {
                    out.computeIfAbsent(column, c -> new LinkedHashSet<>()).add(target);
                }
            }
        }
        return out;
    }

    private static Set<String> expandColumns(JsonObject confirmed) {
        Set<String> out = new LinkedHashSet<>();
        Optional<Json> rows = confirmed.find("expand").filter(JsonObject.class::isInstance)
                .flatMap(e -> ((JsonObject) e).find("rows"));
        if (rows.isEmpty()) {
            return out;
        }
        JsonArray array = (JsonArray) rows.get();
        for (int i = 0; i < array.size(); i++) {
            out.addAll(fromColumns(((JsonObject) array.get(i)).find("from")));
        }
        return out;
    }

    private static List<String> fromColumns(Optional<Json> from) {
        List<String> out = new ArrayList<>();
        if (from.isPresent() && from.get() instanceof JsonString s) {
            out.add(s.value());
        } else if (from.isPresent() && from.get() instanceof JsonArray array) {
            for (int i = 0; i < array.size(); i++) {
                out.add(((JsonString) array.get(i)).value());
            }
        }
        return out;
    }

    private static String text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(v -> ((JsonString) v).value()).orElse("");
    }

    private static String text(JsonObject object, String name, int index) {
        return ((JsonString) ((JsonArray) object.find(name).orElseThrow()).get(index)).value();
    }
}
