package dev.clipsplatform.schema;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 파서 정의 형식(작업 A10): 봉투·본문 종류별 키를 읽고, 형식과 맞지 않는 조합을 생성 시점에 거절하는지 본다.
 * 엔진(ingest)은 정의를 실행 중에 다시 검사하지 않으므로 여기서 막지 못하면 데이터 경로에서 조용히 틀린다.
 */
class ParserDefTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static ParserDef parse(String body, String framing) {
        String text = """
                {"id": "t", "select": {"device_types": ["NGFW"], "format_version": "1"},
                 "framing": %s, "body": %s,
                 "limits": {"max_line_bytes": 65536, "max_fields": 512, "max_field_bytes": 8192}}
                """.formatted(framing, body);
        try {
            JsonNode root = JSON.readTree(text);
            return ParserDef.read(root, "test.json");
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static ParserDef parse(String body) {
        return parse(body, "{\"kind\": \"none\"}");
    }

    @Test
    void readsCef() {
        ParserDef def = parse("""
                {"kind": "cef", "module_id_source": "header:signature_id", "min_fields": 7,
                 "header_delimiter": "|",
                 "header_columns": ["cef_version","device_vendor","device_product","device_version","signature_id","name","severity"]}
                """, "{\"kind\": \"syslog\", \"required\": false}");
        assertEquals(ParserDef.BodyKind.CEF, def.bodyKind());
        assertEquals(ParserDef.Framing.SYSLOG, def.framing());
        assertEquals(ParserDef.ModuleSource.Kind.HEADER, def.moduleSource().kind());
        assertEquals(ParserDef.ENVELOPE_FIELDS.size() + 7, def.staticNames().size());
        assertEquals(-1, def.moduleIdColumn());
    }

    @Test
    void readsKvDefaults() {
        ParserDef def = parse("{\"kind\": \"kv\", \"module_id_source\": \"key:logid\", \"min_fields\": 1}");
        assertEquals(' ', def.pairDelimiter());
        assertEquals('=', def.kvSeparator());
        assertEquals("\"'", def.quoteChars());
        assertTrue(def.backslashEscape());
        assertEquals(ParserDef.DuplicateKey.LAST, def.duplicateKey());
    }

    @Test
    void readsJson() {
        ParserDef def = parse("""
                {"kind": "json", "module_id_source": "const:audit", "min_fields": 1,
                 "arrays": "skip", "max_depth": 4, "duplicate_key": "reject"}
                """);
        assertEquals(ParserDef.ArrayMode.SKIP, def.arrays());
        assertEquals(4, def.maxDepth());
        assertEquals(ParserDef.DuplicateKey.REJECT, def.duplicateKey());
        assertEquals("audit", def.moduleSource().name());
    }

    @Test
    void readsEnvelopeHeaderAsModuleSource() {
        ParserDef def = parse("{\"kind\": \"kv\", \"module_id_source\": \"header:syslog.app_name\", \"min_fields\": 1}",
                "{\"kind\": \"syslog_rfc3164\", \"required\": true}");
        assertEquals("syslog.app_name", def.moduleSource().name());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // column:은 delimited만
            "{\"kind\": \"kv\", \"module_id_source\": \"column:0\", \"min_fields\": 1}",
            // delimited에는 키가 없다
            "{\"kind\": \"delimited\", \"delimiter\": \",\", \"module_id_source\": \"key:a\", \"min_fields\": 1}",
            // module 칸은 min_fields 안
            "{\"kind\": \"delimited\", \"delimiter\": \",\", \"module_id_source\": \"column:3\", \"min_fields\": 2}",
            // 구분자는 1바이트
            "{\"kind\": \"delimited\", \"delimiter\": \", \", \"module_id_source\": \"column:0\", \"min_fields\": 1}",
            // RFC 4180 따옴표만
            "{\"kind\": \"delimited\", \"delimiter\": \",\", \"quote\": \"'\", \"module_id_source\": \"column:0\", \"min_fields\": 1}",
            // 쌍 구분자와 키 구분자가 같다
            "{\"kind\": \"kv\", \"pair_delimiter\": \"=\", \"module_id_source\": \"key:a\", \"min_fields\": 1}",
            // 모르는 따옴표
            "{\"kind\": \"kv\", \"quote\": \"`\", \"module_id_source\": \"key:a\", \"min_fields\": 1}",
            // 깊이 상한 밖
            "{\"kind\": \"json\", \"max_depth\": 33, \"module_id_source\": \"key:a\", \"min_fields\": 1}",
            "{\"kind\": \"json\", \"max_depth\": 0, \"module_id_source\": \"key:a\", \"min_fields\": 1}",
            // CEF 헤더는 7칸
            "{\"kind\": \"cef\", \"header_delimiter\": \"|\", \"header_columns\": [\"a\",\"b\"], \"module_id_source\": \"header:a\", \"min_fields\": 2}",
            // 헤더에 없는 이름
            "{\"kind\": \"leef\", \"header_delimiter\": \"|\", \"header_columns\": [\"v\",\"e\"], \"pair_delimiter\": \"\\t\", \"kv_separator\": \"=\", \"module_id_source\": \"header:x\", \"min_fields\": 2}",
            // 속성 구분자 칸은 마지막
            "{\"kind\": \"leef\", \"header_delimiter\": \"|\", \"header_columns\": [\"v\",\"d\",\"e\"], \"pair_delimiter_source\": \"header:d\", \"pair_delimiter\": \"\\t\", \"kv_separator\": \"=\", \"module_id_source\": \"header:e\", \"min_fields\": 3}",
            // 헤더 이름이 봉투 이름과 겹친다
            "{\"kind\": \"leef\", \"header_delimiter\": \"|\", \"header_columns\": [\"syslog.pri\"], \"pair_delimiter\": \"\\t\", \"kv_separator\": \"=\", \"module_id_source\": \"header:syslog.pri\", \"min_fields\": 1}",
            // 모르는 본문·중복 정책·자리 종류
            "{\"kind\": \"xml\", \"module_id_source\": \"key:a\", \"min_fields\": 1}",
            "{\"kind\": \"kv\", \"duplicate_key\": \"merge\", \"module_id_source\": \"key:a\", \"min_fields\": 1}",
            "{\"kind\": \"kv\", \"module_id_source\": \"regex:a\", \"min_fields\": 1}",
            "{\"kind\": \"kv\", \"module_id_source\": \"key:\", \"min_fields\": 1}"
    })
    void rejectsInvalidDefinitions(String body) {
        assertThrows(IllegalStateException.class, () -> parse(body));
    }

