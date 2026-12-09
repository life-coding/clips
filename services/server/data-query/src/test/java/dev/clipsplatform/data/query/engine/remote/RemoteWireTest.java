package dev.clipsplatform.data.query.engine.remote;

// 프로토콜 값 표기: 컨텍스트는 모든 항목이 필수다(빠진 tenant_id를 0으로 채우면 테넌트 격리가 조용히 깨진다).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.json.Json;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RemoteWireTest {

    @Test
    @DisplayName("컨텍스트는 왕복해도 같다 (requestId는 헤더로 따로 간다)")
    void contextRoundTrip() throws Exception {
        ExecutionContext ctx = new ExecutionContext(3, Set.of(9, 2), 10, 0, 5, Duration.ofMillis(1500), "r");
        assertEquals(ctx, RemoteWire.readContext(RemoteWire.writeContext(ctx), "r"));
    }

    @Test
    @DisplayName("컨텍스트 항목이 하나라도 빠지거나 범위 밖이거나 모르는 항목이 있으면 bad-request")
    void contextIsStrict() throws Exception {
        String full = "{\"tenant_id\":0,\"site_ids\":[],\"max_rows\":1,\"max_scanned_rows\":0,\"max_bytes\":0,"
                + "\"timeout_ms\":1}";
        RemoteWire.readContext(Json.parse(full), "r");
        for (String broken : List.of(
                full.replace("\"tenant_id\":0,", ""),
                full.replace("\"site_ids\":[],", ""),
                full.replace("\"timeout_ms\":1", "\"timeout_ms\":0"),
                full.replace("\"timeout_ms\":1", "\"timeout_ms\":3600001"),
                full.replace("\"max_rows\":1", "\"max_rows\":0"),
                full.replace("\"tenant_id\":0", "\"tenant_id\":-1"),
                full.replace("\"tenant_id\":0", "\"tenant_id\":1.5"),
                full.replace("\"site_ids\":[]", "\"site_ids\":[1,1]"),
                full.replace("}", ",\"extra\":1}"))) {
            QueryException e = assertThrows(QueryException.class,
                    () -> RemoteWire.readContext(Json.parse(broken), "r"), broken);
            assertEquals(ProblemTypes.BAD_REQUEST, e.problemType());
        }
    }

    @Test
    @DisplayName("capability: 없거나 모양이 다른 항목은 '못 한다'로 읽는다")
    void capabilitiesDefaultToNothing() throws Exception {
        Capabilities caps = RemoteWire.readCapabilities(Json.parse("{\"filter_ops\":[\"eq\"],\"cursor_paging\":1}"));
        assertEquals(Set.of("eq"), caps.filterOps());
        assertFalse(caps.cursorPaging());
        assertEquals(0, caps.maxSortKeys());
        assertEquals(RemoteWire.noCapabilities(), RemoteWire.readCapabilities(Json.parse("[]")));
        Capabilities round = RemoteWire.readCapabilities(RemoteWire.writeCapabilities(caps));
        assertEquals(caps, round);
    }

    @Test
    @DisplayName("sources(S8): 없으면 records만, attacks는 적혀 있을 때만, 모르는 값은 버리고 records는 늘 든다, 왕복한다")
    void sources() throws Exception {
        assertEquals(Capabilities.RECORDS_ONLY, RemoteWire.readCapabilities(Json.parse("{}")).sources());
        assertEquals(Set.of("records", "attacks"),
                RemoteWire.readCapabilities(Json.parse("{\"sources\":[\"attacks\",\"sessions\",3]}")).sources());
        Capabilities caps = new Capabilities(Set.of(), Set.of(), Set.of(), Set.of(), 0, 0, false, false, false,
                false, false, false, java.util.Map.of(), Set.of("records", "attacks"));
        assertEquals(caps, RemoteWire.readCapabilities(RemoteWire.writeCapabilities(caps)));
        assertThrows(IllegalArgumentException.class, () -> new Capabilities(Set.of(), Set.of(), Set.of(), Set.of(),
                0, 0, false, false, false, false, false, false, java.util.Map.of(), Set.of("attacks")));
    }

    @Test
    @DisplayName("unsupported_field_uses: 왕복하고, 없으면 빈 맵(제약 없음), 모르는 쓰임·모양이 다른 항목은 버린다")
    void fieldUses() throws Exception {
        Capabilities caps = new Capabilities(Set.of(), Set.of(), Set.of(), Set.of(), 0, 0, false, false, false,
                false, false, false, java.util.Map.of("cwe", Set.of("sort", "dimension", "metric")));
        assertEquals(caps, RemoteWire.readCapabilities(RemoteWire.writeCapabilities(caps)));
        assertEquals(java.util.Map.of(), RemoteWire.readCapabilities(Json.parse("{}")).unsupportedFieldUses());
        Capabilities messy = RemoteWire.readCapabilities(Json.parse("{\"unsupported_field_uses\":"
                + "{\"a\":[\"sort\",\"later\"],\"b\":\"sort\",\"c\":[\"later\"],\"d\":[1]}}"));
        assertEquals(java.util.Map.of("a", Set.of("sort")), messy.unsupportedFieldUses());
        assertEquals(java.util.Map.of(), RemoteWire.readCapabilities(Json.parse(
                "{\"unsupported_field_uses\":[]}")).unsupportedFieldUses());
    }

    @Test
    @DisplayName("X-Query-Stream-Features: 쉼표·공백·대소문자 규칙, 상한 넘는 값은 없는 것")
    void streamFeatures() {
        assertTrue(RemoteWire.hasStreamFeature("retype", "retype"));
        assertTrue(RemoteWire.hasStreamFeature("later , retype", "retype"));
        assertFalse(RemoteWire.hasStreamFeature("Retype", "retype"));
        assertFalse(RemoteWire.hasStreamFeature(null, "retype"));
        assertFalse(RemoteWire.hasStreamFeature("retypes", "retype"));
        assertFalse(RemoteWire.hasStreamFeature("retype," + "x".repeat(300), "retype"));
    }

    @Test
    @DisplayName("타입 이름은 common.yaml FieldType과 1:1이다")
    void typeNames() {
        for (FieldValueType type : FieldValueType.values()) {
            assertEquals(type, RemoteWire.parseType(RemoteWire.typeName(type)).orElseThrow());
        }
        assertEquals("string[]", RemoteWire.typeName(FieldValueType.STRING_LIST));
    }

    @Test
    @DisplayName("집계 칸: timestamp는 마이크로초로 쓰고 RFC 3339로 돌아온다. double의 NaN·무한대는 문자열")
    void cells() throws Exception {
        StringBuilder out = new StringBuilder();
        var writer = new dev.clipsplatform.data.query.json.JsonWriter(out);
        writer.beginArray();
        RemoteWire.writeCell(writer, FieldValueType.TIMESTAMP, "2026-12-01T00:00:00.5Z");
        RemoteWire.writeCell(writer, FieldValueType.DOUBLE, Double.POSITIVE_INFINITY);
        RemoteWire.writeCell(writer, FieldValueType.INT64, null);
        writer.endArray();
        assertEquals("[1796083200500000,\"Infinity\",null]", out.toString());
        var cells = (dev.clipsplatform.data.query.json.JsonArray) Json.parse(out.toString());
        assertEquals("2026-12-01T00:00:00.500Z", RemoteWire.readCell(FieldValueType.TIMESTAMP, cells.get(0)));
        assertEquals(Double.POSITIVE_INFINITY, RemoteWire.readCell(FieldValueType.DOUBLE, cells.get(1)));
    }
}
