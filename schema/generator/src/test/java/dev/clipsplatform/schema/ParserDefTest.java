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
}
