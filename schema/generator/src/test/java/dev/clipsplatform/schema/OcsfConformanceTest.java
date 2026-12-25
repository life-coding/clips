package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.Model;
import dev.clipsplatform.data.schema.suggest.content.OcsfSchema;
import dev.clipsplatform.data.schema.suggest.content.TypeTable;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OCSF 준수 검사 (작업 A6, ADR-0011 §2~§4). 생성기가 어겨진 콘텐츠를 실제로 거절하는지 본다 —
 * 지금 콘텐츠가 통과하는 것만 보면 비어 있는 검사와 구별되지 않는다.
 */
class OcsfConformanceTest {

    private static OcsfSchema ocsf() {
        return TestSchema.registry().ocsf();
    }

    // --- 스냅샷 경로 검사 ------------------------------------------------------

    @Test
    @DisplayName("스냅샷에 있는 경로는 통과하고, 없는 경로는 실패한다")
    void pathMustExistInSnapshot() {
        List<OcsfSchema.OcsfClass> network = List.of(ocsf().requireUsableClass(4001, "test"));
        assertFalse(ocsf().checkPath("src_endpoint.ip", network, "test"));
        assertTrue(ocsf().checkPath("src_endpoint.intermediate_ips", network, "test"), "배열 경로는 true");

        IllegalStateException leaf = assertThrows(IllegalStateException.class,
                () -> ocsf().checkPath("src_endpoint.no_such_attr", network, "test"));
        assertTrue(leaf.getMessage().contains("no_such_attr"), leaf.getMessage());
        // A6에서 실제로 고친 틀린 경로: session 객체에는 state가 없다.
        assertThrows(IllegalStateException.class,
                () -> ocsf().checkPath("connection_info.session.state", network, "test"));
        // 객체에서 멈춘 경로(잎이 아니다)도 실패다.
        assertThrows(IllegalStateException.class, () -> ocsf().checkPath("src_endpoint", network, "test"));
        // 클래스에 없는 최상위 속성: Detection Finding에는 connection_info가 없다(evidences[] 안에 있다).
        List<OcsfSchema.OcsfClass> finding = List.of(ocsf().requireUsableClass(2004, "test"));
        assertThrows(IllegalStateException.class,
                () -> ocsf().checkPath("connection_info.direction", finding, "test"));
        assertTrue(ocsf().checkPath("evidences.connection_info.direction", finding, "test"));
    }

    @Test
    @DisplayName("unmapped.<이름>은 통과하고, 모양이 틀리면 실패한다. 자체 확장 속성은 통과한다")
    void unmappedAndExtensionPaths() {
        List<OcsfSchema.OcsfClass> network = List.of(ocsf().requireUsableClass(4001, "test"));
        assertFalse(ocsf().checkPath("unmapped.nat_type", network, "test"));
        assertThrows(IllegalStateException.class, () -> ocsf().checkPath("unmapped.a.b", network, "test"));
        assertThrows(IllegalStateException.class, () -> ocsf().checkPath("unmapped.Bad", network, "test"));
        assertFalse(ocsf().checkPath("site_uid", network, "test"), "자체 확장 사전 속성");
    }

    @Test
    @DisplayName("폐기 클래스와 없는 클래스는 실패한다")
    void deprecatedAndUnknownClassesFail() {
        IllegalStateException deprecated = assertThrows(IllegalStateException.class,
                () -> ocsf().requireUsableClass(5002, "test")); // Device Config State, 1.5.0부터 폐기
        assertTrue(deprecated.getMessage().contains("폐기"), deprecated.getMessage());
        assertThrows(IllegalStateException.class, () -> ocsf().requireUsableClass(3001, "test")); // Account Change
        assertThrows(IllegalStateException.class, () -> ocsf().requireUsableClass(4999, "test"));
    }

    @Test
    @DisplayName("자체 확장 클래스는 내부 class_uid로 들어 있고 코어와 겹치지 않는다")
    void extensionClassIsInternal() {
        OcsfSchema.OcsfClass metrics = ocsf().requireUsableClass(5999, "test");
        assertTrue(metrics.extension());
        assertEquals(5, metrics.categoryUid());
        assertTrue(metrics.enumOf("activity_id").orElseThrow().containsKey(1L));
        assertEquals("1.10.0", ocsf().version());
    }

