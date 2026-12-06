package dev.clipsplatform.data.ingest.parse;

import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.CATALOG;
import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.goldenLine;
import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.module;
import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.parse;
import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.sourceFor;
import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.str;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.journal.JournalRecordView;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * 적대적 입력: 깨진 입력이 예외 없이 그 건만 거절(FLAG_PARSE_FAILED로 보존)되거나 부분 매핑으로 표시되는지 본다
 * (docs/coding-rules.md §3.1). <b>시나리오 표는 Go 구현의 TestAdversarial과 같다</b>(D1·E1 비교 조건).
 */
class AdversarialTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.ISO_8859_1); // 테스트 문자열의 \x00 등을 바이트 그대로
    }

    private static byte[] concat(byte[] a, String tail) {
        byte[] t = b(tail);
        byte[] out = Arrays.copyOf(a, a.length + t.length);
        System.arraycopy(t, 0, out, a.length, t.length);
        return out;
    }

    private static byte[] replace(byte[] line, String from, String to) {
        String s = new String(line, StandardCharsets.ISO_8859_1);
        int i = s.indexOf(from);
        if (i < 0) {
            throw new AssertionError("골든 줄에 " + from + "가 없다");
        }
        return b(s.substring(0, i) + to + s.substring(i + from.length()));
    }

    static Stream<Arguments> cases() {
        Catalog.ModuleDef xtg = module("traffic_allow");
        Catalog.ModuleDef dpx = module("dpxIps");
        Catalog.ModuleDef aips = module("Aips_Event");
        byte[] xtgLine = goldenLine("traffic_allow");
        byte[] dpxLine = goldenLine("dpxIps");
        byte[] aipsLine = goldenLine("Aips_Event");
        int none = -1;
        return Stream.of(
                Arguments.of("빈 줄", xtg, b("  \t "), false, Catalog.REJECT_EMPTY_LINE, false),
                Arguments.of("줄 상한 초과", dpx, b("a".repeat(65537)), true, Catalog.REJECT_LINE_TOO_LONG, false),
                Arguments.of("syslog 헤더 없음(필수)", xtg, b("1740734285`336ec3`XTG`0``2101"), true,
                        Catalog.REJECT_FRAMING_INVALID, false),
                Arguments.of("syslog PRI 닫힘 없음", xtg, b("<134 1 x"), true, Catalog.REJECT_FRAMING_INVALID, false),
                Arguments.of("칸 모자람", dpx, b("3`0`2`1"), true, Catalog.REJECT_TOO_FEW_FIELDS, false),
                Arguments.of("칸 너무 많음", dpx, b("x`".repeat(600)), true, Catalog.REJECT_TOO_MANY_FIELDS, false),
                Arguments.of("칸 하나가 너무 김", dpx, b("3`0`2`1`id`3020`" + "y".repeat(9000)), true,
                        Catalog.REJECT_FIELD_TOO_LONG, false),
                Arguments.of("모르는 모듈", dpx, b("3`0`2`1`id`9999`20240607`09:34:12"), true,
                        Catalog.REJECT_UNKNOWN_MODULE, false),
                Arguments.of("모듈 칸이 비었다", dpx, b("3`0`2`1`id``20240607`09:34:12"), true,
                        Catalog.REJECT_UNKNOWN_MODULE, false),
                Arguments.of("LEEF 아님", aips, b("NOTLEEF|a|b|c|event||k=v"), true, Catalog.REJECT_FRAMING_INVALID, false),
                Arguments.of("LEEF 헤더 모자람", aips, b("LEEF:2.0|AhnLab|AIPS"), true, Catalog.REJECT_TOO_FEW_FIELDS, false),
                Arguments.of("LEEF 모르는 eventid", aips, b("LEEF:2.0|AhnLab|AIPS|1.0|nope||k=v"), true,
                        Catalog.REJECT_UNKNOWN_MODULE, false),
                Arguments.of("선언보다 적은 칸(잘린 줄)", dpx, Arrays.copyOf(dpxLine, dpxLine.length / 2), false, none, true),
                Arguments.of("선언보다 많은 칸", dpx, concat(dpxLine, "`extra`more"), false, none, true),
                Arguments.of("끝 구분자만 더 있음", dpx, concat(dpxLine, "`"), false, none, false),
                Arguments.of("제어문자(줄바꿈 주입 아님)", xtg, replace(xtgLine, "XTG`0", "X\u0000T\u001bG`0"), false, none, true),
                Arguments.of("LEEF 사전에 없는 키", aips, concat(aipsLine, "\tunknown_key=1"), false, none, true),
                Arguments.of("LEEF key=value 모양 아님", aips, concat(aipsLine, "\tnoequals"), false, none, true),
                Arguments.of("깨진 UTF-8", dpx, replace(dpxLine, "4806bc", "48ÿþ"), false, none, false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void adversarial(String name, Catalog.ModuleDef mod, byte[] line, boolean failed, int reason, boolean partial) {
        LineParser p = new LineParser(CATALOG, 1 << 20);
        ParseTestSupport.Parsed r = parse(p, line, sourceFor(mod), 1);
        if (reason == Catalog.REJECT_EMPTY_LINE) {
            assertTrue(r.outcome().skipped() && r.bytes().length == 0, "빈 줄은 레코드 없이 건너뛴다");
            return;
        }
        JournalRecordView rec = r.record();
        assertEquals(failed, r.outcome().failed(), "failed (이유 " + r.outcome().reason() + ")");
        if (failed) {
            assertEquals(reason, r.outcome().reason(), "거절 이유");
            assertTrue(rec.hasFlag(RecordFlags.PARSE_FAILED), "FLAG_PARSE_FAILED");
            assertEquals(0, rec.fieldCount(), "실패 레코드는 raw만 담는다");
            assertEquals(0, rec.moduleId());
            assertArrayEquals(line, rec.rawBytes(), "실패한 줄의 raw가 보존되어야 한다");
            return;
        }
        assertEquals(partial, rec.hasFlag(RecordFlags.PARSE_PARTIAL), "PARTIAL");
    }

    @Test
    void sanitizeStripsControlBytes() {
        Catalog.ModuleDef xtg = module("traffic_allow");
        byte[] line = replace(goldenLine("traffic_allow"), "`XTG`", "`X\u0000T\nG`");
        ParseTestSupport.Parsed r = parse(line, xtg);
        assertEquals(1, r.outcome().sanitized(), "지운 제어문자 1개(LF는 지우지 않는다)");
        JournalRecordView rec = r.record();
        assertEquals("XT\nG", str(rec, 100002), "host_name");
        assertArrayEquals(line, rec.rawBytes(), "raw는 손대지 않은 원문");
    }

    @Test
    void brokenUtf8BecomesReplacementChar() {
        Catalog.ModuleDef dpx = module("dpxIps");
        byte[] line = replace(goldenLine("dpxIps"), "4806bc", "48ÿbc");
        assertEquals("48�bc", str(parse(line, dpx).record(), 103004));
    }

    @Test
    void rawTruncated() {
        Catalog.ModuleDef dpx = module("dpxIps");
        ParseTestSupport.Parsed r = parse(new LineParser(CATALOG, 10), goldenLine("dpxIps"), sourceFor(dpx), 1);
        JournalRecordView rec = r.record();
        assertTrue((r.outcome().flags() & RecordFlags.RAW_TRUNCATED) != 0);
        assertEquals(10, rec.rawLength(), "raw 상한을 넘으면 잘라서 담는다");
        assertNotEquals(0, rec.fieldCount(), "raw가 잘려도 파싱은 원문 전체로 한다");
    }

    @Test
    void deviceFlagsCarried() {
        Catalog.ModuleDef dpx = module("dpxIps");
        Source src = new Source(dpx.parser(), 7, 3, 99, 4, RecordFlags.DEVICE_UNKNOWN);
        JournalRecordView rec = parse(new LineParser(CATALOG, 1 << 20), goldenLine("dpxIps"), src, 42).record();
        assertEquals(7, rec.tenantId());
        assertEquals(3, rec.siteId());
        assertEquals(99, rec.deviceId());
        assertEquals(42, rec.recvTimeUs());
        assertTrue(rec.hasFlag(RecordFlags.DEVICE_UNKNOWN), "Source 값이 헤더에 그대로 실려야 한다");
    }

    /**
     * Go의 FuzzAppendRecord에 해당하는 무작위 입력 검사: 어떤 바이트도 예외 없이 디코더가 읽을 수 있는 레코드가
     * 된다. 골든 줄을 무작위로 뒤섞은 변형과 완전 무작위 바이트를 섞는다. 씨앗이 고정이라 재현된다.
     */
    @Test
    void randomBytesNeverThrow() {
        Random rnd = new Random(20261202);
        byte[][] seeds = {goldenLine("traffic_allow"), goldenLine("dpxIps"), goldenLine("Attack_Start"),
            goldenLine("Aips_Event")};
        LineParser p = new LineParser(CATALOG, 1 << 20);
        byte[] alphabet = b("`|=\t\\[]<> -:.,0123456789abcdefLEF\u0000ÿÃ©");
        for (int n = 0; n < 20_000; n++) {
            byte[] line;
            if (n % 4 == 0) {
                line = new byte[rnd.nextInt(300)];
                rnd.nextBytes(line);
            } else {
                line = seeds[rnd.nextInt(seeds.length)].clone();
                int edits = 1 + rnd.nextInt(8);
                for (int e = 0; e < edits && line.length > 0; e++) {
                    int at = rnd.nextInt(line.length);
                    switch (rnd.nextInt(3)) {
                        case 0 -> line[at] = alphabet[rnd.nextInt(alphabet.length)];
                        case 1 -> line = Arrays.copyOf(line, at);
                        default -> line[at] = (byte) rnd.nextInt(256);
                    }
                }
            }
            Catalog.ParserDef pd = CATALOG.parsers().get(rnd.nextInt(CATALOG.parsers().size()));
            ParseTestSupport.Parsed r = parse(p, line, new Source(pd, 0, 0, 0, pd.firstDeviceTypeCode(), 0), 5);
            if (!r.outcome().skipped()) {
                r.record();
            }
        }
    }
}
