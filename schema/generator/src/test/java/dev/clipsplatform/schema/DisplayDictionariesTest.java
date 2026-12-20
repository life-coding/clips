package dev.clipsplatform.schema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 표시용 사전 생성물(gen/json/dictionaries.json)과 field-index.json의 A3 추가분이 spec 모양을 따르는지 본다.
 *
 * <p>spec/openapi/data-query.yaml의 {@code Dictionary}·{@code DictionarySummary}를 YAML에서 직접 읽어
 * 검사한다({@link OpenApiSchemaCheck}). spec은 읽기만 한다.
 */
class DisplayDictionariesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static JsonNode generated() {
        Registry registry = TestSchema.registry();
        return DisplayDictionaries.build(registry).toJson(registry.schemaVersion());
    }

    private static OpenApiSchemaCheck spec() {
        return new OpenApiSchemaCheck(TestSchema.specDir().resolve("openapi"));
    }

    @Test
    @DisplayName("생성한 사전 하나하나가 spec Dictionary를 통과하고, 목록 요약도 DictionarySummary를 통과한다")
    void dictionariesMatchSpec() {
        OpenApiSchemaCheck spec = spec();
        JsonNode dictionaries = generated().get("dictionaries");
        assertEquals(List.of("device_type", "module_id", "severity", "proto",
                        "class_uid", "category_uid", "type_uid", "status_id", "action_id", "disposition_id",
                        "action", "category", "src_country", "dst_country"),
                names(dictionaries), "S1 예시의 사전 4개 + OCSF 라벨 사전 6개(A6) + 운영자 말 사전 4개(A18)");
        for (JsonNode dictionary : dictionaries) {
            Object value = MAPPER.convertValue(dictionary, Object.class);
            List<String> violations = spec.check(value, "data-query.yaml", "Dictionary");
            assertTrue(violations.isEmpty(), dictionary.get("name") + ": " + violations);

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("name", dictionary.get("name").asText());
            summary.put("version", dictionary.get("version").asInt());
            summary.put("key_type", dictionary.get("key_type").asText());
            summary.put("entry_count", dictionary.get("entries").size());
            summary.put("description", dictionary.get("description").asText());
            assertTrue(spec.check(summary, "data-query.yaml", "DictionarySummary").isEmpty());
        }
    }

    @Test
    @DisplayName("운영자 말 사전(A18): 문자열 코드, 한국어 표시 이름, action·category는 필드의 값 집합을 빠짐없이 덮는다")
    void operatorLabelDictionaries() {
        Map<String, JsonNode> byName = new LinkedHashMap<>();
        generated().get("dictionaries").forEach(d -> byName.put(d.get("name").asText(), d));
        Map<String, String> action = displayNames(byName.get("action"));
        assertEquals("허용", action.get("allow"));
        assertEquals("차단", action.get("deny"));
        assertEquals(TestSchema.registry().commonField("action").orElseThrow().enumValues().size(), action.size());
        Map<String, String> category = displayNames(byName.get("category"));
        assertEquals("트래픽", category.get("traffic"));
        assertEquals(TestSchema.registry().model().categories().size(), category.size());
        Map<String, String> src = displayNames(byName.get("src_country"));
        assertEquals("대한민국", src.get("KR"));
        assertEquals(src, displayNames(byName.get("dst_country")), "출발지·목적지 국가 사전은 같은 원천이다");
        src.keySet().forEach(code -> assertTrue(code.matches("[A-Z]{2}"), "ISO 3166-1 alpha-2: " + code));
        for (String name : List.of("action", "category", "src_country")) {
            assertEquals("string", byName.get(name).get("key_type").asText(), name);
        }
    }

    @Test
    @DisplayName("label_map 검사가 빠진 값·없는 값·빈 표시 이름·enum 없는 필드를 거절한다")
    void labelMapRejects() throws Exception {
        Registry registry = TestSchema.registry();
        JsonNode full = MAPPER.readTree("{\"allow\":\"a\",\"deny\":\"b\",\"detect\":\"c\",\"quarantine\":\"d\","
                + "\"reset\":\"e\",\"rate_limit\":\"f\",\"redirect\":\"g\",\"unknown\":\"h\"}");
        DisplayDictionaries.checkCoverage(registry, "action", DisplayDictionaries.labelMapEntries(full, "t"), "t");
        JsonNode missing = MAPPER.readTree("{\"allow\":\"a\"}");
        assertThrows(IllegalStateException.class, () -> DisplayDictionaries.checkCoverage(registry, "action",
                DisplayDictionaries.labelMapEntries(missing, "t"), "t"), "빠진 값");
        JsonNode extra = ((com.fasterxml.jackson.databind.node.ObjectNode) full.deepCopy()).put("block", "x");
        assertThrows(IllegalStateException.class, () -> DisplayDictionaries.checkCoverage(registry, "action",
                DisplayDictionaries.labelMapEntries(extra, "t"), "t"), "없는 값");
        assertThrows(IllegalStateException.class, () -> DisplayDictionaries.labelMapEntries(
                MAPPER.readTree("{\"allow\":\" \"}"), "t"), "빈 표시 이름");
        assertThrows(IllegalStateException.class, () -> DisplayDictionaries.checkCoverage(registry, "src_ip",
                DisplayDictionaries.labelMapEntries(full, "t"), "t"), "enum 없는 필드");
    }

    private static Map<String, String> displayNames(JsonNode dictionary) {
        Map<String, String> out = new LinkedHashMap<>();
        dictionary.get("entries").forEach(e -> out.put(e.get("code").asText(), e.get("display_name").asText()));
        return out;
    }

    @Test
    @DisplayName("검사기가 spec 위반을 실제로 잡는다 (비어 있는 검사가 아니다)")
    void checkerCatchesViolations() {
        OpenApiSchemaCheck spec = spec();
        Map<String, Object> missingLabel = new LinkedHashMap<>(Map.of("name", "x", "version", 1, "key_type", "int64",
                "entries", List.of(Map.of("code", 1))));
        assertFalse(spec.check(missingLabel, "data-query.yaml", "Dictionary").isEmpty(), "label 없는 항목");

        Map<String, Object> extraKey = new LinkedHashMap<>(missingLabel);
        extraKey.put("entries", List.of(Map.of("code", 1, "label", "a", "tables", "x")));
        assertFalse(spec.check(extraKey, "data-query.yaml", "Dictionary").isEmpty(), "spec에 없는 키");

        Map<String, Object> badName = new LinkedHashMap<>(missingLabel);
        badName.put("name", "Bad-Name");
        badName.put("entries", List.of());
        assertFalse(spec.check(badName, "data-query.yaml", "Dictionary").isEmpty(), "이름 패턴");

        Map<String, Object> badKeyType = new LinkedHashMap<>(badName);
        badKeyType.put("name", "ok");
        badKeyType.put("key_type", "int32");
        assertFalse(spec.check(badKeyType, "data-query.yaml", "Dictionary").isEmpty(), "key_type 열거");
    }

    @Test
    @DisplayName("항목 순서는 sort_order가 있으면 그것, 없으면 code 오름차순이고 code는 유일하다")
    void entriesAreOrderedAndUnique() {
        for (JsonNode dictionary : generated().get("dictionaries")) {
            List<Long> keys = new ArrayList<>();
            Set<String> codes = new TreeSet<>();
            boolean bySortOrder = dictionary.get("entries").get(0).has("sort_order");
            for (JsonNode entry : dictionary.get("entries")) {
                assertEquals(bySortOrder, entry.has("sort_order"), "한 사전 안에서 sort_order를 섞지 않는다");
                keys.add(bySortOrder ? entry.get("sort_order").asLong() : entry.get("code").asLong());
                assertTrue(codes.add(entry.get("code").asText()), "code가 겹친다: " + entry);
            }
            List<Long> sorted = new ArrayList<>(keys);
            sorted.sort(null);
            assertEquals(sorted, keys, dictionary.get("name") + "의 항목 순서");
        }
    }

    @Test
    @DisplayName("device_type에 sort_order가 있고(G6), module_id는 원천 모듈 전부에 카테고리·장비 유형·원래 키를 단다")
    void deviceTypeAndModuleIdContent() {
        JsonNode dictionaries = generated().get("dictionaries");
        JsonNode deviceType = dictionaries.get(0);
        assertEquals(6, deviceType.get("entries").size(), "A8: 장비 유형 6개(폐기 코드 2·3·6은 사전 항목이 아니다)");
        deviceType.get("entries").forEach(e -> assertTrue(e.get("sort_order").isInt(), "sort_order: " + e));

        Registry registry = TestSchema.registry();
        JsonNode moduleId = dictionaries.get(1);
        assertEquals(registry.source().modules().size(), moduleId.get("entries").size(), "원천 모듈 전부");
        Set<Integer> deviceCodes = new TreeSet<>();
        deviceType.get("entries").forEach(e -> deviceCodes.add(e.get("code").asInt()));
        Map<String, JsonNode> byLabel = new LinkedHashMap<>();
        for (JsonNode entry : moduleId.get("entries")) {
            byLabel.put(entry.get("label").asText(), entry);
            assertFalse(entry.get("device_types").isEmpty(), "장비 유형이 없는 모듈: " + entry);
            entry.get("device_types").forEach(code -> assertTrue(deviceCodes.contains(code.asInt()),
                    "device_type 사전에 없는 코드: " + entry));
            assertTrue(entry.has("category"), "category는 null이라도 적는다: " + entry);
        }
        // PoC 모듈은 카테고리가 있고, 나머지는 null이다(spec DictionaryEntry.category).
        registry.model().moduleCategories().forEach((module, category) ->
                assertEquals(category, byLabel.get(module).get("category").asText(), module));
        long withCategory = byLabel.values().stream().filter(e -> !e.get("category").isNull()).count();
        assertEquals(registry.model().moduleCategories().size(), withCategory);

        // spec 예시와 같은 값 (data-query.yaml getDictionary 예시 module_id)
        JsonNode trafficAllow = byLabel.get("traffic_allow");
        assertEquals(2101, trafficAllow.get("code").asInt());
        assertEquals("[1]", trafficAllow.get("device_types").toString());
        assertEquals("2101", trafficAllow.get("source_key").asText());
        assertEquals("vm_callback", byLabel.get("vmCallback").get("source_key").asText());
    }

    @Test
    @DisplayName("field-index의 label_dictionary는 모두 생성한 사전을 가리키고, 코드값 공통 필드 4개 + OCSF 분류 필드 6개에 달려 있다")
    void labelDictionariesResolve() {
        List<String> names = names(generated().get("dictionaries"));
        Map<String, String> labelled = new LinkedHashMap<>();
        for (FieldIndex.Entry entry : FieldIndex.build(TestSchema.registry()).entries().values()) {
            if (!entry.labelDictionary().isEmpty()) {
                assertTrue(names.contains(entry.labelDictionary()), entry.name() + " → " + entry.labelDictionary());
                labelled.put(entry.name(), entry.labelDictionary());
            }
        }
        // activity_id는 값의 뜻이 클래스마다 달라 사전을 달지 않는다 — 라벨은 type_uid 사전으로 본다(A6).
        assertEquals(Map.of("device_type", "device_type", "module_id", "module_id", "severity", "severity",
                "proto", "proto", "class_uid", "class_uid", "category_uid", "category_uid", "type_uid", "type_uid",
                "status_id", "status_id", "action_id", "action_id", "disposition_id", "disposition_id"), labelled);
    }

    @Test
    @DisplayName("field-index의 공통·카테고리·장비 고유 이름에는 description이 있고, 별칭에는 없다")
    void fieldDescriptions() {
        for (FieldIndex.Entry entry : FieldIndex.build(TestSchema.registry()).entries().values()) {
            if (entry.kind() == FieldIndex.Kind.ALIAS) {
                assertTrue(entry.description().isEmpty() && entry.labelDictionary().isEmpty(), entry.name());
            } else {
                assertFalse(entry.description().isEmpty(), "설명이 없다: " + entry.name());
                assertEquals(entry.description().strip(), entry.description(), "앞뒤 공백: " + entry.name());
            }
        }
    }

    @Test
    @DisplayName("생성물의 설명·표시 이름에 허용 밖의 주소·도메인·메일이 없다 (A2 규칙)")
    void generatedTextUsesDocumentationAddressesOnly() {
        List<String> violations = new ArrayList<>();
        int checked = 0;
        for (FieldIndex.Entry entry : FieldIndex.build(TestSchema.registry()).entries().values()) {
            SourceAddressTest.checkValue("field-index/" + entry.name(), entry.name(), entry.description(), violations);
            checked++;
        }
        for (JsonNode dictionary : generated().get("dictionaries")) {
            for (JsonNode entry : dictionary.get("entries")) {
                for (String key : List.of("label", "display_name", "source_key")) {
                    if (entry.hasNonNull(key)) {
                        SourceAddressTest.checkValue("dictionaries/" + dictionary.get("name").asText(), key,
                                entry.get(key).asText(), violations);
                        checked++;
                    }
                }
            }
        }
        assertTrue(checked > 500, "검사한 문자열이 너무 적다: " + checked);
        assertTrue(violations.isEmpty(), "원천을 A2 규칙대로 고친다 (schema/README.md §3): " + violations);
    }

    private static List<String> names(JsonNode dictionaries) {
        List<String> names = new ArrayList<>();
        dictionaries.forEach(d -> names.add(d.get("name").asText()));
        return names;
    }
}