    @Test
    void rejectsUnknownFraming() {
        assertThrows(IllegalStateException.class,
                () -> parse("{\"kind\": \"kv\", \"module_id_source\": \"key:a\", \"min_fields\": 1}", "{\"kind\": \"gelf\"}"));
    }

    // --- S16 형식 묶음 (docs/spec/ingest-config.md §4.3.1) ---------------------------------------------------

    private static final String KV_BODY = "{\"kind\": \"kv\", \"module_id_source\": \"key:a\", \"min_fields\": 1}";

    private static ParserDef shaped(String id, String deviceType, String shape) {
        String text = """
                {"id": "%s", "select": {"device_types": ["%s"], "format_version": "1", "shape": %s},
                 "framing": {"kind": "none"}, "body": %s,
                 "limits": {"max_line_bytes": 65536, "max_fields": 512, "max_field_bytes": 8192}}
                """.formatted(id, deviceType, shape, KV_BODY);
        try {
            return ParserDef.read(JSON.readTree(text), id + ".json");
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test
    void readsShape() {
        ParserDef leef = shaped("a", "ATP", "{\"group\": \"mds\", \"order\": 10, \"when\": [{\"contains\": \"LEEF:\", \"within\": 512}]}");
        assertEquals("mds", leef.shape().group());
        assertEquals(10, leef.shape().order());
        assertEquals(new ParserDef.Check("LEEF:", 512), leef.shape().when().get(0));
        ParserDef csv = shaped("b", "ATP", "{\"group\": \"mds\", \"order\": 20}");
        assertTrue(csv.shape().isDefault());
        ParserDef.checkShapeGroups(java.util.List.of(leef, csv));
        assertEquals(null, parse(KV_BODY).shape());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"group\": \"MDS\", \"order\": 1}",                                           // 이름 모양
            "{\"group\": \"mds\", \"order\": 1001}",                                        // order 상한
            "{\"group\": \"mds\"}",                                                         // order 없음
            "{\"group\": \"mds\", \"order\": 1, \"when\": []}",                             // 빈 when(기본이면 빼낸다)
            "{\"group\": \"mds\", \"order\": 1, \"when\": [{\"starts_with\": \"\"}]}",      // 빈 바이트
            "{\"group\": \"mds\", \"order\": 1, \"when\": [{\"starts_with\": \"0123456789012345678901234567890123\"}]}", // 32바이트 초과
            "{\"group\": \"mds\", \"order\": 1, \"when\": [{\"starts_with\": \"LEEF\u007f\"}]}", // ASCII 0x7F(DEL) — 출력 가능한 글자 밖
            "{\"group\": \"mds\", \"order\": 1, \"when\": [{\"starts_with\": \"한\"}]}",     // ASCII 밖
            "{\"group\": \"mds\", \"order\": 1, \"when\": [{\"contains\": \"LEEF:\"}]}",    // within 없음
            "{\"group\": \"mds\", \"order\": 1, \"when\": [{\"contains\": \"LEEF:\", \"within\": 2000}]}", // within 상한
            "{\"group\": \"mds\", \"order\": 1, \"when\": [{\"contains\": \"LEEF:\", \"within\": 3}]}",    // within < 길이
            "{\"group\": \"mds\", \"order\": 1, \"when\": [{\"starts_with\": \"L\", \"within\": 8}]}",    // within은 contains에만
            "{\"group\": \"mds\", \"order\": 1, \"when\": [{\"starts_with\": \"L\", \"contains\": \"E\", \"within\": 8}]}", // 둘 다
            "{\"group\": \"mds\", \"order\": 1, \"when\": [{\"regex\": \"^L\"}]}",          // 정규식 없음
            "{\"group\": \"mds\", \"order\": 1, \"when\": [{\"starts_with\": \"a\"}, {\"starts_with\": \"b\"}, {\"starts_with\": \"c\"}, {\"starts_with\": \"d\"}, {\"starts_with\": \"e\"}]}" // 5개
    })
    void rejectsInvalidShape(String shape) {
        assertThrows(IllegalStateException.class, () -> shaped("a", "ATP", shape));
    }

    @Test
    void rejectsInvalidShapeGroups() {
        ParserDef a = shaped("a", "ATP", "{\"group\": \"g\", \"order\": 1, \"when\": [{\"starts_with\": \"L\"}]}");
        ParserDef def1 = shaped("b", "ATP", "{\"group\": \"g\", \"order\": 2}");
        ParserDef def2 = shaped("c", "ATP", "{\"group\": \"g\", \"order\": 3}");
        ParserDef sameOrder = shaped("d", "ATP", "{\"group\": \"g\", \"order\": 1, \"when\": [{\"starts_with\": \"C\"}]}");
        ParserDef otherType = shaped("e", "IPS", "{\"group\": \"g\", \"order\": 5, \"when\": [{\"starts_with\": \"C\"}]}");
        // 하나뿐인 묶음
        assertThrows(IllegalStateException.class, () -> ParserDef.checkShapeGroups(java.util.List.of(a)));
        // 기본 둘
        assertThrows(IllegalStateException.class, () -> ParserDef.checkShapeGroups(java.util.List.of(a, def1, def2)));
        // order 겹침
        assertThrows(IllegalStateException.class, () -> ParserDef.checkShapeGroups(java.util.List.of(a, sameOrder)));
        // 장비 유형이 다르다
        assertThrows(IllegalStateException.class, () -> ParserDef.checkShapeGroups(java.util.List.of(a, otherType)));
        // 기본이 없는 묶음은 된다(맞지 않는 줄은 거절)
        ParserDef.checkShapeGroups(java.util.List.of(a, sameOrder.shape() == null ? a
                : shaped("f", "ATP", "{\"group\": \"g\", \"order\": 7, \"when\": [{\"starts_with\": \"C\"}]}")));
    }
    private static ParserDef plain(String id, String deviceType) {
        String text = """
                {"id": "%s", "select": {"device_types": ["%s"], "format_version": "1"},
                 "framing": {"kind": "none"}, "body": %s,
                 "limits": {"max_line_bytes": 65536, "max_fields": 512, "max_field_bytes": 8192}}
                """.formatted(id, deviceType, KV_BODY);
        try {
            return ParserDef.read(JSON.readTree(text), id + ".json");
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** 한 장비 유형의 콘텐츠 정의가 둘 이상이면 같은 형식 묶음이어야 한다(ingest-config.md §4.11, D9). */
    @Test
    void deviceTypeDefinitionsMustShareOneShapeGroup() {
        ParserDef leef = shaped("a", "ATP", "{\"group\": \"mds\", \"order\": 10, \"when\": [{\"contains\": \"LEEF:\", \"within\": 512}]}");
        ParserDef csv = shaped("b", "ATP", "{\"group\": \"mds\", \"order\": 20}");
        ParserDef ngfw = plain("c", "NGFW");
        // 같은 묶음 둘 + 다른 장비 유형의 정의 하나 — 된다
        ParserDef.checkDeviceTypeUnits(java.util.List.of(leef, csv, ngfw));
        // 같은 장비 유형에 묶음 밖 정의 둘
        assertThrows(IllegalStateException.class,
                () -> ParserDef.checkDeviceTypeUnits(java.util.List.of(ngfw, plain("d", "NGFW"))));
        // 묶음 + 묶음 밖 정의
        assertThrows(IllegalStateException.class,
                () -> ParserDef.checkDeviceTypeUnits(java.util.List.of(leef, csv, plain("e", "ATP"))));
    }
}
