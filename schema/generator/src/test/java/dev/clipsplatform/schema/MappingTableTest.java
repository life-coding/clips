package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import com.fasterxml.jackson.databind.JsonNode;
import dev.clipsplatform.data.schema.Expands;
import dev.clipsplatform.data.schema.Mappings;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 생성된 매핑 표가 정규화에 **충분한지** 본다 (작업 A4). 표만 쓰는 {@link TableMapper}가
 * 골든 모듈 전부를 재현하고, 실패 경로(keep_raw)에서도 {@link ReferenceMapper}와 같은 결과를 내야 한다.
 */
class MappingTableTest {

    private final Registry registry = TestSchema.registry();
    private final SampleBuilder samples = new SampleBuilder(registry);
    private final ReferenceParser parser = new ReferenceParser(registry);
    private final ReferenceMapper mapper = new ReferenceMapper(registry);

    @Test
    @DisplayName("표 기반 실행이 골든 기대값(펼치기 없는 모듈 전부)과 일치한다")
    void tableReproducesEveryGolden() {
        assertEquals(47, registry.pocModules().size());
        List<String> failures = new ArrayList<>();
        for (String moduleKey : registry.pocModules()) {
            if (registry.resolvedModule(moduleKey).mapping().expand() != null) {
                continue; // 펼치기 모듈의 기대값은 expanded.json뿐이다 — expandTableMatchesReference가 본다
            }
            JsonNode expected = Content.read(TestSchema.schemaDir().resolve("golden").resolve(moduleKey)
                    .resolve("expected.json"));
            int moduleId = expected.path("journal_header").path("module_id").asInt();
            String[] values = valuesFromNames(moduleId, expected.path("parsed_columns"));
            Set<String> expectedFlags = flagsOf(expected.path("journal_header").path("flags"));

            TableMapper.Result actual = TableMapper.map(moduleId, values,
                    expectedFlags.contains("FLAG_PARSE_PARTIAL") && !anyRawField(expected));

            if (!fieldsOf(expected).equals(actual.fields())) {
                failures.add(moduleKey + ": 필드가 다르다\n  기대 " + fieldsOf(expected) + "\n  실제 " + actual.fields());
            }
            if (expected.path("journal_header").path("event_time_us").asLong() != actual.eventTimeUs()) {
                failures.add(moduleKey + ": event_time_us가 다르다");
            }
            if (!expectedFlags.equals(actual.flags())) {
                failures.add(moduleKey + ": flags가 다르다 " + expectedFlags + " / " + actual.flags());
            }
        }
        assertTrue(failures.isEmpty(), String.join("\n", failures));
    }

    @Test
    @DisplayName("매핑 칸이 깨지거나 비어도 표 기반 실행이 기준 구현과 같다 (keep_raw 경로)")
    void tableMatchesReferenceOnInvalidAndMissingValues() {
        List<String> failures = new ArrayList<>();
        int cases = 0;
        for (String moduleKey : registry.pocModules()) {
            Registry.ResolvedModule module = registry.resolvedModule(moduleKey);
            ReferenceParser.Outcome golden = parser.parse(
                    samples.buildLine(moduleKey).getBytes(StandardCharsets.UTF_8), module.parser());
            assertFalse(golden.isRejected(), moduleKey);
            List<Parsers.Column> columns = Parsers.columnsOf(module.moduleId());

            for (Mappings.Mapping mapping : Mappings.of(module.moduleId())) {
                for (int slot = 0; slot < mapping.from().size(); slot++) {
                    String columnName = columns.get(mapping.from().get(slot)).name();
                    // 깨진 값, 사전에 없는 코드, 넘치는 수, 빈 칸
                    for (String broken : new String[] {"zz!bad", "99999999999999999999", null}) {
                        Map<String, String> mutated = new HashMap<>(golden.columns());
                        if (broken == null) {
                            mutated.remove(columnName);
                        } else {
                            mutated.put(columnName, broken);
                        }
                        cases++;
                        compare(module, mutated, golden.partial(), moduleKey + "/" + columnName + "=" + broken,
                                failures);
                    }
                }
            }
        }
        assertTrue(cases > 200, "변형 사례가 너무 적다: " + cases);
        assertTrue(failures.isEmpty(), String.join("\n", failures));
    }

