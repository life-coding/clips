package dev.clipsplatform.data.ingest.parse.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * 적대적 입력·할당·처리량. Go scan_test.go의 TestAdversarial·TestScanDoesNotAllocate·BenchmarkScan과 같은 사례다.
 */
class ScannerTest {

    private static String rep(String s, int n) {
        return s.repeat(n);
    }

    static Stream<Arguments> adversarial() {
        return Stream.of(
                Arguments.of("JSON 깊이 폭탄", "json", rep("{\"a\":", 10000) + "1" + rep("}", 10000), Scanner.NESTING_TOO_DEEP),
                Arguments.of("JSON 배열 폭탄", "json-skip", "{\"a\":" + rep("[", 60000), Scanner.NESTING_TOO_DEEP),
                Arguments.of("JSON 잎이 많다", "json", "{" + rep("\"a\":1,", 1000).replaceAll(",$", "") + "}",
                        Scanner.TOO_MANY_FIELDS),
                Arguments.of("JSON 키가 길다", "json", "{\"" + rep("k", 300) + "\":1}", Scanner.FIELD_TOO_LONG),
                Arguments.of("JSON 경로가 길다", "json", "{\"" + rep("k", 200) + "\":{\"" + rep("k", 100) + "\":1}}",
                        Scanner.FIELD_TOO_LONG),
                Arguments.of("JSON 값이 길다", "json", "{\"a\":\"" + rep("v", 9000) + "\"}", Scanner.FIELD_TOO_LONG),
                Arguments.of("JSON 숫자가 길다", "json", "{\"a\":" + rep("9", 9000) + "}", Scanner.FIELD_TOO_LONG),
                Arguments.of("JSON 잘린 이스케이프", "json", "{\"a\":\"\\", Scanner.SYNTAX_INVALID),
                Arguments.of("JSON 잘린 유니코드", "json", "{\"a\":\"\\u00", Scanner.SYNTAX_INVALID),
                Arguments.of("kv 쌍이 많다", "kv", rep("a=1 ", 1000), Scanner.TOO_MANY_FIELDS),
                Arguments.of("kv 키가 길다", "kv", rep("k", 300) + "=1", Scanner.FIELD_TOO_LONG),
                Arguments.of("kv 따옴표 값이 길다", "kv", "a=\"" + rep("v", 9000) + "\"", Scanner.FIELD_TOO_LONG),
                Arguments.of("kv 닫히지 않은 따옴표", "kv", "a=\"x\\", Scanner.SYNTAX_INVALID),
                Arguments.of("CEF 확장 쌍이 많다", "cef", "CEF:0|Clips|X|1|1|N|1|" + rep("a=1 ", 1000), Scanner.TOO_MANY_FIELDS),
                Arguments.of("CEF 확장 값이 길다", "cef", "CEF:0|Clips|X|1|1|N|1|a=" + rep("v ", 5000), Scanner.FIELD_TOO_LONG),
                Arguments.of("CEF 헤더 칸이 길다", "cef", "CEF:0|" + rep("v", 9000) + "|X|1|1|N|1|", Scanner.FIELD_TOO_LONG),
                Arguments.of("CEF 이스케이프만", "cef", "CEF:0|" + rep("\\", 5000), Scanner.TOO_FEW_FIELDS),
                Arguments.of("LEEF 속성이 많다", "leef", "LEEF:2.0|Clips|IPS|1.0|event||" + rep("a=1\t", 1000),
                        Scanner.TOO_MANY_FIELDS),
                Arguments.of("CSV 칸이 많다", "csv", rep("a,", 1000), Scanner.TOO_MANY_FIELDS),
                Arguments.of("CSV 따옴표 칸이 길다", "csv-quoted", "\"" + rep("v", 9000) + "\"", Scanner.FIELD_TOO_LONG),
                Arguments.of("SD 파라미터가 많다", "kv-5424", "<13>1 - - - - - [x" + rep(" a=\"1\"", 1000) + "] a=1",
                        Scanner.FRAMING_INVALID),
                Arguments.of("SD 이름이 길다", "kv-5424", "<13>1 - - - - - [" + rep("x", 40) + "] a=1", Scanner.FRAMING_INVALID),
                Arguments.of("5424 호스트가 길다", "kv-5424", "<13>1 - " + rep("h", 300) + " - - - - a=1",
                        Scanner.FRAMING_INVALID),
                Arguments.of("5424 SD 닫힘 없음", "kv-5424", "<13>1 - - - - - [x a=\"" + rep("\\\"", 3000),
                        Scanner.FRAMING_INVALID),
                Arguments.of("PRI 자릿수 초과", "kv-3164", "<0134>Dec  6 10:00:00 h a: b=1", Scanner.FRAMING_INVALID),
                Arguments.of("줄 상한", "kv-small", rep("a", 65), Scanner.LINE_TOO_LONG));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("adversarial")
    void adversarial(String name, String spec, String line, int reason) {
        FormatCorpus.GoldenSpec gs = FormatCorpus.specs().get(spec);
        byte[] b = line.getBytes(StandardCharsets.UTF_8);
        Scanner s = new Scanner();
        assertFalse(s.scan(b, 0, b.length, gs.spec()), "거절해야 한다");
        assertEquals(reason, s.reason(), "거절 이유");
    }

    /** 골든 사례를 모든 위치에서 잘라도 예외가 없고 위치가 버퍼 안이다. */
    @Test
    void truncationNeverThrows() {
        Map<String, FormatCorpus.GoldenSpec> specs = FormatCorpus.specs();
        Scanner s = new Scanner();
        for (FormatCorpus.Case c : FormatCorpus.cases()) {
            FormatCorpus.GoldenSpec gs = specs.get(c.spec());
            for (int cut = 0; cut <= c.line().length; cut++) {
                if (s.scan(c.line(), 0, cut, gs.spec())) {
                    FormatCorpus.render(s, gs, true); // 버퍼 밖 위치면 여기서 예외가 난다
                }
            }
        }
    }

    /** 형식별 대표 줄. Go scan_test.go benchLines와 같다. */
    static final List<String[]> BENCH = List.of(
            new String[]{"csv-5424", "csv-5424", "<134>1 2026-12-06T10:00:00.123Z fw01.example.com clipsfw 1234 TRAFFIC - "
                    + rep("1740734285`336ec3`NGFW`0``2101`192.0.2.10`198.51.100.5`40000`443`TCP`allow`", 6)},
            new String[]{"leef", "leef", "LEEF:2.0|Clips|IPS|1.0|event||"
                    + rep("src=192.0.2.1\tdst=198.51.100.2\tproto=TCP\tsev=3\tname=Port scan\t", 6)},
            new String[]{"cef", "cef", "<134>Dec  6 10:00:00 fw01 CEF:0|Clips|Firewall|1.0|100|Port scan detected|7|"
                    + rep("src=192.0.2.10 dst=198.51.100.5 spt=40000 dpt=22 msg=Port scan from host with spaces act=blocked ", 4)},
            new String[]{"kv", "kv", "<134>Dec  6 10:00:00 vpn01 vpnd[77]: "
                    + rep("user=alice action=login src=192.0.2.7 result=\"ok done\" note='single quoted' level=notice ", 5)},
            new String[]{"json", "json", "{\"user\":{\"name\":\"alice\",\"id\":42},\"src\":{\"ip\":\"192.0.2.1\",\"port\":443},"
                    + "\"dst\":{\"ip\":\"198.51.100.5\",\"port\":22},"
                    + "\"event\":{\"action\":\"login\",\"outcome\":\"success\",\"reason\":\"password accepted for user alice\"},"
                    + "\"tags\":[\"a\",\"b\",\"c\"],"
                    + "\"cloud\":{\"region\":\"kr-central-1\",\"account\":\"000000000000\"},"
                    + "\"http\":{\"method\":\"GET\",\"url\":\"https://example.com/a?b=c\",\"status\":200},"
                    + "\"msg\":\"line with \\\"escaped\\\" quotes and unicode \\u00e9\",\"score\":-1.5e3,\"ok\":true}"});

    private static final int WARMUP = 50_000;
    private static final int RUNS = 50_000;

    /**
     * 이벤트당 할당 0(AGENTS.md §5.6). ParseAllocationTest와 같은 방법(스레드 할당 바이트)으로 잰다. 형식별 ns/op·MB/s도
     * 찍는다 — 기능 확인용이고 성능 판정은 I 흐름이 정해진 환경에서 한다.
     */
    @Test
    void scanDoesNotAllocatePerEvent() {
        ThreadMXBean mx = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        long tid = Thread.currentThread().threadId();
        long probe = Long.MAX_VALUE;
        for (int i = 0; i < 10; i++) {
            long a = mx.getThreadAllocatedBytes(tid);
            probe = Math.min(probe, mx.getThreadAllocatedBytes(tid) - a);
        }
        Map<String, FormatCorpus.GoldenSpec> specs = FormatCorpus.specs();
        List<String> report = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        for (String[] b : BENCH) {
            byte[] line = b[2].getBytes(StandardCharsets.UTF_8);
            Spec spec = specs.get(b[1]).spec();
            Scanner s = new Scanner();
            assertTrue(s.scan(line, 0, line.length, spec) && !s.malformed(), b[0] + " 대표 줄이 그 형식으로 읽혀야 한다");
            for (int i = 0; i < WARMUP; i++) {
                s.scan(line, 0, line.length, spec);
            }
            long before = mx.getThreadAllocatedBytes(tid);
            long t0 = System.nanoTime();
            for (int i = 0; i < RUNS; i++) {
                s.scan(line, 0, line.length, spec);
            }
            long nanos = System.nanoTime() - t0;
            double perEvent = Math.max(0, mx.getThreadAllocatedBytes(tid) - before - probe) / (double) RUNS;
            report.add("%-9s %7.0f ns/op %8.2f MB/s %6.2f B/op".formatted(b[0], nanos / (double) RUNS,
                    line.length * (double) RUNS / nanos * 1e3, perEvent));
            if (perEvent >= 1.0) {
                failures.add(b[0] + " " + perEvent + " B/op");
            }
        }
        report.forEach(System.out::println);
        assertEquals(List.of(), failures, "이벤트당 할당이 0이어야 한다");
    }
}
