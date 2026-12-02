package dev.clipsplatform.data.ingest.parse;

/**
 * UTF-8 검사와 고치기. proto3 {@code string}은 올바른 UTF-8이어야 하고(Go {@code proto.Unmarshal}이 거절한다),
 * 장비 로그에는 깨진 바이트가 섞여 온다. Go 구현과 같은 규칙으로 깨진 바이트 하나를 U+FFFD(3바이트) 하나로 바꾼다
 * (Go {@code utf8.DecodeRune}이 잘못된 바이트마다 {@code (RuneError, 1)}을 돌려주는 것과 같다).
 *
 * <p>판정은 RFC 3629: 최단 형식, surrogate 금지, U+10FFFF 이하. 상태가 없어 스레드 안전하다.
 */
final class Utf8 {

    private static final byte[] REPLACEMENT = {(byte) 0xEF, (byte) 0xBF, (byte) 0xBD};

    private Utf8() {
    }

    /** {@code b[i]}에서 시작하는 올바른 UTF-8 문자의 길이. 잘못됐으면 0. */
    static int runeLength(byte[] b, int i, int end) {
        int c0 = b[i] & 0xff;
        if (c0 < 0x80) {
            return 1;
        }
        if (c0 < 0xC2) {
            return 0; // 이어지는 바이트로 시작하거나 과잉 길이(overlong) 2바이트
        }
        if (c0 < 0xE0) {
            return i + 1 < end && isCont(b[i + 1]) ? 2 : 0;
        }
        if (c0 < 0xF0) {
            if (i + 2 >= end) {
                return 0;
            }
            int c1 = b[i + 1] & 0xff;
            int lo = c0 == 0xE0 ? 0xA0 : 0x80; // 과잉 길이 금지
            int hi = c0 == 0xED ? 0x9F : 0xBF; // surrogate 금지
            return c1 >= lo && c1 <= hi && isCont(b[i + 2]) ? 3 : 0;
        }
        if (c0 < 0xF5) {
            if (i + 3 >= end) {
                return 0;
            }
            int c1 = b[i + 1] & 0xff;
            int lo = c0 == 0xF0 ? 0x90 : 0x80;
            int hi = c0 == 0xF4 ? 0x8F : 0xBF; // U+10FFFF 이하
            return c1 >= lo && c1 <= hi && isCont(b[i + 2]) && isCont(b[i + 3]) ? 4 : 0;
        }
        return 0;
    }

    private static boolean isCont(byte b) {
        return (b & 0xC0) == 0x80;
    }

    /** 고친 뒤의 길이. 올바르면 {@code len} 그대로다. */
    static int fixedLength(byte[] b, int off, int len) {
        int end = off + len;
        int n = 0;
        for (int i = off; i < end; ) {
            if (b[i] >= 0) { // ASCII 빠른 경로
                n++;
                i++;
                continue;
            }
            int r = runeLength(b, i, end);
            if (r == 0) {
                n += REPLACEMENT.length;
                i++;
            } else {
                n += r;
                i += r;
            }
        }
        return n;
    }

    /** 고쳐서 {@code out} 뒤에 붙인다. */
    static void appendFixed(ByteSink out, byte[] b, int off, int len) {
        int end = off + len;
        int run = off; // 아직 복사하지 않은 올바른 구간의 시작
        for (int i = off; i < end; ) {
            if (b[i] >= 0) {
                i++;
                continue;
            }
            int r = runeLength(b, i, end);
            if (r != 0) {
                i += r;
                continue;
            }
            out.put(b, run, i - run);
            out.put(REPLACEMENT, 0, REPLACEMENT.length);
            i++;
            run = i;
        }
        out.put(b, run, end - run);
    }
}