    @Test
    @DisplayName("펼치기: 생성된 표(Expands)만으로 골든 expanded.json을 재현하고, 값 칸이 깨지거나 비어도 기준 구현과 같다")
    void expandTableMatchesReference() {
        List<String> failures = new ArrayList<>();
        int cases = 0;
        int modules = 0;
        for (String moduleKey : registry.pocModules()) {
            Registry.ResolvedModule module = registry.resolvedModule(moduleKey);
            if (module.mapping().expand() == null) {
                assertTrue(Expands.of(module.moduleId()).isEmpty(), moduleKey + ": 펼치기 없는 모듈에 표가 있다");
                continue;
            }
            modules++;
            ReferenceParser.Outcome golden = parser.parse(
                    samples.buildLine(moduleKey).getBytes(StandardCharsets.UTF_8), module.parser());
            assertFalse(golden.isRejected(), moduleKey);

            // 1) 골든 그대로
            JsonNode committed = Content.read(TestSchema.schemaDir().resolve("golden").resolve(moduleKey)
                    .resolve(GoldenTest.EXPANDED));
            failures.addAll(compareExpanded(module, golden.columns(), golden.partial(), committed, moduleKey + "/골든"));

            // 2) 값 칸 하나씩: 수가 아님, 음수, NaN, 넘치는 수, 빈 칸. 3) 모든 값 칸이 빈 줄(낼 줄 0개)
            List<Parsers.Column> columns = Parsers.columnsOf(module.moduleId());
            Expands.Expand table = Expands.of(module.moduleId()).orElseThrow();
            Map<String, String> allEmpty = new HashMap<>(golden.columns());
            for (Expands.Row row : table.rows()) {
                for (int column : row.from()) {
                    String name = columns.get(column).name();
                    allEmpty.remove(name);
                    for (String broken : new String[] {"zz!bad", "-5", "NaN", "99999999999999999999", null}) {
                        Map<String, String> mutated = new HashMap<>(golden.columns());
                        if (broken == null) {
                            mutated.remove(name);
                        } else {
                            mutated.put(name, broken);
                        }
                        cases++;
                        failures.addAll(compareExpanded(module, mutated, golden.partial(), null,
                                moduleKey + "/" + name + "=" + broken));
                    }
                }
            }
            cases++;
            failures.addAll(compareExpanded(module, allEmpty, golden.partial(), null, moduleKey + "/값 칸 전부 빔"));
        }
        assertEquals(18, modules, "펼치기 모듈 수 (A11 6 + A18 12)");
        assertTrue(cases > 300, "변형 사례가 너무 적다: " + cases);
        assertTrue(failures.isEmpty(), String.join("\n", failures));
    }

    /** 기준 구현과 표 실행을 비교한다. {@code committed}가 있으면 골든 파일과도 비교한다. */
    private List<String> compareExpanded(Registry.ResolvedModule module, Map<String, String> columns, boolean partial,
                                         JsonNode committed, String label) {
        List<String> failures = new ArrayList<>();
        ReferenceParser.Outcome outcome = ReferenceParser.Outcome.parsed(module, columns, partial, columns.size(), 0);
        JsonNode expected = mapper.expand(outcome);
        // JsonNode.equals는 수 노드 종류(int·long)까지 본다. 파일로 읽은 것과 만든 것은 글자로 비교한다.
        if (committed != null && !Content.toJsonText(committed).equals(Content.toJsonText(expected))) {
            failures.add(label + ": 골든 expanded.json이 기준 구현과 다르다");
        }
        String[] values = new String[module.columns().size()];
        for (int i = 0; i < values.length; i++) {
            values[i] = columns.get(module.columns().get(i).source().uniqueName());
        }
        List<TableMapper.Expanded> actual = TableMapper.expand(module.moduleId(), values, partial);
        JsonNode records = expected.path("records");
        if (records.size() != actual.size()) {
            failures.add(label + ": 레코드 " + actual.size() + "개, 기준 " + records.size() + "개");
            return failures;
        }
        for (int k = 0; k < actual.size(); k++) {
            JsonNode want = records.get(k);
            TableMapper.Expanded got = actual.get(k);
            JsonNode header = want.path("journal_header");
            if (!fieldsOf(want).equals(got.fields())
                    || !flagsOf(header.path("flags")).equals(got.flags())
                    || header.path("expand_index").asInt() != got.expandIndex()
                    || header.path("expand_count").asInt() != got.expandCount()
                    || want.path("has_raw").asBoolean() != got.hasRaw()) {
                failures.add(label + "[" + k + "]: 기준 구현과 다르다\n  기대 " + fieldsOf(want) + " " + header
                        + "\n  실제 " + got);
            }
        }
        return failures;
    }

