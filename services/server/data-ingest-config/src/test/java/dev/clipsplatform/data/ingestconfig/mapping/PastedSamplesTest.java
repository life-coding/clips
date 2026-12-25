package dev.clipsplatform.data.ingestconfig.mapping;

// 붙여넣은 글 → 줄·샘플·형식 판별 (작업 J44). 형식별 분할, 줄 경계(CRLF·BOM·빈 줄·끝 LF), 상한(줄 수·줄 길이), 적대적 바이트.
// 값은 문서용 예약 주소(RFC 5737)와 가짜 장비 이름이다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class PastedSamplesTest {

    private static final Instant NOW = Instant.parse("2026-12-25T00:00:00Z");

    private static PastedSamples.Split split(String text) {
        return split(text.getBytes(StandardCharsets.UTF_8), PastedSamples.HeaderMode.AUTO);
    }

    private static PastedSamples.Split split(byte[] text, PastedSamples.HeaderMode mode) {
        return PastedSamples.split(text, "udp", 514, NOW, Optional.empty(), mode);
    }

    @Test
    void csvWithHeaderLineUsesNamesAndDropsHeaderFromSamples() {
        PastedSamples.Split split = split("""
                time,src_ip,dst_ip,dst_port,action
                1733650061,192.0.2.10,198.51.100.20,443,allow
                1733650062,192.0.2.11,198.51.100.21,80,deny
                """);
        assertEquals("csv", split.format());
        assertEquals(Optional.of(','), split.csvDelimiter());
        assertEquals(List.of("time", "src_ip", "dst_ip", "dst_port", "action"), split.columnNames());
        assertEquals(Optional.of("time,src_ip,dst_ip,dst_port,action"), split.headerLine());
        assertEquals(2, split.samples().size());
        assertEquals(3, split.total());
        assertEquals("paste-1", split.samples().get(0).id());
        assertEquals("udp:514", split.samples().get(0).listenerKey());
    }

    @Test
    void csvDelimiterIsTheOneWithConsistentColumnCounts() {
        // 값 안에 쉼표가 있어 쉼표로는 줄마다 칸 수가 다르다. 파이프는 줄마다 5칸이다.
        PastedSamples.Split split = split("""
                2026-12-25 10:00:00|192.0.2.10|198.51.100.20|allow|a, b
                2026-12-25 10:00:01|192.0.2.11|198.51.100.21|deny|c
                """);
        assertEquals("csv", split.format());
        assertEquals(Optional.of('|'), split.csvDelimiter());
        assertTrue(split.columnNames().isEmpty(), "값 줄은 이름 줄이 아니다");
        assertEquals(2, split.samples().size());
    }

    @Test
    void tabSeparatedIsCsvWithTabDelimiter() {
        PastedSamples.Split split = split("a\tb\tc\n1\t2\t3\n4\t5\t6\n");
        assertEquals(Optional.of('\t'), split.csvDelimiter());
        assertEquals(List.of("a", "b", "c"), split.columnNames());
    }

    @Test
    void headerModeNoneKeepsFirstLineAsSample() {
        PastedSamples.Split split = split("a,b,c\n1,2,3\n".getBytes(StandardCharsets.UTF_8), PastedSamples.HeaderMode.NONE);
        assertEquals(2, split.samples().size());
        assertTrue(split.headerLine().isEmpty());
    }

    @Test
    void headerModeFirstLineForcesHeader() {
        PastedSamples.Split split = split("a,b,1\n1,2,3\n".getBytes(StandardCharsets.UTF_8),
                PastedSamples.HeaderMode.FIRST_LINE);
        assertEquals(List.of("a", "b", "1"), split.columnNames());
        assertEquals(1, split.samples().size());
    }

    @Test
    void leefCefJsonAreDetectedByHeader() {
        assertEquals("leef", split("LEEF:2.0|Example|Gateway|1.0|100|^|src=192.0.2.10^dst=198.51.100.20\n").format());
        assertEquals("cef", split("CEF:0|Example|Gateway|1.0|100|blocked|5|src=192.0.2.10 dst=198.51.100.20\n").format());
        assertEquals("json", split("{\"src_ip\":\"192.0.2.10\",\"dst\":{\"ip\":\"198.51.100.20\"}}\n").format());
    }

    @Test
    void syslogEnvelopeIsReportedAndBodyIsKv() {
        PastedSamples.Split rfc3164 = split("""
                <134>Dec 25 10:00:00 gw1 app: src=192.0.2.10 dst=198.51.100.20 dpt=443 act=allow
                <134>Dec 25 10:00:01 gw1 app: src=192.0.2.11 dst=198.51.100.21 dpt=80 act=deny
                """);
        assertEquals("syslog_rfc3164", rfc3164.envelope());
        assertEquals("kv", rfc3164.format());
        assertEquals("syslog_rfc5424",
                split("<134>1 2026-12-25T10:00:00Z gw1 app - - - CEF:0|Example|Gateway|1|1|x|3|src=192.0.2.10\n").envelope());
        assertEquals("none", split("src=192.0.2.10 dst=198.51.100.20 act=allow\n").envelope());
    }

    @Test
    void lineBoundariesCrlfBomEmptyLinesAndTrailingNewline() {
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] body = "a=1 b=2 c=3\r\n\r\n   \r\na=4 b=5 c=6".getBytes(StandardCharsets.UTF_8);
        byte[] text = new byte[bom.length + body.length];
        System.arraycopy(bom, 0, text, 0, bom.length);
        System.arraycopy(body, 0, text, bom.length, body.length);
        PastedSamples.Split split = split(text, PastedSamples.HeaderMode.AUTO);
        assertEquals(4, split.total());
        assertEquals(2, split.empty());
        assertEquals(List.of("a=1 b=2 c=3", "a=4 b=5 c=6"), split.samples().stream().map(LogSamples.Sample::raw).toList());
        // 끝의 LF 뒤 빈 조각은 줄이 아니다.
        assertEquals(1, split("a=1 b=2 c=3\n").total());
    }

    @Test
    void linesOverLimitAreDroppedAndCounted() {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < PastedSamples.MAX_LINES + 30; i++) {
            text.append("a=").append(i).append(" b=2 c=3\n");
        }
        PastedSamples.Split split = split(text.toString());
        assertEquals(PastedSamples.MAX_LINES, split.samples().size());
        assertEquals(30, split.dropped());
        assertEquals(PastedSamples.MAX_LINES + 30, split.total());
    }

    @Test
    void longLineIsTruncatedWithFlagAndOriginalSize() {
        String line = "a=" + "x".repeat(LogSamples.MAX_RAW_CHARS + 100) + " b=1 c=2";
        PastedSamples.Split split = split(line + "\n");
        LogSamples.Sample sample = split.samples().get(0);
        assertEquals(LogSamples.MAX_RAW_CHARS, sample.raw().length());
        assertEquals(1, split.truncated());
        assertEquals("true", sample.json().find("raw_truncated").orElseThrow().toJson());
        assertEquals(String.valueOf(line.length()), sample.json().find("size_bytes").orElseThrow().toJson());
    }

    @Test
    void hostileBytesDoNotBreakSplitting() {
        // 깨진 UTF-8, NUL, 제어 문자. 줄은 LF로만 가르고 글자는 대체 문자로 바뀐다 — 예외 없이 샘플이 된다.
        byte[] text = {(byte) 0xC3, 0x28, 0x00, 0x01, '=', '\n', (byte) 0xFF, (byte) 0xFE, '\n'};
        PastedSamples.Split split = split(text, PastedSamples.HeaderMode.AUTO);
        assertEquals(2, split.samples().size());
        assertFalse(split.samples().get(0).raw().isEmpty());
    }

    @Test
    void formatHintWins() {
        PastedSamples.Split split = PastedSamples.split("a;b;c\n1;2;3\n".getBytes(StandardCharsets.UTF_8), "tcp", 6514,
                NOW, Optional.of("csv"), PastedSamples.HeaderMode.NONE);
        assertEquals("csv", split.format());
        assertEquals(Optional.of(';'), split.csvDelimiter());
        assertEquals("tcp:6514", split.samples().get(0).listenerKey());
    }

    @Test
    void splitJsonHasSpecFields() {
        String json = split("a,b,c\n1,2,3\n").json().toJson();
        for (String name : List.of("lines_total", "lines_used", "lines_empty", "lines_dropped", "lines_truncated",
                "header_line", "column_names", "detected_envelope", "csv_delimiter")) {
            assertTrue(json.contains("\"" + name + "\""), name);
        }
    }
}
