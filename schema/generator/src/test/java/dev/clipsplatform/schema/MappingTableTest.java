package dev.clipsplatform.schema;

import com.fasterxml.jackson.databind.JsonNode;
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
 * 골든 7개 모듈 전부를 재현하고, 실패 경로(keep_raw)에서도 {@link ReferenceMapper}와 같은 결과를 내야 한다.
 */
class MappingTableTest {

    private final Registry registry = TestSchema.registry();
    private final SampleBuilder samples = new SampleBuilder(registry);
    private final ReferenceParser parser = new ReferenceParser(registry);
    private final ReferenceMapper mapper = new ReferenceMapper(registry);

    @Test
    @DisplayName("표 기반 실행이 골든 7개 모듈 전부의 기대값과 일치한다")
    void tableReproducesEveryGolden() {
        assertEquals(7, registry.pocModules().size());
        List<String> failures = new ArrayList<>();
        for (String moduleKey : registry.pocModules()) {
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
