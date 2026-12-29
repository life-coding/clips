package dev.clipsplatform.data.ingestconfig.mapping;

// 매핑 문서 → D3 묶음: 형식별 모양, 번호 대장 범위, 카테고리·사전·activity 표.
// 환경 변수 H11_BUNDLE_DUMP에 디렉터리를 주면 묶음을 파일로 남긴다 — ingest의 mapcompile.CompileBundle로 손 검증할 때 쓴다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class BundleConverterTest {

    private static final MappingContent CONTENT = MappingContent.load();
    private static final long MODULE_ID = BundleConverter.USER_ID_FROM + 3;

    /** 서버 대장처럼 칸 순서대로 블록 안에서 번호를 준다(원래 이름 i, raw 500+i). */
    private static BundleConverter.Ids ids(MappingDocument mapping) {
        long base = BundleConverter.Ids.blockBase(MODULE_ID);
        Map<String, long[]> fieldIds = new LinkedHashMap<>();
        List<String> columns = SourceColumns.of(mapping);
        for (int i = 0; i < columns.size(); i++) {
            fieldIds.put(columns.get(i), new long[] {base + i, base + 500 + i});
        }
        return new BundleConverter.Ids(MODULE_ID, fieldIds);
    }

    private static JsonObject convert(String name, String json) throws Exception {
        MappingDocument mapping = MappingFixtures.read(json);
        List<MappingValidator.Issue> errors = new MappingValidator(CONTENT).validate(mapping).stream()
                .filter(MappingValidator.Issue::error).toList();
        assertEquals(List.of(), errors, name + " 문서가 검사를 통과해야 한다");
        JsonObject bundle = new BundleConverter(CONTENT).convert("example-" + name, 2, mapping, ids(mapping));
        String dump = System.getenv("H11_BUNDLE_DUMP");
        if (dump != null && !dump.isBlank()) {
            Files.createDirectories(Path.of(dump));
            Files.writeString(Path.of(dump, name + ".json"), bundle.toJson());
        }
        return bundle;
    }

    private static JsonObject object(Json root, String... path) {
        Json current = root;
        for (String part : path) {
            current = current instanceof JsonArray array ? array.get(Integer.parseInt(part))
                    : ((JsonObject) current).find(part).orElseThrow(() -> new AssertionError("없음: " + part));
        }
        return (JsonObject) current;
    }

    private static String text(JsonObject o, String name) {
        return ((JsonString) o.find(name).orElseThrow()).value();
    }

    private static List<String> targets(JsonObject mapping, String list) {
        return ((JsonArray) mapping.find(list).orElseThrow()).items().stream()
                .map(e -> text((JsonObject) e, "target")).toList();
    }

    @Test
    void kvBecomesUserModuleWithCommonCategoryDictAndLedger() throws Exception {
        JsonObject bundle = convert("kv", MappingFixtures.kv());
        String key = "user_" + MODULE_ID;

        JsonObject parser = object(bundle, "parser");
        assertEquals("user-" + MODULE_ID + "-v2", text(parser, "id"));
        assertEquals("syslog", text(object(parser, "framing"), "kind"));
        JsonObject body = object(parser, "body");
        assertEquals("kv", text(body, "kind"));
        assertEquals("const:example-kv", text(body, "module_id_source"));

        List<String> columns = ((JsonArray) object(bundle, "log_schema", key).find("fields").orElseThrow()).items()
                .stream().map(f -> text((JsonObject) f, "fieldName")).toList();
        assertEquals(List.of("time", "src", "spt", "dst", "act", "proto", "sent", "rcvd", "zone", "note"), columns,
                "drop한 칸(secret)은 원천에 없다 — 저장하지 않는다");

        JsonObject mapping = object(bundle, "mappings", "0");
        assertEquals("traffic", text(mapping, "category"));
        assertEquals(List.of("event_time", "src_ip", "src_port", "dst_ip", "action", "proto", "bytes"),
                targets(mapping, "common"));
        assertEquals(List.of("tx_bytes"), targets(mapping, "category_fields"));
        JsonObject action = (JsonObject) ((JsonArray) mapping.find("common").orElseThrow()).get(4);
        String table = text(action, "table");
        JsonObject dictionary = (JsonObject) ((JsonArray) bundle.find("dictionaries").orElseThrow()).get(0);
        assertEquals("action", text(dictionary, "target_field"));
        assertEquals("allow", text(object(dictionary, "tables", table, "values"), "ACCEPT"));
        assertEquals("proto_labels", text((JsonObject) ((JsonArray) mapping.find("common").orElseThrow()).get(5),
                "table"), "기존 사전은 그대로 가리킨다");
        assertTrue(((JsonObject) ((JsonArray) mapping.find("common").orElseThrow()).get(6)).has("reason"),
                "sum에는 근거가 있어야 컴파일된다");

        JsonObject ledger = object(bundle, "field_ids");
        long base = ((JsonNumber) object(ledger, "module_device_blocks").find(key).orElseThrow()).longValue();
        assertEquals(0, base % BundleConverter.FIELD_BLOCK_SIZE);
        assertTrue(base >= BundleConverter.USER_ID_FROM);
        Set<Long> fieldIds = ((JsonArray) ledger.find("entries").orElseThrow()).items().stream()
                .map(e -> ((JsonNumber) ((JsonObject) e).find("field_id").orElseThrow()).longValue())
                .collect(Collectors.toSet());
        assertEquals(columns.size() * 2, fieldIds.size(), "칸마다 원래 이름·raw 번호 둘, 겹치지 않는다");
        assertTrue(fieldIds.stream().allMatch(id -> id >= base && id < base + BundleConverter.FIELD_BLOCK_SIZE));
        assertEquals(MODULE_ID, ((JsonNumber) object(bundle, "module_ids", "modules", "0").find("module_id")
                .orElseThrow()).longValue());
    }

    @Test
    void csvColumnsArePositionalWithoutGaps() throws Exception {
        JsonObject bundle = convert("csv", MappingFixtures.csv());
        List<String> columns = ((JsonArray) object(bundle, "log_schema", "user_" + MODULE_ID).find("fields")
                .orElseThrow()).items().stream().map(f -> text((JsonObject) f, "fieldName")).toList();
        assertEquals(List.of("col_1", "col_2", "col_3", "col_4"), columns);
        JsonObject body = object(bundle, "parser", "body");
        assertEquals("delimited", text(body, "kind"));
        assertEquals("\"", text(body, "quote"));
        assertEquals("none", text(object(bundle, "parser", "framing"), "kind"));
    }

    @Test
    void jsonActivityFromFieldBecomesActivityTable() throws Exception {
        JsonObject bundle = convert("json", MappingFixtures.json());
        JsonObject ocsf = object(bundle, "mappings", "0", "ocsf");
        JsonObject activity = object(ocsf, "activity_id");
        assertEquals("event", text(activity, "from"));
        JsonObject dictionary = (JsonObject) ((JsonArray) bundle.find("dictionaries").orElseThrow()).get(0);
        assertEquals("activity_id", text(dictionary, "target_field"));
        assertEquals("2", text(object(dictionary, "tables", text(activity, "table"), "values"), "close"));
    }

    @Test
    void cefAndLeefKeepAllHeaderColumns() throws Exception {
        JsonObject cef = convert("cef", MappingFixtures.cef());
        List<String> cefColumns = ((JsonArray) object(cef, "log_schema", "user_" + MODULE_ID).find("fields")
                .orElseThrow()).items().stream().map(f -> text((JsonObject) f, "fieldName")).toList();
        assertEquals(SourceColumns.CEF_HEADER, cefColumns.subList(0, 7), "min_fields(7) ≤ 칸 수가 되게 헤더를 다 둔다");
        assertEquals(7, ((JsonNumber) object(cef, "parser", "body").find("min_fields").orElseThrow()).longValue());
        JsonObject leef = convert("leef", MappingFixtures.leef());
        assertEquals("header:leef.delimiter", text(object(leef, "parser", "body"), "pair_delimiter_source"));
    }

    @Test
    void validatorCatchesWhatTheEngineWouldReject() {
        String bad = MappingFixtures.kv()
                .replace("\"time_format\":\"epoch_s\"", "\"time_format\":\"rfc3339\"")
                .replace("\"on_unknown\":\"keep_raw\"", "\"on_unknown\":\"empty\"")
                .replace("\"flat_name\":\"src_port\"", "\"flat_name\":\"source_port\"")
                .replace("\"vendor_name\":\"Example\"", "\"vendor_name\":\"확인 필요\"");
        List<String> pointers = new MappingValidator(CONTENT).validate(MappingFixtures.read(bad)).stream()
                .filter(MappingValidator.Issue::error).map(MappingValidator.Issue::pointer).toList();
        assertTrue(pointers.contains("/fields/0/time_format"), "transforms.json에 없는 시각 형식: " + pointers);
        assertTrue(pointers.contains("/fields/4/on_unknown"), "엔진은 keep_raw만: " + pointers);
        assertTrue(pointers.contains("/fields/2/flat_name"), "승격 저장 이름은 카탈로그 값: " + pointers);
        assertTrue(pointers.contains("/source/vendor_name"), pointers.toString());

        String mixed = MappingFixtures.kv().replace(
                "{\"from\":[\"zone\"]", "{\"from\":[\"sig\"],\"disposition\":\"promote\",\"target_path\":\"finding_info.title\","
                        + "\"flat_name\":\"signature\",\"transform\":\"copy\"},{\"from\":[\"zone\"]");
        assertFalse(new MappingValidator(CONTENT).validate(MappingFixtures.read(mixed)).stream()
                .noneMatch(issue -> issue.error() && "/fields/8/target_path".equals(issue.pointer())),
                "class 4001에 없는 위협 카테고리 필드");
    }

    @Test
    void catalogListsOnlyExistingFieldsWithOcsfPaths() {
        MappingContent.OcsfClass network = CONTENT.ocsfClass(4001).orElseThrow();
        assertEquals("Network Activity", network.name());
        assertEquals("Traffic", network.activities().get(6L));
        Set<String> names = network.attributes().stream().map(MappingContent.Attribute::flatName)
                .collect(Collectors.toSet());
        assertTrue(names.containsAll(Set.of("event_time", "src_ip", "action", "tx_bytes", "policy")), names.toString());
        assertFalse(names.contains("recv_time"), "엔진이 채우는 헤더는 대상이 아니다");
        assertFalse(names.contains("class_uid"), "분류 필드는 ocsf 블록으로");
        assertFalse(names.contains("nat_type"), "unmapped.* 경로는 빼고");
        assertTrue(CONTENT.pathExists(4001, "src_endpoint.zone"));
        assertFalse(CONTENT.pathExists(4001, "src_endpoint.no_such"));
    }

    /**
     * 검색이 쓰는 사용자 장비 칸(H13, LogTypeFields): 매핑이 읽는 칸은 공통·카테고리 필드로 가므로 빠지고, 남은 칸만 나온다.
     * 공통 필드와 같은 이름은 dev.<이름>(ingest 컴파일러와 같은 규칙).
     */
    @Test
    void deviceFieldsForSearchAreTheUnconsumedColumns() throws Exception {
        JsonObject bundle = convert("kv-fields", MappingFixtures.kv().replace("\"from\":[\"note\"]",
                "\"from\":[\"user\"]"));
        List<dev.clipsplatform.data.query.fields.RuntimeDeviceField> fields =
                dev.clipsplatform.data.ingestconfig.LogTypeFields.deviceFields(bundle,
                        dev.clipsplatform.data.ingestconfig.LogTypeFields.reservedBy(
                                dev.clipsplatform.data.query.fields.SchemaFieldRegistry.load()));
        Set<String> names = fields.stream().map(dev.clipsplatform.data.query.fields.RuntimeDeviceField::name)
                .collect(Collectors.toSet());
        // user는 공통 필드, zone은 ddos 카테고리 필드다 — 다른 카테고리의 이름도 겹치면 dev.<이름>(ingest reserved와 같다).
        assertEquals(Set.of("dev.user", "dev.zone"), names);
        assertFalse(names.contains("src") || names.contains("time") || names.contains("act"), "매핑이 읽는 칸은 빠진다");
        fields.forEach(f -> {
            assertEquals("traffic", f.category());
            assertEquals(MODULE_ID, f.moduleId());
            assertEquals("user_" + MODULE_ID, f.moduleKey());
        });
    }

    /** 칸 7개 csv(col_1…col_7) — 기본 제공 xtg 형식(min_fields 6, 종류 칸 5)을 빌릴 수 있는 모양. */
    static String csv7() {
        return MappingFixtures.csv().replace("\"from\":[\"col_4\"]", "\"from\":[\"col_7\"]");
    }

    private static String withSelection(String json, String selection) {
        return json.replaceFirst("\"source\":", "\"selection\":" + selection + ", \"source\":");
    }

    /** S33 §4.12 R3: 기본 제공 형식에 종류 하나 더하기 — 형식 칸을 적지 않고 주인을 가리키고, 모듈 logId가 종류 칸 값이다. */
    @Test
    void formatOfPointsToTheOwnerAndKindValueIsTheLogId() throws Exception {
        JsonObject bundle = convert("format-of", withSelection(csv7(),
                "{\"format_of\":\"xtg-syslog-csv-v1\",\"kind_value\":\"9999\"}"));
        JsonObject parser = object(bundle, "parser");
        assertEquals("\"xtg-syslog-csv-v1\"", parser.find("format_of").orElseThrow().toJson());
        for (String own : List.of("framing", "body", "limits")) {
            assertFalse(parser.find(own).isPresent(), own + "는 주인 것을 쓴다");
        }
        assertEquals("\"9999\"", object(bundle, "log_schema", "user_" + MODULE_ID).find("logId").orElseThrow().toJson());
        assertEquals("\"9999\"", object(bundle, "module_ids", "modules", "0").find("source_log_id").orElseThrow().toJson());
        // xtg 종류 칸(column:5) 자리 = 여섯째 원천 칸에 원천과 같은 표시를 단다(D9 mapcompile이 본다).
        JsonArray fields = (JsonArray) object(bundle, "log_schema", "user_" + MODULE_ID).find("fields").orElseThrow();
        assertEquals("\"module\"", ((JsonObject) fields.get(5)).find("searchIndex").orElseThrow().toJson());
        assertEquals(1, fields.items().stream().filter(f -> ((JsonObject) f).find("searchIndex").isPresent()).count());
    }

    /** format_of 받는 쪽: body에 module_id_source const 하나만(D9 규칙). */
    @Test
    void formatOfReceiverWritesOnlyConstSource() throws Exception {
        JsonObject parser = object(convert("format-of-receiver", withSelection(csv7(),
                "{\"format_of\":\"xtg-syslog-csv-v1\"}")), "parser");
        assertEquals("{\"module_id_source\":\"const:example-format-of-receiver\"}", object(parser, "body").toJson());
        assertFalse(parser.find("framing").isPresent());
    }

    /** 자기 형식의 주인: 종류 칸 → module_id_source, 줄 모양 → select.shape.when(group·order 없이). */
    @Test
    void ownerKindFieldAndShapeGoToTheParser() throws Exception {
        JsonObject bundle = convert("owner", withSelection(MappingFixtures.kv(),
                "{\"when\":[{\"starts_with\":\"<1\"},{\"contains\":\"act=\",\"within\":256}],\"kind_field\":\"key:act\",\"kind_value\":\"ACCEPT\"}"));
        JsonObject parser = object(bundle, "parser");
        assertEquals("\"key:act\"", object(parser, "body").find("module_id_source").orElseThrow().toJson());
        assertEquals("{\"when\":[{\"starts_with\":\"<1\"},{\"contains\":\"act=\",\"within\":256}]}",
                object(parser, "select", "shape").toJson());
        assertEquals("\"ACCEPT\"", object(bundle, "log_schema", "user_" + MODULE_ID).find("logId").orElseThrow().toJson());
    }

    /** 고르기 키가 없으면 지금 모양 그대로(자기 형식 + 받는 쪽 const). */
    @Test
    void noSelectionKeepsTheReceiverShape() throws Exception {
        JsonObject parser = object(convert("receiver", MappingFixtures.kv()), "parser");
        assertEquals("\"const:example-receiver\"", object(parser, "body").find("module_id_source").orElseThrow().toJson());
        assertFalse(object(parser, "select").find("shape").isPresent());
        assertFalse(parser.find("format_of").isPresent());
    }
}
