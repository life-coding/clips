package dev.clipsplatform.data.query.catalog;

// 프리셋 고르는 규칙(spec/openapi/data-query.yaml GET /api/v1/logs/presets)을 작은 콘텐츠로 검증하고,
// 실제 생성물로는 사전에 있는 모든 범위 값이 프리셋으로 풀리는지 본다.
//
// 작은 콘텐츠의 이름(DEV_A, mod_a, cat_x …)은 가짜다. 규칙을 보는 테스트가 실제 스키마 내용에 묶이지 않게 한다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.FieldScopeException;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class SearchPresetsTest {

    private static final String INDEX = """
            {"version":1,"schema_version":3,"names":[
              {"name":"action","kind":"common","types":["string"],"collation":"ci"},
              {"name":"event_time","kind":"common","types":["timestamp"],"collation":"n/a"},
              {"name":"src_ip","kind":"common","types":["ip"],"collation":"n/a"},
              {"name":"policy","kind":"category","types":["string"],"categories":["cat_x"],"collation":"ci"},
              {"name":"signature","kind":"category","types":["string"],"categories":["cat_y"],"collation":"ci"},
              {"name":"only_a","kind":"device","types":["string"],"modules":["mod_a"],"collation":"ci"},
              {"name":"sip","kind":"alias","alias_of":"src_ip","types":["ip"],"collation":"n/a"}
            ]}""";

    private static final String DEVICE_TYPE_SOURCE = """
            {"version":1,"device_types":[{"code":1,"name":"DEV_A"},{"code":2,"name":"DEV_B"},{"code":3,"name":"DEV_C"}]}""";

    private static final String MODULE_ID_SOURCE = """
            {"version":1,"modules":[{"module_id":10},{"module_id":20},{"module_id":30}]}""";

    /** 모듈 30은 카테고리가 없다(null). */
    static final String DICTIONARIES = """
            {"version":1,"schema_version":3,"dictionaries":[
              {"name":"device_type","version":2,"key_type":"int64","description":"장비",
               "entries":[{"code":1,"label":"DEV_A","sort_order":10},{"code":2,"label":"DEV_B","sort_order":20},
                          {"code":3,"label":"DEV_C","sort_order":30}]},
              {"name":"module_id","version":1,"key_type":"int64","description":"모듈",
               "entries":[{"code":10,"label":"mod_a","category":"cat_x","device_types":[1],"source_key":"10"},
                          {"code":20,"label":"mod_b","category":"cat_y","device_types":[1,2],"source_key":"20"},
                          {"code":30,"label":"mod_c","category":null,"device_types":[3],"source_key":"m30"}]},
              {"name":"level","version":4,"key_type":"string","entries":[{"code":"hi","label":"high"}]}
            ]}""";

    /**
     * 항목마다 정의한 단계가 다르게 짰다.
     * <ul>
     *   <li>공통: 셋 다</li>
     *   <li>cat_x: 컬럼·분할 / cat_y: 분할을 null로(분할하지 않음)</li>
     *   <li>장비 1: 자주 쓰는 필드·분할</li>
     *   <li>모듈 10: 자주 쓰는 필드 / 모듈 20: 컬럼</li>
     * </ul>
     */
    static final String PRESETS = """
            {"version":5,"schema_version":3,
             "common":{"default_columns":["event_time","action"],"popular_fields":["action"],
                       "histogram_split":null},
             "categories":{
               "cat_x":{"default_columns":["event_time","policy"],"histogram_split":"action"},
               "cat_y":{"histogram_split":null}},
             "device_types":{"1":{"popular_fields":["src_ip","only_a"],"histogram_split":"src_ip"}},
             "modules":{"10":{"popular_fields":["only_a","policy"]},
                        "20":{"default_columns":["event_time","signature"]}}}""";

    static DisplayDictionaries dictionaries() {
        return DisplayDictionaries.of(DICTIONARIES);
    }

    static FieldRegistry fields() {
        return SchemaFieldRegistry.of(INDEX, DEVICE_TYPE_SOURCE, MODULE_ID_SOURCE,
                List.of(new SchemaFieldRegistry.MappedModule(10, "mod_a", "cat_x", List.of("DEV_A"))),
                name -> Optional.empty());
    }

    private static SearchPresets presets() {
        return SearchPresets.of(PRESETS, dictionaries(), fields());
    }

    private static SelectedPreset select(String category, Long deviceType, Long moduleId) throws FieldScopeException {
        return presets().select(Optional.ofNullable(category), Optional.ofNullable(deviceType),
                Optional.ofNullable(moduleId));
    }

    private static SelectedPreset.Sources sources(PresetLevel columns, PresetLevel popular, PresetLevel histogram) {
        return new SelectedPreset.Sources(columns, popular, histogram);
    }

    @Nested
    @DisplayName("고르는 규칙")
    class Selection {

        @Test
        @DisplayName("범위가 없으면 공통 프리셋이다")
        void commonOnly() throws Exception {
            SelectedPreset preset = select(null, null, null);
            assertEquals(List.of("event_time", "action"), preset.defaultColumns());
            assertEquals(List.of("action"), preset.popularFields());
            assertTrue(preset.histogramSplit().isEmpty());
            assertEquals(sources(PresetLevel.COMMON, PresetLevel.COMMON, PresetLevel.COMMON), preset.sources());
            assertEquals(Optional.empty(), preset.category());
            assertEquals(3, preset.schemaVersion());
        }

        @Test
        @DisplayName("카테고리만: 정의한 항목은 카테고리, 나머지는 공통")
        void categoryOnly() throws Exception {
            SelectedPreset preset = select("cat_x", null, null);
            assertEquals(List.of("event_time", "policy"), preset.defaultColumns());
            assertEquals(List.of("action"), preset.popularFields());
            assertEquals(Optional.of("action"), preset.histogramSplit());
            assertEquals(sources(PresetLevel.CATEGORY, PresetLevel.COMMON, PresetLevel.CATEGORY), preset.sources());
        }

        @Test
        @DisplayName("장비 유형만: 정의한 항목은 장비 유형, 나머지는 공통")
        void deviceTypeOnly() throws Exception {
            SelectedPreset preset = select(null, 1L, null);
            assertEquals(List.of("event_time", "action"), preset.defaultColumns());
            assertEquals(List.of("src_ip", "only_a"), preset.popularFields());
            assertEquals(Optional.of("src_ip"), preset.histogramSplit());
            assertEquals(sources(PresetLevel.COMMON, PresetLevel.DEVICE_TYPE, PresetLevel.DEVICE_TYPE),
                    preset.sources());
            assertEquals(Optional.of(1L), preset.deviceType());
        }

        @Test
        @DisplayName("모듈만: 카테고리를 모듈의 카테고리로 채우고, 항목별로 모듈 → 카테고리 → 공통에서 온다")
        void moduleOnly() throws Exception {
            SelectedPreset preset = select(null, null, 10L);
            assertEquals(Optional.of("cat_x"), preset.category(), "모듈의 카테고리로 채워야 한다");
            assertEquals(Optional.of(10L), preset.moduleId());
            assertEquals(List.of("only_a", "policy"), preset.popularFields());
            assertEquals(List.of("event_time", "policy"), preset.defaultColumns());
            assertEquals(Optional.of("action"), preset.histogramSplit());
            assertEquals(sources(PresetLevel.CATEGORY, PresetLevel.MODULE_ID, PresetLevel.CATEGORY), preset.sources());
        }

        @Test
        @DisplayName("셋 다: 모듈 → 카테고리 → 장비 유형 → 공통 순으로 항목마다 고른다")
        void allThree() throws Exception {
            SelectedPreset preset = select("cat_y", 1L, 20L);
            // 컬럼은 모듈 20, 분할은 cat_y가 null로 정의(장비 1의 src_ip보다 앞선다), 자주 쓰는 필드는 장비 1.
            assertEquals(List.of("event_time", "signature"), preset.defaultColumns());
            assertTrue(preset.histogramSplit().isEmpty(), "null로 적은 분할은 '분할하지 않음'을 정의한 것이다");
            assertEquals(List.of("src_ip", "only_a"), preset.popularFields());
            assertEquals(sources(PresetLevel.MODULE_ID, PresetLevel.DEVICE_TYPE, PresetLevel.CATEGORY),
                    preset.sources());
        }

        @Test
        @DisplayName("항목마다 출처가 갈린다: 모듈·채운 카테고리·공통")
        void sourcesSplitPerItem() throws Exception {
            // 모듈 20(컬럼) → 채운 카테고리 cat_y(분할 null) → 장비 2(프리셋 없음) → 공통(자주 쓰는).
            SelectedPreset preset = select(null, 2L, 20L);
            assertEquals(sources(PresetLevel.MODULE_ID, PresetLevel.COMMON, PresetLevel.CATEGORY), preset.sources());
            assertEquals(Optional.of("cat_y"), preset.category());
            assertEquals(List.of("event_time", "signature"), preset.defaultColumns());
            assertEquals(List.of("action"), preset.popularFields());
        }

        @Test
        @DisplayName("요청에 준 카테고리가 모듈의 카테고리보다 앞선다")
        void explicitCategoryWins() throws Exception {
            SelectedPreset preset = select("cat_x", null, 20L);
            assertEquals(Optional.of("cat_x"), preset.category());
            assertEquals(PresetLevel.CATEGORY, preset.sources().histogramSplit());
            assertEquals(Optional.of("action"), preset.histogramSplit());
        }

        @Test
        @DisplayName("사전에 있지만 프리셋이 없는 값은 다음 단계로 넘어간다")
        void knownWithoutPreset() throws Exception {
            SelectedPreset preset = select(null, 3L, 30L);
            assertEquals(Optional.empty(), preset.category(), "카테고리가 없는 모듈이다");
            assertEquals(sources(PresetLevel.COMMON, PresetLevel.COMMON, PresetLevel.COMMON), preset.sources());
            assertEquals(Optional.of(30L), preset.moduleId());
            assertEquals(Optional.of(3L), preset.deviceType());
        }
    }

    @Nested
    @DisplayName("값 검증")
    class Validation {

        @Test
        @DisplayName("사전에 없는 범위 값은 UNKNOWN_CODE로 거절한다")
        void unknownValues() {
            assertUnknown("category", () -> select("cat_z", null, null));
            assertUnknown("device_type", () -> select(null, 99L, null));
            assertUnknown("module_id", () -> select(null, null, 99L));
        }

        private void assertUnknown(String parameter, org.junit.jupiter.api.function.Executable call) {
            FieldScopeException e = assertThrows(FieldScopeException.class, call);
            assertEquals(parameter, e.parameter());
            assertEquals(FieldScopeException.Reason.UNKNOWN_CODE, e.reason());
        }

        @Test
        @DisplayName("레지스트리에 없거나 별칭인 필드는 빼고, 분할이면 분할하지 않음이 된다")
        void dropsUnknownFields() throws Exception {
            String presets = PRESETS
                    .replace("\"default_columns\":[\"event_time\",\"policy\"]",
                            "\"default_columns\":[\"event_time\",\"gone\",\"sip\",\"policy\"]")
                    .replace("\"histogram_split\":\"action\"", "\"histogram_split\":\"gone\"");
            SelectedPreset preset = SearchPresets.of(presets, dictionaries(), fields())
                    .select(Optional.of("cat_x"), Optional.empty(), Optional.empty());
            assertEquals(List.of("event_time", "policy"), preset.defaultColumns());
            assertTrue(preset.histogramSplit().isEmpty());
            assertEquals(PresetLevel.CATEGORY, preset.sources().histogramSplit());
        }

        @Test
        @DisplayName("공통 프리셋이 항목을 빠뜨리거나, 범위 키가 사전에 없거나, 모르는 항목이면 만들 때 실패한다")
        void rejectsBrokenContent() {
            assertBroken(PRESETS.replaceFirst(",\\s*\"histogram_split\":null},", "},"));
            assertBroken(PRESETS.replace("\"device_types\":{\"1\"", "\"device_types\":{\"7\""));
            assertBroken(PRESETS.replace("\"modules\":{\"10\"", "\"modules\":{\"x10\""));
            assertBroken(PRESETS.replace("\"cat_y\":{\"histogram_split\":null}", "\"cat_y\":{\"columns\":[]}"));
            assertBroken(PRESETS.replace("\"cat_y\":{\"histogram_split\":null}", "\"cat_y\":{\"histogram_split\":1}"));
        }

        private void assertBroken(String presets) {
            assertNotEquals(PRESETS, presets, "치환이 일어나지 않았다 — 테스트가 낡았다");
            assertThrows(IllegalStateException.class, () -> SearchPresets.of(presets, dictionaries(), fields()));
        }
    }

    @Nested
    @DisplayName("버전 태그")
    class Tags {

        @Test
        @DisplayName("같은 범위는 같은 태그, 범위·콘텐츠 버전·스키마 버전이 다르면 다른 태그")
        void tags() throws Exception {
            String base = select(null, null, 10L).tag();
            assertEquals(base, select("cat_x", null, 10L).tag(), "채운 카테고리와 준 카테고리가 같으면 같은 범위다");
            assertNotEquals(base, select(null, null, 20L).tag());
            assertNotEquals(base, select(null, 1L, 10L).tag());
            assertNotEquals(base, SearchPresets.of(PRESETS.replace("\"version\":5", "\"version\":6"), dictionaries(),
                    fields()).select(Optional.empty(), Optional.empty(), Optional.of(10L)).tag());
            assertNotEquals(base, SearchPresets.of(PRESETS.replace("\"schema_version\":3", "\"schema_version\":4"),
                    dictionaries(), fields()).select(Optional.empty(), Optional.empty(), Optional.of(10L)).tag());
        }
    }

    @Nested
    @DisplayName("실제 생성물(:schema:model)")
    class Generated {

        private final DisplayDictionaries dictionaries = DisplayDictionaries.load();
        private final SearchPresets presets = SearchPresets.load(dictionaries, SchemaFieldRegistry.load());

        @Test
        @DisplayName("사전의 모든 모듈·장비 유형과 모듈의 카테고리가 프리셋으로 풀린다")
        void everyDictionaryValueResolves() throws Exception {
            for (Json item : dictionaries.find("module_id").orElseThrow().entries().items()) {
                long code = ((dev.clipsplatform.data.query.json.JsonNumber) ((JsonObject) item).find("code")
                        .orElseThrow()).longValue();
                SelectedPreset preset = presets.select(Optional.empty(), Optional.empty(), Optional.of(code));
                preset.category().ifPresent(category -> {
                    try {
                        presets.select(Optional.of(category), Optional.empty(), Optional.empty());
                    } catch (FieldScopeException e) {
                        throw new AssertionError(category, e);
                    }
                });
            }
            for (Json item : dictionaries.find("device_type").orElseThrow().entries().items()) {
                long code = ((dev.clipsplatform.data.query.json.JsonNumber) ((JsonObject) item).find("code")
                        .orElseThrow()).longValue();
                presets.select(Optional.empty(), Optional.of(code), Optional.empty());
            }
        }

        @Test
        @DisplayName("공통 프리셋의 필드가 하나도 빠지지 않는다 (콘텐츠와 레지스트리가 맞는다)")
        void commonPresetIntact() throws Exception {
            SelectedPreset preset = presets.select(Optional.empty(), Optional.empty(), Optional.empty());
            assertTrue(!preset.defaultColumns().isEmpty() && !preset.popularFields().isEmpty());
            FieldRegistry registry = SchemaFieldRegistry.load();
            for (String name : preset.defaultColumns()) {
                assertTrue(registry.find(name).isPresent(), name);
            }
        }
    }
}