    @Test
    @DisplayName("확장 이름: 커밋된 이름은 secdev이고, OCSF 규칙(소문자·숫자·밑줄) 밖의 이름은 거절한다")
    void extensionNameRule() {
        String committed = Content.read(TestSchema.schemaDir().resolve("ocsf/extension/extension.json"))
                .path("name").asText();
        assertEquals("secdev", committed, "사용자 결정 2026-12-06(ADR-0011 미결정 1)");
        for (String ok : List.of("secdev", "sec_dev", "ext1")) {
            assertTrue(OcsfSchema.Extension.EXTENSION_NAME.matcher(ok).matches(), ok);
        }
        for (String bad : List.of("", "SecDev", "sec-dev", "sec dev", "sec/dev", "확장")) {
            assertFalse(OcsfSchema.Extension.EXTENSION_NAME.matcher(bad).matches(), bad);
        }
    }

    // --- 이름 규칙과 자동 별칭 --------------------------------------------------

    private static OcsfNames committedNames() {
        return OcsfNames.load(TestSchema.schemaDir().resolve("model/ocsf-names.json"));
    }

    private static Model contentModel() {
        Path schemaDir = TestSchema.schemaDir();
        return Model.load(schemaDir.resolve("model"),
                TypeTable.load(schemaDir.resolve("types.json"), schemaDir.resolve("type-overrides.json")));
    }

    @Test
    @DisplayName("규칙 이름: 약어 표로 객체를 줄이고, 표에 없는 객체는 실패한다")
    void ruleNames() {
        OcsfNames names = committedNames();
        assertEquals("src_ip", names.ruleName("src_endpoint.ip", "test"));
        assertEquals("src_country", names.ruleName("src_endpoint.location.country", "test"));
        assertEquals("class_uid", names.ruleName("class_uid", "test"));
        assertEquals("target_file_name", names.ruleName("file.name", "test"));
        assertThrows(IllegalStateException.class, () -> names.ruleName("process.name", "test"));
    }

    @Test
    @DisplayName("지금 콘텐츠의 자동 별칭: 1:1 경로만, 배열·unmapped·공유 경로·제외 목록은 빠진다")
    void autoAliasesFromContent() {
        Map<String, String> aliases = TestSchema.registry().model().aliases();
        assertEquals("src_ip", aliases.get("src_endpoint.ip"));
        assertEquals("severity", aliases.get("severity_id"), "A6 요구: 별칭 severity_id → severity");
        assertEquals("app", aliases.get("app_name"));
        assertFalse(aliases.containsKey("src_endpoint.intermediate_ips"), "배열");
        assertFalse(aliases.containsKey("finding_info.uid"), "signature_id·attack_id가 함께 가리킨다");
        assertFalse(aliases.containsKey("duration"), "auto_alias_exclusions");
        assertFalse(aliases.containsKey("unmapped.nat_type"));
    }

