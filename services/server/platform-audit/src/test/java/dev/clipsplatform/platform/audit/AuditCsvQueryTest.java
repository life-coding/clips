package dev.clipsplatform.platform.audit;

// CSV 칸(수식 주입 막기·RFC 4180)과 검색 조건 검사(작업 P4).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.StringWriter;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

class AuditCsvQueryTest {

    private static final Instant FROM = Instant.parse("2026-12-01T00:00:00Z");
    private static final Instant TO = Instant.parse("2026-12-02T00:00:00Z");

    @Test
    void formulaCellsAreNeutralised() {
        assertEquals("\"'=HYPERLINK(\"\"x\"\")\"", AuditCsv.cell("=HYPERLINK(\"x\")"));
        assertEquals("'+1", AuditCsv.cell("+1"));
        assertEquals("'-1", AuditCsv.cell("-1"));
        assertEquals("'@SUM(A1)", AuditCsv.cell("@SUM(A1)"));
        assertEquals("'\tx", AuditCsv.cell("\tx"));
        assertEquals("plain", AuditCsv.cell("plain"));
        assertEquals("\"a,b\"", AuditCsv.cell("a,b"));
        assertEquals("\"a\"\"b\"", AuditCsv.cell("a\"b"));
        assertEquals("\"line\nbreak\"", AuditCsv.cell("line\nbreak"));
    }

    @Test
    void rowUsesCrlfAndJsonForChange() throws Exception {
        AuditEvent event = new AuditEvent("e1", FROM, AuditActor.user("u-1"), "devices:device:write",
                Optional.of("device"), Optional.of("7"), Optional.of("=cmd|' /C calc'!A0"), 0L, OptionalLong.empty(),
                AuditOutcome.SUCCESS, Optional.empty(),
                Optional.of(new AuditEvent.AuditChange(Optional.empty(), Optional.of("{\"name\":\"fw\"}"),
                        List.of("device_token"))), Optional.of("req-1"), Optional.empty());
        StringWriter out = new StringWriter();
        AuditCsv.writeHeader(out);
        AuditCsv.writeRow(out, new AuditDeliverer.Chained(9, event, "h", "p"));
        String[] lines = out.toString().split("\r\n", -1);
        assertEquals(3, lines.length, "줄 끝은 CRLF, 마지막 줄 뒤에도 CRLF");
        assertEquals(AuditCsv.HEADER, lines[0]);
        assertTrue(lines[1].startsWith("2026-12-01T00:00:00Z,9,user,u-1,,devices:device:write,success,,device,7,"));
        assertTrue(lines[1].contains(",'=cmd|' /C calc'!A0,"), "장비 이름이 수식으로 읽히지 않는다: " + lines[1]);
        assertTrue(lines[1].contains(",\"{\"\"name\"\":\"\"fw\"\"}\","), "변경 후는 JSON 문자열");
        assertTrue(lines[1].endsWith(",device_token,req-1"));
    }

    private static AuditQuery query(List<String> actions, Optional<String> actor, int limit) {
        return new AuditQuery(0, FROM, TO, actor, Optional.empty(), actions, Optional.empty(), Optional.empty(),
                Optional.empty(), limit);
    }

    @Test
    void queryRejectsBadInput() {
        assertThrows(IllegalArgumentException.class, () -> new AuditQuery(0, TO, FROM, Optional.empty(),
                Optional.empty(), List.of(), Optional.empty(), Optional.empty(), Optional.empty(), 10), "from ≥ to");
        assertThrows(IllegalArgumentException.class, () -> query(List.of(), Optional.empty(), 0));
        assertThrows(IllegalArgumentException.class, () -> query(List.of(), Optional.empty(), 1001));
        assertThrows(IllegalArgumentException.class, () -> query(List.of("logs:*:read"), Optional.empty(), 10),
                "가운데 *는 받지 않는다");
        assertThrows(IllegalArgumentException.class, () -> query(List.of("' OR 1=1"), Optional.empty(), 10));
        assertThrows(IllegalArgumentException.class,
                () -> query(java.util.Collections.nCopies(33, "a:b:c"), Optional.empty(), 10));
        assertThrows(IllegalArgumentException.class, () -> query(List.of(), Optional.of("x".repeat(129)), 10));
        query(List.of("ingest:*", "alerts:rule:write", "*"), Optional.of("u-1"), 1000);
    }

    @Test
    void actionPatternMatching() {
        assertTrue(AuditQuery.matches("ingest:*", "ingest:config:write"));
        assertFalse(AuditQuery.matches("ingest:*", "devices:device:write"));
        assertTrue(AuditQuery.matches("alerts:rule:write", "alerts:rule:write"));
        assertFalse(AuditQuery.matches("alerts:rule", "alerts:rule:write"));
        assertTrue(AuditQuery.matches("*", "anything:at:all"));
    }
}