    @Test
    @DisplayName("SourceLogID·LEEF 헤더 칸 번호·장비 종류 표가 콘텐츠와 맞다")
    void lookupTablesMatchContent() {
        for (Registry.ResolvedModule module : registry.resolvedModules()) {
            Modules.Module generated = Modules.byId(module.moduleId()).orElseThrow();
            assertEquals(module.sourceModule().logId(), generated.sourceLogId(), module.moduleKey());
            assertEquals(module.moduleId(),
                    Modules.moduleIdBySourceLogId(module.sourceModule().logId()).orElseThrow(), module.moduleKey());
        }
        assertEquals(1000004, Modules.moduleIdBySourceLogId("event").orElseThrow());
        assertTrue(Modules.moduleIdBySourceLogId("no-such").isEmpty());

        for (DeviceTypes.DeviceType deviceType : registry.deviceTypes().all()) {
            assertEquals(deviceType.code(), Modules.deviceTypeCode(deviceType.name()).orElseThrow());
        }
        for (Parsers.Parser generated : Parsers.PARSERS) {
            for (String name : generated.deviceTypes()) {
                assertTrue(Modules.deviceTypeCode(name).isPresent(), "장비 종류 코드가 없다: " + name);
            }
            if (generated.body() == Parsers.BodyKind.LEEF) {
                assertEquals(Parsers.ModuleSource.HEADER, generated.moduleSource());
                assertTrue(generated.header().contains(generated.moduleName()), generated.id());
                assertEquals("delimiter", generated.header().get(generated.pairSepHeader()));
            } else if (generated.moduleSource() == Parsers.ModuleSource.CONST) {
                // A23: 로그가 하나뿐인 delimited 정의(mds-csv-v3)는 로그 종류를 줄에서 읽지 않는다.
                assertEquals(-1, generated.moduleColumn(), generated.id());
                assertEquals(-1, generated.pairSepHeader());
            } else {
                assertEquals(Parsers.ModuleSource.COLUMN, generated.moduleSource());
                assertTrue(generated.moduleColumn() >= 0, generated.id());
                assertEquals(-1, generated.pairSepHeader());
            }
        }
    }

    private void compare(Registry.ResolvedModule module, Map<String, String> columns, boolean partial,
                         String label, List<String> failures) {
        ReferenceParser.Outcome outcome = ReferenceParser.Outcome.parsed(module, columns, partial, columns.size(), 0);
        JsonNode expected = mapper.map(outcome);
        String[] values = new String[module.columns().size()];
        for (int i = 0; i < values.length; i++) {
            values[i] = columns.get(module.columns().get(i).source().uniqueName());
        }
        TableMapper.Result actual = TableMapper.map(module.moduleId(), values, partial);
        if (!fieldsOf(expected).equals(actual.fields())
                || expected.path("journal_header").path("event_time_us").asLong() != actual.eventTimeUs()
                || !flagsOf(expected.path("journal_header").path("flags")).equals(actual.flags())) {
            failures.add(label + ": 기준 구현과 다르다\n  기대 " + fieldsOf(expected) + "\n  실제 " + actual.fields());
        }
    }

    /** 이름 → 값 지도를 칸 번호 배열로 바꾼다. 파서가 칸 번호로 값을 내는 것을 흉내 낸다. */
    private static String[] valuesFromNames(int moduleId, JsonNode parsedColumns) {
        List<Parsers.Column> columns = Parsers.columnsOf(moduleId);
        String[] values = new String[columns.size()];
        for (int i = 0; i < columns.size(); i++) {
            JsonNode value = parsedColumns.get(columns.get(i).name());
            values[i] = value == null ? null : value.asText();
        }
        return values;
    }

    private static Map<Integer, String> fieldsOf(JsonNode root) {
        Map<Integer, String> fields = new TreeMap<>();
        for (JsonNode field : root.path("fields")) {
            JsonNode value = field.has("value_us") ? field.get("value_us") : field.get("value");
            fields.put(field.path("field_id").asInt(), value.toString());
        }
        return fields;
    }

    private static boolean anyRawField(JsonNode root) {
        for (JsonNode field : root.path("fields")) {
            if ("device_raw".equals(field.path("layer").asText())) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> flagsOf(JsonNode flags) {
        Set<String> set = new TreeSet<>();
        flags.forEach(f -> set.add(f.asText()));
        return set;
    }
}