    @Test
    @DisplayName("규칙과 다른 이름은 예외 목록에 없으면 실패한다")
    void nameNotFollowingRuleFails() {
        OcsfNames noExceptions = OcsfNames.of(Map.of("src_endpoint", "src", "dst_endpoint", "dst"), Map.of(), Map.of());
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> noExceptions.checkAndBuildAliases(contentModel(), ocsf(), Registry.HEADER_ONLY_NAMES, Map.of()));
        assertTrue(e.getMessage().contains("event_time"), e.getMessage());
    }

    @Test
    @DisplayName("쓰이지 않는 예외·제외 항목은 실패한다(목록이 낡지 않게)")
    void staleEntriesFail() throws IOException {
        Path file = TestSchema.schemaDir().resolve("model/ocsf-names.json");
        OcsfNames committed = OcsfNames.load(file);
        Map<String, String> abbreviations = readMap(file, "object_abbreviations");
        Map<String, String> exceptions = new LinkedHashMap<>(readMap(file, "name_exceptions"));
        exceptions.put("no_such_field", "x");
        assertThrows(IllegalStateException.class, () -> OcsfNames.of(abbreviations, exceptions,
                readMap(file, "auto_alias_exclusions")).checkAndBuildAliases(contentModel(), ocsf(),
                Registry.HEADER_ONLY_NAMES, Map.of()));

        Map<String, String> exclusions = new LinkedHashMap<>(readMap(file, "auto_alias_exclusions"));
        exclusions.put("not.a.candidate", "x");
        assertThrows(IllegalStateException.class, () -> OcsfNames.of(abbreviations,
                readMap(file, "name_exceptions"), exclusions).checkAndBuildAliases(contentModel(), ocsf(),
                Registry.HEADER_ONLY_NAMES, Map.of()));
        // 원래 목록은 통과한다(위 실패가 다른 이유가 아니라는 대조군).
        committed.checkAndBuildAliases(contentModel(), ocsf(), Registry.HEADER_ONLY_NAMES, Map.of());
    }

    @Test
    @DisplayName("자동 별칭이 손으로 쓴 별칭과 겹치면 실패한다")
    void autoAliasCollidesWithHandAlias() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> committedNames()
                .checkAndBuildAliases(contentModel(), ocsf(), Registry.HEADER_ONLY_NAMES,
                        Map.of("src_endpoint.ip", "src_ip")));
        assertTrue(e.getMessage().contains("src_endpoint.ip"), e.getMessage());
    }

    @Test
    @DisplayName("필드 이름이 Journal 헤더 이름과 겹치면 실패한다")
    void nameCollidesWithHeader() {
        assertThrows(IllegalStateException.class, () -> committedNames()
                .checkAndBuildAliases(contentModel(), ocsf(), List.of("src_ip"), Map.of()));
    }

    @Test
    @DisplayName("두 카테고리에 같은 필드 이름을 두면 실패한다")
    void duplicateFieldNameAcrossCategoriesFails(@TempDir Path tmp) throws IOException {
        Path modelDir = TestSchema.schemaDir().resolve("model");
        for (String file : List.of("common-fields.json", "aliases.json")) {
            Files.copy(modelDir.resolve(file), tmp.resolve(file));
        }
        String categories = Files.readString(modelDir.resolve("categories.json"));
        // metrics에 auth_vpn의 user_name을 한 번 더 넣는다.
        String broken = categories.replace(
                "{ \"name\": \"cpu_usage\",",
                "{ \"name\": \"user_name\", \"type\": \"string\", \"ocsf_path\": \"unmapped.user_name\" },\n        { \"name\": \"cpu_usage\",");
        assertFalse(broken.equals(categories), "치환이 적용돼야 한다");
        Files.writeString(tmp.resolve("categories.json"), broken);
        Path schemaDir = TestSchema.schemaDir();
        Model model = Model.load(tmp,
                TypeTable.load(schemaDir.resolve("types.json"), schemaDir.resolve("type-overrides.json")));
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> committedNames()
                .checkAndBuildAliases(model, ocsf(), Registry.HEADER_ONLY_NAMES, Map.of()));
        assertTrue(e.getMessage().contains("user_name"), e.getMessage());
    }

    private static Map<String, String> readMap(Path file, String key) {
        Map<String, String> out = new LinkedHashMap<>();
        Content.read(file).path(key).properties().forEach(e -> out.put(e.getKey(), e.getValue().asText()));
        return out;
    }

    // --- 분류 필드 펼치기 -------------------------------------------------------

    private static Map<String, ModuleMapping> rawMappings() {
        return ModuleMapping.loadAll(TestSchema.schemaDir().resolve("model/mappings"));
    }

    private static Map<String, OcsfClassification.ActionCodes> actionTable() {
        List<String> labels = TestSchema.registry().commonField("action").orElseThrow().enumValues();
        return OcsfClassification.loadActionTable(TestSchema.schemaDir().resolve("dictionaries/action-ocsf.json"),
                labels, ocsf());
    }

    private static OcsfClassification.Result expandOne(ModuleMapping mapping, Dictionaries dictionaries) {
        return OcsfClassification.expand(Map.of(mapping.moduleKey(), mapping), TestSchema.registry().model(),
                dictionaries, ocsf(), actionTable());
    }

    private static ModuleMapping withOcsf(ModuleMapping m, ModuleMapping.Ocsf ocsf) {
        return new ModuleMapping(m.moduleKey(), m.moduleLabel(), m.parserId(), m.category(), m.common(),
                m.categoryFields(), ocsf, m.expand());
    }

    @Test
    @DisplayName("action이 사전이면 action_id·disposition_id는 그 사전을 합성한 파생 사전이다")
    void actionDictIsComposed() {
        ModuleMapping ips = rawMappings().get("security_ips");
        OcsfClassification.Result result = expandOne(ips, TestSchema.registry().dictionaries());
        Dictionaries.Table actionIds = result.derivedTables().get("xtg_ips_action.action_id");
        Dictionaries.Table dispositions = result.derivedTables().get("xtg_ips_action.disposition_id");
        assertEquals("2", actionIds.values().get("3001"), "3001 차단 → deny → Denied");
        assertEquals("2", dispositions.values().get("3001"), "deny → Blocked");
        assertEquals("3", actionIds.values().get("3003"), "3003 탐지 → detect → Observed");
        assertEquals("15", dispositions.values().get("3003"), "detect → Detected");
        assertEquals("4", dispositions.values().get("3002"), "quarantine(시스템 격리) → Isolated (초안)");
    }

    @Test
    @DisplayName("activity가 사전이면 type_uid는 class_uid * 100 + 값으로 바꾼 파생 사전이다")
    void activityDictDerivesTypeUid() {
        Dictionaries.Table activities = new Dictionaries.Table("test_activity", "activity_id", "int64", false,
                Map.of("1", "1", "2", "2"), "test");
        Dictionaries dictionaries = TestSchema.registry().dictionaries()
                .withDerived(Map.of(activities.name(), activities));
        ModuleMapping traffic = rawMappings().get("traffic_allow");
        ModuleMapping mapping = withOcsf(traffic, new ModuleMapping.Ocsf(4001,
                new ModuleMapping.Source(0, "action", "test_activity"), null));
        OcsfClassification.Result result = expandOne(mapping, dictionaries);
        Dictionaries.Table typeUids = result.derivedTables().get("test_activity.type_uid");
        assertEquals("400101", typeUids.values().get("1"));
        assertEquals("400102", typeUids.values().get("2"));
    }

    @Test
    @DisplayName("폐기 클래스·카테고리 밖 클래스·enum 밖 활동·값 집합이 다른 status는 실패한다")
    void invalidClassificationFails() {
        ModuleMapping ips = rawMappings().get("security_ips");
        Dictionaries dictionaries = TestSchema.registry().dictionaries();
        ModuleMapping.Source create = new ModuleMapping.Source(1, "", "");
        assertThrows(IllegalStateException.class, () -> expandOne(
                withOcsf(ips, new ModuleMapping.Ocsf(2001, create, null)), dictionaries), "Security Finding 폐기");
        assertThrows(IllegalStateException.class, () -> expandOne(
                withOcsf(ips, new ModuleMapping.Ocsf(4001, create, null)), dictionaries), "threat의 ocsf_classes 밖");
        assertThrows(IllegalStateException.class, () -> expandOne(
                withOcsf(ips, new ModuleMapping.Ocsf(2004, new ModuleMapping.Source(42, "", ""), null)),
                dictionaries), "Detection Finding에 activity 42는 없다");
        IllegalStateException status = assertThrows(IllegalStateException.class, () -> expandOne(
                withOcsf(ips, new ModuleMapping.Ocsf(2004, create, new ModuleMapping.Source(1, "", ""))), dictionaries));
        assertTrue(status.getMessage().contains("status_id"), status.getMessage());
    }

    @Test
    @DisplayName("분류 필드를 common에 직접 쓰면 실패한다(ocsf 블록만 쓴다)")
    void classificationInCommonFails() {
        ModuleMapping ips = rawMappings().get("security_ips");
        ModuleMapping handWritten = ips.withCommonAppended(List.of(new ModuleMapping.Entry("type_uid",
                ModuleMapping.Transform.CONST, List.of(), "", "keep_raw", "200401", "", "", "손으로")));
        assertThrows(IllegalStateException.class, () -> expandOne(handWritten, TestSchema.registry().dictionaries()));
    }

    @Test
    @DisplayName("PoC 10개 모듈 전부 class_uid·category_uid·activity_id·type_uid를 가진다")
    void everyPocModuleIsClassified() {
        for (Registry.ResolvedModule module : TestSchema.registry().resolvedModules()) {
            for (String field : List.of("class_uid", "category_uid", "activity_id", "type_uid")) {
                assertTrue(module.mapping().commonEntry(field).isPresent(), module.moduleKey() + ": " + field);
            }
        }
    }
}
