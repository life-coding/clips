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

    /**
     * A5 이후의 모양. {@code direction}은 threat 카테고리 필드이고, mod_a(traffic)의 같은 이름 장비 칸은
     * {@code dev.direction}이라는 별도 장비 고유 필드다. {@code modules}는 장비 고유 필드에만 있다.
     */
    private static final String INDEX = """
            {"version":1,"schema_version":7,"names":[
              {"name":"action","kind":"common","types":["string"],"collation":"ci"},
              {"name":"event_time","kind":"common","types":["timestamp"],"collation":"n/a"},
              {"name":"src_ip","kind":"common","types":["ip"],"collation":"n/a","description":"출발지 주소"},
              {"name":"src_country","kind":"common","types":["country"],"collation":"cs","normalize":"upper_ascii"},
              {"name":"session_id","kind":"common","types":["string"],"collation":"cs"},
              {"name":"tenant_id","kind":"common","types":["int32"],"collation":"n/a"},
              {"name":"policy","kind":"category","types":["string"],"categories":["traffic"],"collation":"ci"},
              {"name":"signature","kind":"category","types":["string"],"categories":["threat"],"collation":"ci"},
              {"name":"direction","kind":"category","types":["string","int64"],"categories":["threat"],
               "collation":"ci"},
              {"name":"dev.direction","kind":"device","types":["int64","string"],"modules":["mod_a"],
               "collation":"ci","source_name":"direction"},
              {"name":"reason","kind":"device","types":["int64","string"],"modules":["mod_a","mod_b"],"collation":"ci"},
              {"name":"only_b","kind":"device","types":["string"],"modules":["mod_b"],"collation":"ci"},
              {"name":"only_c","kind":"device","types":["int64"],"modules":["mod_c"],"collation":"n/a",
               "description":"C 코드","label_dictionary":"dict_c"},
              {"name":"sip","kind":"alias","alias_of":"src_ip","types":["ip"],"collation":"n/a"},
              {"name":"scc","kind":"alias","alias_of":"src_country","types":["country"],"collation":"cs",
               "normalize":"upper_ascii"},
              {"name":"tid","kind":"alias","alias_of":"tenant_id","types":["int32"],"collation":"n/a"}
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

    /** 공통 필드(tenant_id 제외)에 더 적은 이름들. 범위 필터 결과에는 공통 필드가 늘 든다. */
    private static Set<String> common(String... more) {
        Set<String> names = new TreeSet<>(Set.of("action", "event_time", "src_ip", "src_country", "session_id"));
        names.addAll(List.of(more));
        return names;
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
            assertEquals(common("policy"),
                    names(registry, Optional.of("traffic"), Optional.empty(), Optional.empty()));
            assertEquals(common("signature", "direction"),
                    names(registry, Optional.of("threat"), Optional.empty(), Optional.empty()));
        }

        @Test
        @DisplayName("module_id → 그 모듈의 장비 고유 칸 + 그 모듈 카테고리의 필드 + 공통 필드")
        void module() throws FieldScopeException {
            // mod_a(traffic)의 direction 장비 칸은 dev.direction이다. threat 카테고리 필드 direction은 섞이지 않는다.
            assertEquals(common("policy", "dev.direction", "reason"),
                    names(registry, Optional.empty(), Optional.empty(), Optional.of(10L)));
            assertEquals(common("signature", "direction", "reason", "only_b"),
                    names(registry, Optional.empty(), Optional.empty(), Optional.of(20L)));
        }

        @Test
        @DisplayName("device_type → 그 장비 유형이 내는 모듈들의 합집합")
        void deviceType() throws FieldScopeException {
            assertEquals(common("policy", "dev.direction", "direction", "reason", "signature", "only_b"),
                    names(registry, Optional.empty(), Optional.of(1L), Optional.empty()));
            assertEquals(common("signature", "direction", "reason", "only_b", "only_c"),
                    names(registry, Optional.empty(), Optional.of(2L), Optional.empty()));
        }

        @Test
        @DisplayName("둘 이상 주면 교집합")
        void combination() throws FieldScopeException {
            assertEquals(common("policy"),
                    names(registry, Optional.of("traffic"), Optional.of(1L), Optional.empty()));
            // threat 카테고리 ∩ mod_a(traffic): 카테고리 필드 direction도, 장비 칸 dev.direction도 남지 않는다.
            assertEquals(common(),
                    names(registry, Optional.of("threat"), Optional.empty(), Optional.of(10L)));
            assertEquals(common("signature", "direction", "reason", "only_b"),
                    names(registry, Optional.empty(), Optional.of(2L), Optional.of(20L)));
            // 겹치는 것이 공통 필드뿐인 조합. 빈 목록이 아니라 공통 필드가 남는다.
            assertEquals(common(),
                    names(registry, Optional.of("traffic"), Optional.of(2L), Optional.of(30L)));
        }

        @Test
        @DisplayName("원문 카테고리(raw, F10)는 공통 필드만 — 카테고리·장비 필드는 없다")
        void rawCategoryHasCommonFieldsOnly() throws FieldScopeException {
            Set<String> raw = names(registry, Optional.of(SchemaFieldRegistry.RAW_CATEGORY), Optional.empty(),
                    Optional.empty());
            assertTrue(!raw.isEmpty());
            for (FieldDefinition field : registry.all()) {
                if (raw.contains(field.name())) {
                    assertEquals(FieldTier.COMMON, field.tier(), field.name());
                }
            }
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
        @DisplayName("field_id는 공통·카테고리 필드에만, 설명·라벨 사전은 생성물에 없으면 비어 있다")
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
        @DisplayName("description·label_dictionary는 생성물 값 그대로이고, 별칭은 원 필드의 것을 쓴다")
        void descriptionAndLabelDictionary() {
            assertEquals(Optional.of("출발지 주소"), registry.find("sip").orElseThrow().description());
            assertTrue(registry.find("src_ip").orElseThrow().labelDictionary().isEmpty());
            FieldDefinition coded = registry.find("only_c").orElseThrow();
            assertEquals(Optional.of("C 코드"), coded.description());
            assertEquals(Optional.of("dict_c"), coded.labelDictionary());
        }

        @Test
        @DisplayName("description이 문자열이 아니면 만들 때 실패한다 (null을 빈 값으로 받아 주지 않는다)")
        void rejectsNonStringDescription() {
            String broken = INDEX.replace("\"description\":\"출발지 주소\"", "\"description\":null");
            assertThrows(IllegalStateException.class, () -> SchemaFieldRegistry.of(broken, DEVICE_TYPES, MODULE_IDS, MODULES,
                    name -> Optional.empty()));
        }

        @Test
        @DisplayName("collation·normalize를 읽고, 별칭은 원 필드의 규칙을 쓴다")
        void collation() {
            assertEquals(Collation.CASE_INSENSITIVE, registry.find("action").orElseThrow().collation());
            assertEquals(Collation.CASE_SENSITIVE, registry.find("session_id").orElseThrow().collation());
            assertEquals(Collation.NOT_APPLICABLE, registry.find("src_ip").orElseThrow().collation());
            FieldDefinition country = registry.find("scc").orElseThrow();
            assertEquals("src_country", country.name());
            assertEquals(Collation.CASE_SENSITIVE, country.collation());
            assertEquals(Optional.of(Normalization.UPPER_ASCII), country.normalize());
            assertTrue(registry.find("action").orElseThrow().normalize().isEmpty());
        }

        @Test
        @DisplayName("dev.<이름>은 카테고리 필드와 따로 있는 장비 고유 필드다")
        void shadowedDeviceName() {
            FieldDefinition category = registry.find("direction").orElseThrow();
            FieldDefinition device = registry.find("dev.direction").orElseThrow();
            assertEquals(FieldTier.CATEGORY, category.tier());
            assertTrue(category.modules().isEmpty(), "카테고리 필드에 장비 모듈이 섞였다");
            assertEquals(FieldTier.DEVICE, device.tier());
            assertEquals(List.of("mod_a"), device.modules());
            assertTrue(device.category().isEmpty());
            assertTrue(device.fieldId().isEmpty());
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
            assertMalformed(INDEX.replace("\"types\":[\"ip\"]", "\"types\":[\"uuid\"]"));
            assertMalformed(INDEX.replace("\"alias_of\":\"src_ip\"", "\"alias_of\":\"no_such\""));
        }

        @Test
        @DisplayName("collation이 없거나 모르는 값, 모르는 normalize")
        void rejectsMissingCollation() {
            assertMalformed(INDEX.replace("\"types\":[\"string\"],\"collation\":\"ci\"},", "\"types\":[\"string\"]},"));
            assertMalformed(INDEX.replace("\"collation\":\"cs\"}", "\"collation\":\"binary\"}"));
            assertMalformed(INDEX.replace("\"normalize\":\"upper_ascii\"}", "\"normalize\":\"nfkc\"}"));
        }

        @Test
        @DisplayName("공통·카테고리 필드에 modules가 있으면(A5 이전 모양) 실패한다")
        void rejectsModulesOutsideDeviceTier() {
            // direction(카테고리)에 장비 칸의 모듈을 합쳐 두던 모양.
            assertMalformed(INDEX.replace("\"categories\":[\"threat\"],\n",
                    "\"categories\":[\"threat\"],\"modules\":[\"mod_a\"],\n"));
            assertMalformed(INDEX.replace("{\"name\":\"action\",\"kind\":\"common\",",
                    "{\"name\":\"action\",\"kind\":\"common\",\"modules\":[\"mod_a\"],"));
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
            assertFalse(index.equals(INDEX), "치환이 일어나지 않아 원래 색인 그대로다");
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
        @DisplayName("description·label_dictionary가 색인 값 그대로 담긴다 (H3)")
        void descriptionAndLabelDictionaryFromIndex() throws Exception {
            int described = 0;
            int labelled = 0;
            for (Json item : indexNames()) {
                JsonObject entry = (JsonObject) item;
                Optional<FieldDefinition> field = registry.find(text(entry, "name"));
                if (entry.has("alias_of") || field.isEmpty()) {
                    continue;
                }
                Optional<String> description = entry.has("description")
                        ? Optional.of(text(entry, "description")) : Optional.empty();
                Optional<String> dictionary = entry.has("label_dictionary")
                        ? Optional.of(text(entry, "label_dictionary")) : Optional.empty();
                assertEquals(description, field.get().description(), field.get().name());
                assertEquals(dictionary, field.get().labelDictionary(), field.get().name());
                described += description.isPresent() ? 1 : 0;
                labelled += dictionary.isPresent() ? 1 : 0;
            }
            // 0이면 생성물이 비었거나 읽는 쪽이 키를 놓친 것이다. 정확한 수는 콘텐츠가 정하므로 적지 않는다.
            assertTrue(described > 0, "설명이 있는 필드가 없다");
            assertTrue(labelled > 0, "라벨 사전이 있는 필드가 없다");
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

        @Test
        @DisplayName("modules는 장비 고유 필드에만 있고, dev.* 이름은 모두 장비 고유 필드다")
        void devNamesAreDeviceFields() {
            long devNames = 0;
            for (FieldDefinition field : registry.all()) {
                if (field.tier() != FieldTier.DEVICE) {
                    assertTrue(field.modules().isEmpty(), field.name() + "에 장비 모듈이 섞였다");
                }
                if (field.name().startsWith("dev.")) {
                    devNames++;
                    assertEquals(FieldTier.DEVICE, field.tier(), field.name());
                    assertFalse(field.modules().isEmpty(), field.name());
                    // 원래 이름의 공통·카테고리 필드가 따로 있다(겹쳐서 dev.가 붙었다).
                    String source = field.name().substring("dev.".length());
                    assertTrue(registry.find(source).isPresent(), source);
                    assertFalse(registry.find(source).orElseThrow().tier() == FieldTier.DEVICE, source);
                }
            }
            assertTrue(devNames > 0, "dev.* 이름이 없다 — A5 이전 생성물인가");
        }

        @Test
        @DisplayName("module_id 범위: 카테고리 필드는 그 모듈의 카테고리 것만, 겹치던 장비 칸은 dev.* 이름으로 든다")
        void moduleScopeKeepsCategoriesApart() throws FieldScopeException {
            for (Modules.Module module : Modules.MODULES) {
                FieldScope scope = registry.scope(Optional.empty(), Optional.empty(), Optional.of((long) module.id()));
                for (FieldDefinition field : registry.all()) {
                    if (field.tier() == FieldTier.CATEGORY && scope.contains(field)) {
                        assertTrue(field.categories().contains(module.category()),
                                module.key() + "(" + module.category() + ") 범위에 " + field.name() + "가 섞였다");
                    }
                }
            }
            // traffic 모듈의 direction 장비 칸: 카테고리 필드 direction(threat)이 아니라 dev.direction으로 든다.
            FieldDefinition deviceDirection = registry.find("dev.direction").orElseThrow();
            FieldDefinition direction = registry.find("direction").orElseThrow();
            Modules.Module traffic = Modules.MODULES.stream()
                    .filter(module -> deviceDirection.modules().contains(module.key()))
                    .filter(module -> !direction.categories().contains(module.category()))
                    .findFirst().orElseThrow();
            FieldScope scope = registry.scope(Optional.empty(), Optional.empty(), Optional.of((long) traffic.id()));
            assertTrue(scope.contains(deviceDirection));
            assertFalse(scope.contains(direction), "카테고리 필드 direction이 " + traffic.key() + " 범위에 섞였다");
            // 같은 카테고리 안에서 겹친 경우(tx_bytes): 카테고리 필드와 장비 칸이 둘 다 들지만 서로 다른 항목이다.
            FieldDefinition txBytes = registry.find("tx_bytes").orElseThrow();
            FieldDefinition deviceTxBytes = registry.find("dev.tx_bytes").orElseThrow();
            Modules.Module txModule = Modules.MODULES.stream()
                    .filter(module -> deviceTxBytes.modules().contains(module.key()))
                    .findFirst().orElseThrow();
            FieldScope txScope = registry.scope(Optional.empty(), Optional.empty(), Optional.of((long) txModule.id()));
            assertTrue(txScope.contains(txBytes));
            assertTrue(txScope.contains(deviceTxBytes));
            assertTrue(txBytes.fieldId().isPresent());
            assertTrue(deviceTxBytes.fieldId().isEmpty());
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
