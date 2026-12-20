package dev.clipsplatform.data.ingest.parse.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 형식 골든과 Go/Java 대조(작업 A10, docs/plan/tasks/A10.md §6).
 *
 * <ul>
 *   <li>expected.txt: 사례마다 결과. Go 테스트가 {@code -update}로 쓴 파일과 바이트 단위로 같아야 한다.
 *   <li>parity.txt: 사례를 같은 의사난수(xorshift64)로 변형한 줄들의 결과 해시(FNV-1a 64). 같아야 두 구현이 깨진 입력에서도
 *       같은 결과를 낸다는 뜻이다.
 * </ul>
 */
class FormatGoldenTest {

    /** Go golden_test.go의 parityPerCase·paritySeed·paritySpecial과 같다. */
    private static final int PARITY_PER_CASE = 24;
    private static final long PARITY_SEED = 0x9E3779B97F4A7C15L;
    private static final byte[] PARITY_SPECIAL = {'"', '\'', '\\', '=', '|', ' ', '{', '}', '[', ']', ':', ',', '\t', 0x00,
        '<', '>', '`', '^', 'u', '-'};

    @Test
    void expectedMatchesGo() {
        Map<String, FormatCorpus.GoldenSpec> specs = FormatCorpus.specs();
        List<FormatCorpus.Case> cases = FormatCorpus.cases();
        Scanner s = new Scanner();
        StringBuilder got = new StringBuilder();
        for (int i = 0; i < cases.size(); i++) {
            FormatCorpus.Case c = cases.get(i);
            FormatCorpus.GoldenSpec gs = specs.get(c.spec());
            boolean ok = s.scan(c.line(), 0, c.line().length, gs.spec());
            got.append("== ").append(i).append(' ').append(c.spec()).append(' ')
                    .append(FormatCorpus.quote(c.line(), 0, c.line().length)).append('\n');
            got.append(FormatCorpus.render(s, gs, ok));
        }
        compare("expected.txt", got.toString());
    }

    @Test
    void parityMatchesGo() {
        Map<String, FormatCorpus.GoldenSpec> specs = FormatCorpus.specs();
        Scanner s = new Scanner();
        long[] rnd = {PARITY_SEED};
        StringBuilder got = new StringBuilder();
        int n = 0;
        for (FormatCorpus.Case c : FormatCorpus.cases()) {
            FormatCorpus.GoldenSpec gs = specs.get(c.spec());
            for (int k = 0; k < PARITY_PER_CASE; k++) {
                byte[] line = mutate(c.line(), rnd);
                boolean ok = s.scan(line, 0, line.length, gs.spec());
                long h = fnv1a(FormatCorpus.render(s, gs, ok).getBytes(StandardCharsets.UTF_8));
                got.append(n).append(' ').append(c.spec()).append(' ').append(String.format("%016x", h)).append('\n');
                n++;
            }
        }
        compare("parity.txt", got.toString());
    }

    /** 줄의 앞쪽에 쓰레기를 둔 버퍼(off &gt; 0)로 읽어도 결과가 같아야 한다 — Java는 (배열, off, len)으로 받는다. */
    @Test
    void offsetDoesNotChangeResult() {
        Map<String, FormatCorpus.GoldenSpec> specs = FormatCorpus.specs();
        Scanner a = new Scanner();
        Scanner b = new Scanner();
        for (FormatCorpus.Case c : FormatCorpus.cases()) {
            FormatCorpus.GoldenSpec gs = specs.get(c.spec());
            byte[] padded = new byte[c.line().length + 13];
            Arrays.fill(padded, (byte) '|');
            System.arraycopy(c.line(), 0, padded, 7, c.line().length);
            boolean okA = a.scan(c.line(), 0, c.line().length, gs.spec());
            boolean okB = b.scan(padded, 7, c.line().length, gs.spec());
            assertEquals(FormatCorpus.render(a, gs, okA), FormatCorpus.render(b, gs, okB), c.spec());
        }
    }

    private static void compare(String file, String got) {
        List<String> want = FormatCorpus.read(file);
        List<String> have = List.of(got.split("\n", -1));
        for (int i = 0; i < Math.min(want.size(), have.size()); i++) {
            assertEquals(want.get(i), have.get(i), file + " 줄 " + (i + 1) + "이 Go 기대값과 다르다");
        }
        assertEquals(want.size(), have.size(), file + " 줄 수");
        assertTrue(have.size() > 100, file + "가 너무 짧다");
    }

    private static long next(long[] x) {
        long v = x[0];
        v ^= v << 13;
        v ^= v >>> 7;
        v ^= v << 17;
        x[0] = v;
        return v;
    }

    private static int mod(long v, int n) {
        return (int) Long.remainderUnsigned(v, n);
    }

    /** Go mutate와 같다: 1~3번 자르기·바꾸기·끼워 넣기·지우기. */
    private static byte[] mutate(byte[] line, long[] rnd) {
        byte[] out = line.clone();
        int len = out.length;
        int ops = 1 + mod(next(rnd), 3);
        for (int k = 0; k < ops; k++) {
            if (len == 0) {
                out = new byte[]{PARITY_SPECIAL[mod(next(rnd), PARITY_SPECIAL.length)]};
                len = 1;
                continue;
            }
            int at = mod(next(rnd), len);
            switch (mod(next(rnd), 4)) {
                case 0 -> len = at;
                case 1 -> out[at] = (byte) next(rnd);
                case 2 -> {
                    byte c = PARITY_SPECIAL[mod(next(rnd), PARITY_SPECIAL.length)];
                    byte[] grown = new byte[len + 1];
                    System.arraycopy(out, 0, grown, 0, at);
                    grown[at] = c;
                    System.arraycopy(out, at, grown, at + 1, len - at);
                    out = grown;
                    len++;
                }
                default -> {
                    System.arraycopy(out, at + 1, out, at, len - at - 1);
                    len--;
                }
            }
            out = Arrays.copyOf(out, len);
        }
        return out;
    }

    private static long fnv1a(byte[] b) {
        long h = 0xcbf29ce484222325L;
        for (byte x : b) {
            h ^= x & 0xff;
            h *= 0x100000001b3L;
        }
        return h;
    }
}
