package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 검색 프리셋 검증 (작업 A3 산출물 1). 프리셋의 모든 필드 이름이 그 범위에서 실제로 쓸 수 있는
 * 이름(field-index.json)인지, 범위 키가 사전에 있는지 본다. 그리고 고르는 규칙대로 합친 결과가
 * spec SearchPreset을 통과하는지 본다.
 */
class SearchPresetsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String COMMON = """
            "common": { "default_columns": ["event_time", "src_ip"], "popular_fields": ["src_ip"], "histogram_split": null }
            """;

    private static SearchPresets build(String extra) {
        String json = "{ \"version\": 1, " + COMMON + (extra.isEmpty() ? "" : ", " + extra) + " }";
        try {
            return SearchPresets.build(MAPPER.readTree(json), "test", TestSchema.registry(), index());
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("테스트 JSON이 깨졌다: " + json, e);
        }
    }

    private static FieldIndex index() {
        return FieldIndex.build(TestSchema.registry());
    }

    private static String rejected(String extra) {
        return assertThrows(IllegalStateException.class, () -> build(extra)).getMessage();
    }

    private static JsonNode committedContent() {
        return Content.read(TestSchema.schemaDir().resolve(Generator.PRESETS_SOURCE));
    }

    private static JsonNode generated() {
        return SearchPresets.build(committedContent(), "presets", TestSchema.registry(), index()).toJson();
    }

    @Test
    @DisplayName("커밋된 프리셋이 검증을 통과하고, 설계 문서의 기본값을 담는다")
    void committedPresetsAreValid() {
        JsonNode out = generated();
        assertEquals("action", out.at("/categories/traffic/histogram_split").asText(), "docs/ui/search.md §3.6");
        assertEquals("severity", out.at("/categories/threat/histogram_split").asText(), "docs/ui/search.md §3.6");
        // ddos는 attack_phase다. v0 ddos 모듈은 severity를 채우지 않아 severity로 가르면 분할이 빈다(A3 검토 결정).
        assertEquals("attack_phase", out.at("/categories/ddos/histogram_split").asText());
        assertTrue(out.at("/common/histogram_split").isNull(), "공통은 분할하지 않는다");
        for (String category : List.of("traffic", "threat", "ddos")) {
            assertTrue(out.at("/categories/" + category).isObject(), "PoC 카테고리 프리셋: " + category);
        }
        assertEquals("[\"event_time\",\"device_id\",\"src_ip\",\"dst_ip\",\"dst_port\",\"action\",\"policy\"]",
                out.at("/categories/traffic/default_columns").toString(), "docs/ui/search.md §3.7 traffic");
        assertEquals("[\"event_time\",\"device_id\",\"src_ip\",\"dst_ip\",\"dst_port\",\"signature\",\"severity\",\"action\"]",
                out.at("/categories/threat/default_columns").toString(), "spec 예시 threat-ips");
    }

    @Test
    @DisplayName("고르는 규칙대로 합친 프리셋이 spec SearchPreset을 통과한다")
    void resolvedPresetsMatchSpec() {
        OpenApiSchemaCheck spec = new OpenApiSchemaCheck(TestSchema.specDir().resolve("openapi"));
        JsonNode out = generated();
        List<String> scopes = new java.util.ArrayList<>(List.of("common"));
        out.get("categories").fieldNames().forEachRemaining(c -> scopes.add("categories/" + c));
        for (String scope : scopes) {
            Map<String, Object> preset = new LinkedHashMap<>();
            preset.put("schema_version", out.get("schema_version").asInt());
            Map<String, Object> scopeValue = new LinkedHashMap<>();
            scopeValue.put("category", scope.startsWith("categories/") ? scope.substring("categories/".length()) : null);
            scopeValue.put("device_type", null);
            scopeValue.put("module_id", null);
            preset.put("scope", scopeValue);
            Map<String, Object> sources = new LinkedHashMap<>();
            for (String item : List.of("default_columns", "popular_fields", "histogram_split")) {
                boolean fromCategory = !scope.equals("common") && out.at("/" + scope).has(item);
                JsonNode chosen = out.at("/" + (fromCategory ? scope : "common") + "/" + item);
                preset.put(item, MAPPER.convertValue(chosen, Object.class));
                sources.put(item, fromCategory ? "category" : "common");
            }
            preset.put("sources", sources);
            List<String> violations = spec.check(preset, "data-query.yaml", "SearchPreset");
            assertTrue(violations.isEmpty(), scope + ": " + violations);
        }
    }

    @Test
    @DisplayName("카테고리 프리셋에 다른 카테고리의 필드가 있으면 실패한다")
    void rejectsOtherCategoryField() {
        String message = rejected("\"categories\": { \"traffic\": { \"default_columns\": [\"event_time\", \"signature\"] } }");
        assertTrue(message.contains("signature") && message.contains("threat"), message);
        // 같은 이름이 제 카테고리에서는 통과한다.
        assertDoesNotThrow(() -> build("\"categories\": { \"threat\": { \"default_columns\": [\"signature\"] } }"));
    }

    @Test
    @DisplayName("모르는 범위 키(카테고리·장비 유형·모듈)는 실패한다")
    void rejectsUnknownScopeKeys() {
        assertTrue(rejected("\"categories\": { \"trafic\": { \"histogram_split\": \"action\" } }").contains("trafic"));
        assertTrue(rejected("\"device_types\": { \"XTX\": { \"histogram_split\": \"action\" } }").contains("XTX"));
        assertTrue(rejected("\"modules\": { \"no_such_module\": { \"histogram_split\": \"action\" } }")
                .contains("no_such_module"));
        // 장비 유형은 코드가 아니라 name으로 적는다.
        assertTrue(rejected("\"device_types\": { \"1\": { \"histogram_split\": \"action\" } }").contains("'1'"));
        assertTrue(rejected("\"scopes\": {}").contains("scopes"));
    }

    @Test
    @DisplayName("별칭·없는 이름·공통에서 카테고리 필드는 실패한다")
    void rejectsNamesOutsideScope() {
        String alias = assertThrows(IllegalStateException.class, () -> SearchPresets.build(MAPPER.readTree("""
                { "version": 1, "common": { "default_columns": ["sip"], "popular_fields": ["src_ip"], "histogram_split": null } }
                """), "test", TestSchema.registry(), index())).getMessage();
        assertTrue(alias.contains("별칭") && alias.contains("src_ip"), alias);
        assertTrue(rejected("\"categories\": { \"threat\": { \"popular_fields\": [\"no_such_field\"] } }")
                .contains("없는 이름"));
        assertThrows(IllegalStateException.class, () -> SearchPresets.build(MAPPER.readTree("""
                { "version": 1, "common": { "default_columns": ["policy"], "popular_fields": ["src_ip"], "histogram_split": null } }
                """), "test", TestSchema.registry(), index()));
    }

    @Test
    @DisplayName("모듈 프리셋은 그 모듈의 장비 고유 필드와 그 카테고리 필드를 쓸 수 있고, 다른 모듈 것은 못 쓴다")
    void moduleScope() {
        JsonNode out = build("\"modules\": { \"security_ips\": { \"popular_fields\": [\"ips_threat_id\", \"signature\", \"src_ip\"] } }")
                .toJson();
        // 생성물의 범위 키는 module_id 코드다.
        assertEquals("[\"ips_threat_id\",\"signature\",\"src_ip\"]", out.at("/modules/2201/popular_fields").toString());
        assertTrue(rejected("\"modules\": { \"security_ips\": { \"popular_fields\": [\"policy\"] } }").contains("traffic"));
        assertTrue(rejected("\"modules\": { \"security_ips\": { \"popular_fields\": [\"application_id\"] } }")
                .contains("traffic_allow"));
    }

    @Test
    @DisplayName("장비 유형 프리셋은 그 장비가 내는 모듈의 장비 고유 필드만 쓰고, 카테고리 필드는 못 쓴다")
    void deviceTypeScope() {
        JsonNode out = build("\"device_types\": { \"NGFW\": { \"popular_fields\": [\"application_id\", \"src_ip\"] } }").toJson();
        assertEquals("[\"application_id\",\"src_ip\"]", out.at("/device_types/1/popular_fields").toString(),
                "생성물의 범위 키는 device_type 코드다");
        assertThrows(IllegalStateException.class,
                () -> build("\"device_types\": { \"DDOS\": { \"popular_fields\": [\"application_id\"] } }"));
        assertThrows(IllegalStateException.class,
                () -> build("\"device_types\": { \"NGFW\": { \"popular_fields\": [\"policy\"] } }"));
    }

    @Test
    @DisplayName("공통 프리셋의 항목 누락, 중복 이름, 모르는 항목, 빈 목록은 실패한다")
    void rejectsMalformedPresets() throws JsonProcessingException {
        JsonNode missing = MAPPER.readTree("""
                { "version": 1, "common": { "default_columns": ["src_ip"], "popular_fields": ["src_ip"] } }
                """);
        assertThrows(IllegalStateException.class,
                () -> SearchPresets.build(missing, "test", TestSchema.registry(), index()));
        assertTrue(rejected("\"categories\": { \"threat\": { \"popular_fields\": [\"src_ip\", \"src_ip\"] } }")
                .contains("두 번"));
        assertTrue(rejected("\"categories\": { \"threat\": { \"histogram\": \"severity\" } }").contains("histogram"));
        assertThrows(IllegalStateException.class,
                () -> build("\"categories\": { \"threat\": { \"default_columns\": [] } }"));
    }

    @Test
    @DisplayName("생략한 항목은 생략한 채로, null 분할은 null로 생성물에 남는다")
    void omissionAndNullAreKept() {
        JsonNode out = build("\"categories\": { \"threat\": { \"histogram_split\": null } }").toJson();
        JsonNode threat = out.at("/categories/threat");
        assertTrue(threat.has("histogram_split") && threat.get("histogram_split").isNull(), "null은 '분할하지 않는다'");
        assertTrue(!threat.has("default_columns") && !threat.has("popular_fields"), "생략은 '넓은 범위를 따른다'");
    }
}
