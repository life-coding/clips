package dev.clipsplatform.data.ingestconfig.mapping;

// 제안(A7 엔진 하나, 작업 J44): 형식마다 칸이 엔진으로 가고, 엔진 답이 카탈로그·spec 모양으로 옮겨지는지 본다.
// 값은 문서용 예약 주소(RFC 5737)와 가짜 장비 이름이다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.schema.suggest.Confidence;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MappingSuggesterTest {

    private static MappingSuggester suggester;

    @BeforeAll
    static void load() {
        suggester = new MappingSuggester(MappingContent.load(), SuggestEngine.load());
    }

    private static JsonObject pasted(String text, Optional<String> logName) {
        PastedSamples.Split split = PastedSamples.split(text.getBytes(StandardCharsets.UTF_8), "udp", 514,
                Instant.parse("2026-12-25T00:00:00Z"), Optional.empty(), PastedSamples.HeaderMode.AUTO);
        return suggester.suggestPasted(split, logName, Optional.empty());
    }

    /** field_suggestions: source → 그 제안. */
    private static Map<String, JsonObject> bySource(JsonObject suggestion) {
        Map<String, JsonObject> out = new LinkedHashMap<>();
        JsonArray items = (JsonArray) suggestion.find("field_suggestions").orElseThrow();
        for (int i = 0; i < items.size(); i++) {
            JsonObject item = (JsonObject) items.get(i);
            out.put(text(item, "source"), item);
        }
        return out;
    }

    private static String text(JsonObject object, String name) {
        Json value = object.find(name).orElseThrow(() -> new AssertionError(name + " 없음: " + object.toJson()));
        return value instanceof JsonString s ? s.value() : value.toJson();
    }

    @Test
    void csvHeaderNamesDriveEngineButFromStaysColumnNumber() {
        JsonObject suggestion = pasted("""
                event_time,src_ip,dst_ip,dst_port,action
                1733650061000,192.0.2.10,198.51.100.20,443,allow
                1733650062000,192.0.2.11,198.51.100.21,80,deny
                """, Optional.of("방화벽 허용 로그(traffic)"));
        Map<String, JsonObject> fields = bySource(suggestion);
        JsonObject src = fields.get("col_2");
        assertEquals("src_endpoint.ip", text(src, "target_path"), src.toJson());
        assertEquals("promote", text(src, "disposition"));
        assertEquals("src_ip", text(src, "source_label"));
        assertEquals("high", text(src, "level"));
        assertEquals("dst_endpoint.port", text(fields.get("col_4"), "target_path"));
        // 매핑 문서의 from은 칸 번호(ingest가 칸 번호로 가른다), 구분자는 고른 것.
        JsonObject mapping = (JsonObject) suggestion.find("mapping").orElseThrow();
        String doc = mapping.toJson();
        assertTrue(doc.contains("\"from\":[\"col_2\"]"), doc);
        assertTrue(doc.contains("\"csv_delimiter\":\",\""), doc);
        assertEquals("csv", text(suggestion, "detected_format"));
        assertEquals("rules", text(suggestion, "method"));
    }

    @Test
    void jsonNestedPathsUseLeafAsHint() {
        JsonObject suggestion = pasted("""
                {"time":"2026-12-25T10:00:00Z","src_ip":"192.0.2.10","dst":{"port":443},"user":{"name":"dev-user"}}
                {"time":"2026-12-25T10:00:01Z","src_ip":"192.0.2.11","dst":{"port":80},"user":{"name":"dev-user2"}}
                """, Optional.empty());
        Map<String, JsonObject> fields = bySource(suggestion);
        assertEquals("src_endpoint.ip", text(fields.get("src_ip"), "target_path"));
        assertEquals("json", text(suggestion, "detected_format"));
    }

    @Test
    void cefHeaderFieldsGiveSourceIdentityAndConditions() {
        JsonObject suggestion = pasted("""
                CEF:0|Example|Gateway|1.0|100|blocked|5|src=192.0.2.10 dst=198.51.100.20 dpt=443 act=deny
                CEF:0|Example|Gateway|1.0|100|blocked|5|src=192.0.2.11 dst=198.51.100.21 dpt=80 act=deny
                """, Optional.empty());
        String doc = suggestion.find("mapping").orElseThrow().toJson();
        assertTrue(doc.contains("\"vendor_name\":\"Example\""), doc);
        assertTrue(doc.contains("\"kind\":\"header_equals\""), doc);
        assertTrue(doc.contains("\"kind\":\"listener\""), doc);
        assertEquals("cef", text(suggestion, "detected_format"));
    }

    @Test
    void unknownNamesStayUnmappedWithLowConfidenceAndReason() {
        JsonObject suggestion = pasted("""
                qq1=zz qq2=yy qq3=xx
                qq1=zw qq2=yw qq3=xw
                """, Optional.empty());
        JsonObject field = bySource(suggestion).get("qq1");
        assertEquals("unmapped", text(field, "disposition"));
        assertEquals("low", text(field, "level"));
        assertFalse(((JsonArray) field.find("reasons").orElseThrow()).items().isEmpty());
    }

    @Test
    void streamSuggestionUsesSameEngine() throws Exception {
        List<LogSamples.Sample> samples = LogSamples.read(Optional.of(Json.parse("""
                [{"id":"s1","candidate_id":null,"received_at":"2026-12-07T00:00:00Z","sender_ip":"192.0.2.10",
                  "listener":{"protocol":"udp","port":514},
                  "raw":"src_ip=192.0.2.10 dst_ip=198.51.100.20 dst_port=443 action=allow",
                  "raw_truncated":false,"size_bytes":60}]
                """)), "/samples", 1, 50);
        JsonObject suggestion = suggester.suggest(Optional.empty(), samples, Optional.empty());
        assertEquals("src_endpoint.ip", text(bySource(suggestion).get("src_ip"), "target_path"));
        assertEquals("promote", text(bySource(suggestion).get("src_ip"), "disposition"));
    }

    @Test
    void confidenceNumbersFallInsideSpecLevels() {
        assertEquals("high", MappingSuggester.level(MappingSuggester.score(Confidence.HIGH)));
        assertEquals("medium", MappingSuggester.level(MappingSuggester.score(Confidence.MEDIUM)));
        assertEquals("low", MappingSuggester.level(MappingSuggester.score(Confidence.LOW)));
    }

    @Test
    void deviceFieldNameMatchesSpecPattern() {
        assertEquals("dev.src_zone", MappingSuggester.deviceFieldName("Src-Zone"));
        assertTrue(MappingSuggester.deviceFieldName("x".repeat(300)).length() <= 128);
        assertEquals("name_match", MappingSuggester.kindOf("이름이 필드 이름과 같다"));
        assertEquals("value_shape", MappingSuggester.kindOf("example 모양: IPv4"));
        assertEquals("name_alias", MappingSuggester.kindOf("이름 규칙: sip → src_ip"));
    }

    @Test
    void labelOnlyForCsvColumns() {
        assertEquals(Optional.of("src_ip"), MappingSuggester.label("col_2", List.of("time", "src_ip")));
        assertEquals(Optional.empty(), MappingSuggester.label("col_9", List.of("time")));
        assertEquals(Optional.empty(), MappingSuggester.label("col_x", List.of("time")));
        assertEquals(Optional.empty(), MappingSuggester.label("src", List.of("time")));
    }

    @Test
    void sameInputGivesSameBytes() {
        String text = "a=1 src_ip=192.0.2.10 dst_port=443\n";
        assertEquals(pasted(text, Optional.empty()).toJson(), pasted(text, Optional.empty()).toJson());
    }

    @Test
    void cefStandardKeysAreKnownByEngineRules() {
        JsonObject suggestion = pasted("""
                CEF:0|Example|Gateway|1.0|100|blocked|5|src=192.0.2.10 dst=198.51.100.20 spt=5000 dpt=443 act=deny
                CEF:0|Example|Gateway|1.0|100|blocked|5|src=192.0.2.11 dst=198.51.100.21 spt=5001 dpt=80 act=allow
                """, Optional.empty());
        Map<String, JsonObject> fields = bySource(suggestion);
        assertEquals("src_endpoint.ip", text(fields.get("src"), "target_path"), fields.get("src").toJson());
        assertEquals("dst_endpoint.port", text(fields.get("dpt"), "target_path"));
        assertEquals("", MappingSuggester.formatHint("src"), "짧은 키는 server 표가 아니라 엔진 규칙이 안다");
        assertEquals("ip", MappingSuggester.formatHint("dst.ip"));
        assertEquals("", MappingSuggester.formatHint("vendor_field"));
    }
}
