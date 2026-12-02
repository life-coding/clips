package dev.clipsplatform.app.visibility.search;

// GET /api/v1/logs/fields가 spec/openapi/data-query.yaml대로 동작하는지 본다.
// 내용은 스키마 레지스트리 생성물(SchemaFieldRegistry)이다. 필드 이름·코드값을 테스트에 적지 않고 생성물에서 고른다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.FieldTier;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.SchemaResources;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class FieldListApiTest {

    private static final String PATH = "/api/v1/logs/fields";

    private static final String BAD_REQUEST = "urn:problem:common.bad-request";
    private static final String UNSUPPORTED = "urn:problem:data.query.unsupported-capability";

    private final QueryApi api = ApiFixture.api();
    private final FieldRegistry registry = SchemaFieldRegistry.load();

    @Test
    @DisplayName("레지스트리의 필드 전부를 이름 오름차순으로 돌려준다")
    void listsFields() {
        JsonObject response = get(Map.of("limit", List.of("1000")));
        List<String> names = names(response);
        assertEquals(registry.all().size(), names.size());
        List<String> sorted = new ArrayList<>(names);
        sorted.sort(null);
        assertEquals(sorted, names, "이름 순이 아니다");
        assertFalse(JsonAt.bool(response, "/page/has_more"));
        assertFalse(names.contains("tenant_id"), "tenant_id는 실행 계층이 주입한다. 목록에 내놓지 않는다");
    }

    @Test
    @DisplayName("필드마다 이름·타입·계층·field_id가 있다")
    void fieldDescriptorShape() {
        JsonObject response = get(Map.of("q", List.of("src_ip")));
        assertEquals("src_ip", JsonAt.text(response, "/fields/0/name"));
        assertEquals("ip", JsonAt.text(response, "/fields/0/type"));
        assertEquals("common", JsonAt.text(response, "/fields/0/tier"));
        assertEquals((long) FieldIds.idByName("src_ip").orElseThrow(), JsonAt.number(response, "/fields/0/field_id"));
        assertTrue(JsonAt.bool(response, "/fields/0/searchable"));
        // description·label_dictionary는 스키마 생성물(A3) 값 그대로다. 없으면 null이다.
        FieldDefinition srcIp = registry.find("src_ip").orElseThrow();
        assertEquals(srcIp.description().orElseThrow(), JsonAt.text(response, "/fields/0/description"));
        assertTrue(JsonAt.isNull(response, "/fields/0/label_dictionary"));
    }

    @Test
    @DisplayName("코드값 필드는 label_dictionary로 사전 이름을 알려 준다 (H3)")
    void labelDictionary() {
        FieldDefinition coded = registry.all().stream()
                .filter(candidate -> candidate.labelDictionary().isPresent())
                .findFirst().orElseThrow();
        JsonObject response = get(Map.of("q", List.of(coded.name()), "limit", List.of("1000")));
        for (Json item : JsonAt.array(response, "/fields").items()) {
            if (JsonAt.text(item, "/name").equals(coded.name())) {
                assertEquals(coded.labelDictionary().get(), JsonAt.text(item, "/label_dictionary"));
                return;
            }
        }
        throw new AssertionError(coded.name() + "이(가) 목록에 없다");
    }

    @Test
    @DisplayName("별칭은 원 필드의 aliases에 담기고, 별칭 접두어로도 찾는다")
    void aliases() {
        FieldDefinition field = registry.all().stream()
                .filter(candidate -> !candidate.aliases().isEmpty())
                .findFirst().orElseThrow();
        String alias = field.aliases().get(0);
        JsonObject response = get(Map.of("q", List.of(alias), "limit", List.of("1000")));
        Json found = null;
        for (Json item : JsonAt.array(response, "/fields").items()) {
            if (JsonAt.text(item, "/name").equals(field.name())) {
                found = item;
            }
        }
        assertTrue(found != null, alias + "로 " + field.name() + "을 찾지 못했다");
        List<String> aliases = new ArrayList<>();
        for (Json item : JsonAt.array(found, "/aliases").items()) {
            aliases.add(((JsonString) item).value());
        }
        assertEquals(field.aliases(), aliases);
        assertFalse(names(get(Map.of("limit", List.of("1000")))).contains(alias), "별칭이 필드로 따로 나왔다");
    }

    @Test
    @DisplayName("타입이 둘 이상인 이름은 types의 첫 값을 type으로 내보낸다")
    void multipleTypes() {
        FieldDefinition field = registry.all().stream()
                .filter(candidate -> candidate.types().size() > 1)
                .findFirst().orElseThrow();
        JsonObject response = get(Map.of("q", List.of(field.name()), "limit", List.of("1000")));
        for (Json item : JsonAt.array(response, "/fields").items()) {
            if (JsonAt.text(item, "/name").equals(field.name())) {
                assertEquals(field.types().get(0).wireName(), JsonAt.text(item, "/type"));
                return;
            }
        }
        throw new AssertionError(field.name() + "이 목록에 없다");
    }

    @Test
    @DisplayName("tier로 좁힌다")
    void filterByTier() {
        JsonObject response = get(Map.of("tier", List.of("category"), "limit", List.of("1000")));
        assertTrue(JsonAt.size(response, "/fields") > 0);
        for (Json field : JsonAt.array(response, "/fields").items()) {
            assertEquals("category", JsonAt.text(field, "/tier"));
        }
    }

    @Test
    @DisplayName("category → 그 카테고리의 카테고리 필드 + 공통 필드")
    void filterByCategory() {
        String category = Modules.MODULES.get(0).category();
        Set<String> names = scoped(Map.of("category", List.of(category)));
        Set<String> expected = new TreeSet<>();
        for (FieldDefinition field : registry.all()) {
            if (field.tier() == FieldTier.COMMON
                    || (field.tier() == FieldTier.CATEGORY && field.categories().contains(category))) {
                expected.add(field.name());
            }
        }
        assertEquals(expected, names);
        assertTrue(names.stream().anyMatch(name -> registry.find(name).orElseThrow().tier() == FieldTier.CATEGORY));
    }

    @Test
    @DisplayName("module_id → 그 모듈의 장비 고유 칸 + 그 모듈 카테고리의 필드 + 공통 필드")
    void filterByModule() {
        for (Modules.Module module : Modules.MODULES) {
            assertEquals(expectedForModule(module), moduleNames(module), module.key());
        }
    }

    @Test
    @DisplayName("device_type → 그 장비 유형이 내는 모듈들의 합집합")
    void filterByDeviceType() {
        Map<String, Set<String>> expected = new HashMap<>();
        for (Modules.Module module : Modules.MODULES) {
            for (String deviceType : module.deviceTypes()) {
                expected.computeIfAbsent(deviceType, key -> new TreeSet<>()).addAll(expectedForModule(module));
            }
        }
        for (Map.Entry<String, Set<String>> entry : expected.entrySet()) {
            long code = FieldScopes.deviceTypeCode(entry.getKey());
            assertEquals(entry.getValue(), scoped(Map.of("device_type", List.of(Long.toString(code)))),
                    entry.getKey());
        }
    }

    @Test
    @DisplayName("둘 이상 주면 교집합이다")
    void filterCombination() {
        Modules.Module module = Modules.MODULES.get(0);
        String deviceType = module.deviceTypes().get(0);
        String moduleId = Long.toString(module.id());
        String deviceCode = Long.toString(FieldScopes.deviceTypeCode(deviceType));
        Set<String> categories = new TreeSet<>();
        Modules.MODULES.forEach(candidate -> categories.add(candidate.category()));
        for (String category : categories) {
            Set<String> expected = new TreeSet<>(scoped(Map.of("category", List.of(category))));
            expected.retainAll(scoped(Map.of("module_id", List.of(moduleId))));
            expected.retainAll(scoped(Map.of("device_type", List.of(deviceCode))));
            assertEquals(expected, scoped(Map.of("category", List.of(category),
                    "module_id", List.of(moduleId), "device_type", List.of(deviceCode))), category);
        }
    }

    @Test
    @DisplayName("사전에 없는 코드는 400(bad-request)이다 — 조용히 빈 목록을 주지 않는다")
    void unknownCodesRejected() {
        long unknownModule = FieldScopes.unknownCode(SchemaResources.MODULE_ID, "modules", "module_id");
        long unknownDevice = FieldScopes.unknownCode(SchemaResources.DEVICE_TYPE, "device_types", "code");
        assertProblem(Map.of("module_id", List.of(Long.toString(unknownModule))), 400, BAD_REQUEST);
        assertProblem(Map.of("module_id", List.of("0")), 400, BAD_REQUEST);
        assertProblem(Map.of("device_type", List.of(Long.toString(unknownDevice))), 400, BAD_REQUEST);
        assertProblem(Map.of("category", List.of("no_such_category")), 400, BAD_REQUEST);
        // 명세의 모양(integer, minimum 0)과 다른 값
        assertProblem(Map.of("module_id", List.of("abc")), 400, BAD_REQUEST);
        assertProblem(Map.of("device_type", List.of("-1")), 400, BAD_REQUEST);
        assertProblem(Map.of("module_id", List.of("99999999999999999999")), 400, BAD_REQUEST);
    }

    @Test
    @DisplayName("사전에는 있지만 필드 매핑이 없는 코드는 422(unsupported-capability)다")
    void unmappedCodesRejected() {
        JsonObject module = assertProblem(
                Map.of("module_id", List.of(Long.toString(FieldScopes.unmappedModule()))), 422, UNSUPPORTED);
        assertTrue(JsonAt.text(module, "/detail").contains("매핑되지 않은 모듈"), module.toJson());
        JsonObject device = assertProblem(
                Map.of("device_type", List.of(Long.toString(FieldScopes.unmappedDeviceType()))), 422, UNSUPPORTED);
        assertTrue(JsonAt.text(device, "/detail").contains("매핑되지 않은 모듈"), device.toJson());
    }

    @Test
    @DisplayName("q는 접두어이고 대소문자를 가리지 않는다")
    void filterByPrefix() {
        assertEquals(names(get(Map.of("q", List.of("dst_")))), names(get(Map.of("q", List.of("DST_")))));
    }

    @Test
    @DisplayName("모르는 tier는 400이다")
    void unknownTierRejected() {
        ApiResponse response = api.handle(ApiRequest.get(PATH, Map.of("tier", List.of("nope"))));
        assertEquals(400, response.status());
    }

    @Test
    @DisplayName("커서로 이어 읽고, 두 페이지가 겹치지 않는다")
    void cursorPaging() {
        JsonObject first = get(Map.of("limit", List.of("3")));
        assertEquals(3, JsonAt.size(first, "/fields"));
        assertTrue(JsonAt.bool(first, "/page/has_more"));
        String cursor = JsonAt.text(first, "/page/next_cursor");

        JsonObject second = get(Map.of("limit", List.of("3"), "cursor", List.of(cursor)));
        List<String> firstNames = names(first);
        for (String name : names(second)) {
            assertFalse(firstNames.contains(name), "두 페이지가 겹친다: " + name);
        }
    }

    @Test
    @DisplayName("손상된 커서는 invalid-cursor로 거절한다")
    void brokenCursorRejected() {
        assertProblem(Map.of("cursor", List.of("!!!not-base64")), 400, "urn:problem:data.query.invalid-cursor");
    }

    @Test
    @DisplayName("limit은 정수여야 하고 범위를 넘으면 거절한다")
    void limitValidated() {
        assertEquals(400, api.handle(ApiRequest.get(PATH, Map.of("limit", List.of("abc")))).status());
        assertEquals(400, api.handle(ApiRequest.get(PATH, Map.of("limit", List.of("0")))).status());
        assertEquals(400, api.handle(ApiRequest.get(PATH, Map.of("limit", List.of("1001")))).status());
    }

    @Test
    @DisplayName("schema_version은 생성물의 값이다")
    void schemaVersion() {
        assertEquals(FieldIds.SCHEMA_VERSION, JsonAt.number(get(Map.of()), "/schema_version"));
    }

    /** 모듈 하나의 기대 목록. 장비 고유 칸은 레지스트리의 modules로 본다(생성물의 field-index.json에서 왔다). */
    private Set<String> expectedForModule(Modules.Module module) {
        Set<String> expected = new TreeSet<>();
        for (FieldDefinition field : registry.all()) {
            boolean common = field.tier() == FieldTier.COMMON;
            boolean category = field.tier() == FieldTier.CATEGORY && field.categories().contains(module.category());
            if (common || category || field.modules().contains(module.key())) {
                expected.add(field.name());
            }
        }
        return expected;
    }

    private Set<String> moduleNames(Modules.Module module) {
        Set<String> names = scoped(Map.of("module_id", List.of(Long.toString(module.id()))));
        assertTrue(names.stream().anyMatch(name -> registry.find(name).orElseThrow().tier() == FieldTier.DEVICE),
                module.key() + "에 장비 고유 필드가 없다");
        return names;
    }

    private Set<String> scoped(Map<String, List<String>> parameters) {
        Map<String, List<String>> withLimit = new HashMap<>(parameters);
        withLimit.put("limit", List.of("1000"));
        JsonObject response = get(withLimit);
        assertFalse(JsonAt.bool(response, "/page/has_more"));
        return new TreeSet<>(names(response));
    }

    private JsonObject assertProblem(Map<String, List<String>> parameters, int status, String type) {
        ApiResponse response = api.handle(ApiRequest.get(PATH, parameters));
        assertEquals(status, response.status(), parameters + " → " + response.body());
        JsonObject problem = ApiFixture.parse(response.body());
        assertEquals(type, JsonAt.text(problem, "/type"), parameters.toString());
        return problem;
    }

    private JsonObject get(Map<String, List<String>> parameters) {
        ApiResponse response = api.handle(ApiRequest.get(PATH, parameters));
        assertEquals(200, response.status(), response.body());
        return ApiFixture.parse(response.body());
    }

    private static List<String> names(Json response) {
        List<String> names = new ArrayList<>();
        for (Json field : JsonAt.array(response, "/fields").items()) {
            names.add(JsonAt.text(field, "/name"));
        }
        return names;
    }
}
