package dev.clipsplatform.data.query.fields;

// SchemaFieldRegistry의 규칙(범위 필터, 다중 타입, 별칭, 숨긴 이름)을 작은 색인으로 검증하고,
// 실제 생성물(:schema:model의 field-index.json)로는 모든 이름이 질의에 쓰이는지 본다.
//
// 작은 색인의 장비·모듈 이름(DEV_A, mod_a …)은 가짜다. 규칙을 보는 테스트가 실제 스키마 내용에 묶이지 않게 한다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.QueryValidator;
import dev.clipsplatform.data.query.SampleRecords;
import dev.clipsplatform.data.query.dsl.DslParseException;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.LiteralType;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.SchemaResources;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class SchemaFieldRegistryTest {

    private static final String INDEX = """
            {"version":1,"schema_version":7,"names":[
              {"name":"action","kind":"common","types":["string"]},
              {"name":"event_time","kind":"common","types":["timestamp"]},
              {"name":"src_ip","kind":"common","types":["ip"]},
              {"name":"tenant_id","kind":"common","types":["int32"]},
              {"name":"policy","kind":"category","types":["string"],"categories":["traffic"]},
              {"name":"signature","kind":"category","types":["string"],"categories":["threat"]},
              {"name":"direction","kind":"category","types":["string","int64"],"categories":["threat"],
               "modules":["mod_a"]},
              {"name":"reason","kind":"device","types":["int64","string"],"modules":["mod_a","mod_b"]},
              {"name":"only_b","kind":"device","types":["string"],"modules":["mod_b"]},
              {"name":"only_c","kind":"device","types":["int64"],"modules":["mod_c"]},
              {"name":"sip","kind":"alias","alias_of":"src_ip","types":["ip"]},
              {"name":"tid","kind":"alias","alias_of":"tenant_id","types":["int32"]}
            ]}""";

    private static final String DEVICE_TYPES = """
            {"version":1,"device_types":[
              {"code":1,"name":"DEV_A"},{"code":2,"name":"DEV_B"},{"code":3,"name":"DEV_X"}]}""";

    /** 40은 사전에는 있지만 매핑된 모듈이 아니다. */
    private static final String MODULE_IDS = """
            {"version":1,"modules":[{"module_id":10},{"module_id":20},{"module_id":30},{"module_id":40}]}""";

    private static final List<SchemaFieldRegistry.MappedModule> MODULES = List.of(
            new SchemaFieldRegistry.MappedModule(10, "mod_a", "traffic", List.of("DEV_A")),
            new SchemaFieldRegistry.MappedModule(20, "mod_b", "threat", List.of("DEV_A", "DEV_B")),
            new SchemaFieldRegistry.MappedModule(30, "mod_c", "ddos", List.of("DEV_B")));

    private static final Capabilities CAPABILITIES =
            new InMemoryQueryEngine(SampleRecords.all()).capabilities();

    private static SchemaFieldRegistry small() {
        return SchemaFieldRegistry.of(INDEX, DEVICE_TYPES, MODULE_IDS, MODULES,
                name -> name.equals("action") ? Optional.of(9) : Optional.empty());
    }

    private static Set<String> names(FieldRegistry registry, Optional<String> category, Optional<Long> deviceType,
            Optional<Long> moduleId) throws FieldScopeException {
        FieldScope scope = registry.scope(category, deviceType, moduleId);
        Set<String> names = new TreeSet<>();
        for (FieldDefinition field : registry.all()) {
            if (scope.contains(field)) {
                names.add(field.name());
            }
        }
        return names;
    }

    @Nested
    @DisplayName("범위 필터")
    class Scope {

        private final SchemaFieldRegistry registry = small();

        @Test
        @DisplayName("category → 그 카테고리의 카테고리 필드 + 공통 필드")
        void category() throws FieldScopeException {
            assertEquals(Set.of("action", "event_time", "src_ip", "policy"),
                    names(registry, Optional.of("traffic"), Optional.empty(), Optional.empty()));
            assertEquals(Set.of("action", "event_time", "src_ip", "signature", "direction"),
                    names(registry, Optional.of("threat"), Optional.empty(), Optional.empty()));
        }

        @Test
        @DisplayName("module_id → 그 모듈의 장비 고유 칸 + 그 모듈 카테고리의 필드 + 공통 필드")
        void module() throws FieldScopeException {
            // direction은 threat 카테고리 필드지만 mod_a(traffic)에 같은 이름의 장비 고유 칸이 있다.
            assertEquals(Set.of("action", "event_time", "src_ip", "policy", "direction", "reason"),
                    names(registry, Optional.empty(), Optional.empty(), Optional.of(10L)));
            assertEquals(Set.of("action", "event_time", "src_ip", "signature", "direction", "reason", "only_b"),
                    names(registry, Optional.empty(), Optional.empty(), Optional.of(20L)));
        }

        @Test
        @DisplayName("device_type → 그 장비 유형이 내는 모듈들의 합집합")
        void deviceType() throws FieldScopeException {
            assertEquals(Set.of("action", "event_time", "src_ip", "policy", "direction", "reason", "signature", "only_b"),
                    names(registry, Optional.empty(), Optional.of(1L), Optional.empty()));
            assertEquals(Set.of("action", "event_time", "src_ip", "signature", "direction", "reason", "only_b", "only_c"),
                    names(registry, Optional.empty(), Optional.of(2L), Optional.empty()));
        }

        @Test
        @DisplayName("둘 이상 주면 교집합")
        void combination() throws FieldScopeException {
            assertEquals(Set.of("action", "event_time", "src_ip", "policy"),
                    names(registry, Optional.of("traffic"), Optional.of(1L), Optional.empty()));
            assertEquals(Set.of("action", "event_time", "src_ip", "direction"),
                    names(registry, Optional.of("threat"), Optional.empty(), Optional.of(10L)));
            assertEquals(Set.of("action", "event_time", "src_ip", "signature", "direction", "reason", "only_b"),
                    names(registry, Optional.empty(), Optional.of(2L), Optional.of(20L)));
            // 겹치는 것이 공통 필드뿐인 조합. 빈 목록이 아니라 공통 필드가 남는다.
            assertEquals(Set.of("action", "event_time", "src_ip"),
                    names(registry, Optional.of("traffic"), Optional.of(2L), Optional.of(30L)));
        }

        @Test
        @DisplayName("아무 값도 없으면 전부")
        void everything() throws FieldScopeException {
            assertEquals(registry.all().size(),
                    names(registry, Optional.empty(), Optional.empty(), Optional.empty()).size());
        }

        @Test
        @DisplayName("사전에 없는 코드는 UNKNOWN_CODE")
        void unknownCodes() {
            assertReason("category", FieldScopeException.Reason.UNKNOWN_CODE,
                    () -> registry.scope(Optional.of("nope"), Optional.empty(), Optional.empty()));
            assertReason("module_id", FieldScopeException.Reason.UNKNOWN_CODE,
                    () -> registry.scope(Optional.empty(), Optional.empty(), Optional.of(99L)));
            assertReason("module_id", FieldScopeException.Reason.UNKNOWN_CODE,
                    () -> registry.scope(Optional.empty(), Optional.empty(), Optional.of(0L)));
            assertReason("device_type", FieldScopeException.Reason.UNKNOWN_CODE,
                    () -> registry.scope(Optional.empty(), Optional.of(99L), Optional.empty()));
        }

        @Test
        @DisplayName("사전에는 있지만 매핑이 없는 코드는 UNMAPPED")
        void unmappedCodes() {
            FieldScopeException module = assertReason("module_id", FieldScopeException.Reason.UNMAPPED,
                    () -> registry.scope(Optional.empty(), Optional.empty(), Optional.of(40L)));
            assertTrue(module.getMessage().contains("매핑되지 않은 모듈"), module.getMessage());
            FieldScopeException device = assertReason("device_type", FieldScopeException.Reason.UNMAPPED,
                    () -> registry.scope(Optional.empty(), Optional.of(3L), Optional.empty()));
            assertTrue(device.getMessage().contains("매핑되지 않은 모듈"), device.getMessage());
        }

        private FieldScopeException assertReason(String parameter, FieldScopeException.Reason reason,
                org.junit.jupiter.api.function.Executable call) {
            FieldScopeException e = assertThrows(FieldScopeException.class, call);
            assertEquals(parameter, e.parameter());
            assertEquals(reason, e.reason());
            return e;
        }
    }

    @Nested
    @DisplayName("필드 설명")
    class Definitions {

        private final SchemaFieldRegistry registry = small();

        @Test
        @DisplayName("별칭은 원 필드의 aliases로 담기고, 별칭으로 찾으면 원 필드가 나온다")
        void aliases() {
            assertEquals("src_ip", registry.find("sip").orElseThrow().name());
            assertEquals(List.of("sip"), registry.find("src_ip").orElseThrow().aliases());
            assertTrue(registry.all().stream().noneMatch(field -> field.name().equals("sip")),
                    "별칭이 따로 나오면 안 된다");
        }

        @Test
        @DisplayName("tenant_id와 그 별칭은 질의·목록에 내놓지 않는다 (ADR-0002)")
        void tenantHidden() {
            assertTrue(registry.find("tenant_id").isEmpty());
            assertTrue(registry.find("tid").isEmpty());
            assertTrue(registry.all().stream().noneMatch(field -> field.name().equals("tenant_id")));
        }

        @Test
        @DisplayName("field_id는 공통·카테고리 필드에만, 설명·라벨 사전은 비어 있다")
        void descriptorDefaults() {
            FieldDefinition action = registry.find("action").orElseThrow();
            assertEquals(Optional.of(9), action.fieldId());
            assertTrue(action.description().isEmpty());
            assertTrue(action.labelDictionary().isEmpty());
            assertTrue(registry.find("reason").orElseThrow().fieldId().isEmpty());
            assertEquals(Optional.of("threat"), registry.find("direction").orElseThrow().category());
            assertTrue(registry.find("reason").orElseThrow().category().isEmpty());
        }

        @Test
        @DisplayName("schema_version은 색인의 값이다")
        void schemaVersion() {
            assertEquals(Optional.of(7), registry.schemaVersion());
        }

        @Test
        @DisplayName("이름 순으로 돌려준다")
        void sorted() {
            List<String> names = registry.all().stream().map(FieldDefinition::name).toList();
            assertEquals(names.stream().sorted().toList(), names);
        }
    }

    @Nested
    @DisplayName("타입이 둘 이상인 이름")
    class MultipleTypes {

        private final SchemaFieldRegistry registry = small();
        private final DslParser parser = new DslParser(registry, QueryLimits.defaults());
        private final QueryValidator validator = new QueryValidator(registry, QueryLimits.defaults());

        @Test
        @DisplayName("대표 타입은 types의 첫 값이다")
        void primaryType() {
            FieldDefinition reason = registry.find("reason").orElseThrow();
            assertEquals(FieldType.INT64, reason.type());
            assertEquals("int64|string", reason.typeLabel());
            assertEquals(FieldType.STRING, registry.find("direction").orElseThrow().type());
        }

        @Test
        @DisplayName("DSL 값은 types 순서로 해석해 처음 맞는 타입을 쓴다")
        void dslLiteralOrder() throws DslParseException {
            assertEquals(LiteralType.INT64, compareLiteral("reason = 5"));
            assertEquals(LiteralType.STRING, compareLiteral("reason = abc"));
            // direction은 string이 먼저라 숫자처럼 보여도 문자열이다.
            assertEquals(LiteralType.STRING, compareLiteral("direction = 5"));
            // 부분 일치는 문자열 타입이 하나라도 있으면 된다.
            assertInstanceOf(FilterNode.Match.class, parser.parse("reason contains abc").orElseThrow());
        }

        @Test
        @DisplayName("검증은 types 중 하나와 맞으면 통과하고, 어느 것과도 맞지 않으면 거절한다")
        void validation() throws Exception {
            validator.validate(query("{\"op\":\"eq\",\"field\":\"reason\",\"value\":{\"type\":\"int64\",\"value\":5}}"),
                    CAPABILITIES);
            validator.validate(query("{\"op\":\"eq\",\"field\":\"reason\",\"value\":{\"type\":\"string\",\"value\":\"x\"}}"),
                    CAPABILITIES);
            validator.validate(query("{\"op\":\"gte\",\"field\":\"reason\",\"value\":{\"type\":\"int64\",\"value\":5}}"),
                    CAPABILITIES);
            IrException e = assertThrows(IrException.class, () -> validator.validate(query(
                    "{\"op\":\"eq\",\"field\":\"reason\",\"value\":{\"type\":\"ip\",\"value\":\"192.0.2.1\"}}"),
                    CAPABILITIES));
            assertEquals(ProblemTypes.FIELD_TYPE_MISMATCH, e.problemType());
            assertTrue(e.getMessage().contains("int64|string"), e.getMessage());
        }

        private LiteralType compareLiteral(String dsl) throws DslParseException {
            FilterNode node = parser.parse(dsl).orElseThrow();
            return assertInstanceOf(FilterNode.Compare.class, node).value().type();
        }

        private SearchQuery query(String filter) throws Exception {
            return IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\",\"time_range\":{\"from\":"
                    + "\"2026-11-30T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"},\"filter\":" + filter + "}"), "/ir");
        }
    }

    @Nested
    @DisplayName("생성물의 모양이 다르면 만들 때 실패한다")
    class Malformed {

        @Test
        @DisplayName("모르는 kind·타입, 대상 없는 별칭")
        void rejectsUnknownShapes() {
            assertMalformed(INDEX.replace("\"kind\":\"common\",\"types\":[\"ip\"]", "\"kind\":\"weird\",\"types\":[\"ip\"]"));
            assertMalformed(INDEX.replace("\"types\":[\"ip\"]}", "\"types\":[\"uuid\"]}"));
            assertMalformed(INDEX.replace("\"alias_of\":\"src_ip\"", "\"alias_of\":\"no_such\""));
        }

        @Test
        @DisplayName("매핑된 모듈의 장비 유형·코드가 사전에 없다")
        void rejectsInconsistentModules() {
            assertThrows(IllegalStateException.class, () -> SchemaFieldRegistry.of(INDEX, DEVICE_TYPES, MODULE_IDS,
                    List.of(new SchemaFieldRegistry.MappedModule(10, "mod_a", "traffic", List.of("DEV_Z"))),
                    name -> Optional.empty()));
            assertThrows(IllegalStateException.class, () -> SchemaFieldRegistry.of(INDEX, DEVICE_TYPES, MODULE_IDS,
                    List.of(new SchemaFieldRegistry.MappedModule(77, "mod_a", "traffic", List.of("DEV_A"))),
                    name -> Optional.empty()));
        }

        private void assertMalformed(String index) {
            assertThrows(IllegalStateException.class, () -> SchemaFieldRegistry.of(index, DEVICE_TYPES, MODULE_IDS,
                    MODULES, name -> Optional.empty()));
        }
    }

    @Nested
    @DisplayName("실제 생성물(:schema:model)")
    class Generated {

        private final SchemaFieldRegistry registry = SchemaFieldRegistry.load();

        @Test
        @DisplayName("schema_version은 생성 상수와 같다")
        void schemaVersion() {
            assertEquals(Optional.of(FieldIds.SCHEMA_VERSION), registry.schemaVersion());
        }

        @Test
        @DisplayName("색인의 모든 이름(별칭 포함)이 DSL 파서를 통과하고, 별칭은 원 필드로 풀린다")
        void everyIndexedNameIsQueryable() throws Exception {
            DslParser parser = new DslParser(registry, QueryLimits.defaults());
            Set<String> hidden = Set.of("tenant_id");
            int canonical = 0;
            for (Json item : indexNames()) {
                JsonObject entry = (JsonObject) item;
                String name = text(entry, "name");
                String target = entry.has("alias_of") ? text(entry, "alias_of") : name;
                if (hidden.contains(target)) {
                    assertTrue(registry.find(name).isEmpty(), name);
                    continue;
                }
                if (!entry.has("alias_of")) {
                    canonical++;
                }
                FilterNode node = parser.parse(name + " : *").orElseThrow();
                assertEquals(new FilterNode.Exists(target), node, name);
            }
            assertEquals(canonical, registry.all().size(), "별칭이 아닌 이름 수와 목록 수가 다르다");
        }

        @Test
        @DisplayName("매핑된 모든 모듈과 그 장비 유형이 범위로 풀리고, 그 모듈의 장비 고유 칸이 든다")
        void everyMappedModuleResolves() throws Exception {
            for (Modules.Module module : Modules.MODULES) {
                FieldScope scope = registry.scope(Optional.empty(), Optional.empty(), Optional.of((long) module.id()));
                long deviceFields = registry.all().stream()
                        .filter(field -> field.tier() == FieldTier.DEVICE && scope.contains(field))
                        .peek(field -> assertTrue(field.modules().contains(module.key()), field.name()))
                        .count();
                assertTrue(deviceFields > 0, module.key() + "에 장비 고유 칸이 없다");
                FieldScope category = registry.scope(Optional.of(module.category()), Optional.empty(), Optional.empty());
                assertFalse(registry.all().stream().noneMatch(category::contains), module.category());
            }
        }

        private List<Json> indexNames() throws Exception {
            try (InputStream in = SchemaResources.open(SchemaResources.FIELD_INDEX)) {
                JsonObject root = (JsonObject) Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                return ((dev.clipsplatform.data.query.json.JsonArray) root.find("names").orElseThrow()).items();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        private String text(JsonObject entry, String name) {
            return ((JsonString) entry.find(name).orElseThrow()).value();
        }
    }
}
