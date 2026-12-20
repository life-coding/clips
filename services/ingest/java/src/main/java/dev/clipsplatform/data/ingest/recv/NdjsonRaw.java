package dev.clipsplatform.data.ingest.recv;

import dev.clipsplatform.data.ingest.parse.ByteSink;

/**
 * NDJSON 한 줄(IngestLine, spec/openapi/ingest.yaml)에서 최상위 멤버 "raw"의 문자열 값을 풀어 꺼낸다.
 *
 * <p>왜 JSON 라이브러리로 객체에 풀지 않는가: 줄마다 문자열·맵을 만든다. 여기서는 문법만 검사한 뒤(재귀·할당 없음)
 * 최상위 멤버를 건너뛰며 "raw"만 찾아 재사용 버퍼에 푼다. 모르는 멤버는 무시한다. 장비·테넌트 멤버(tenant_id 등)는
 * 읽지 않는다 — 위조할 수 있다. 같은 키가 둘이면 마지막 값을 쓴다. Go 구현({@code recv/ndjson.go})과 같은 규칙이다.
 *
 * <p>상태가 없어 스레드 안전하다.
 */
final class NdjsonRaw {

    static final String INVALID_JSON = "invalid_json";
    static final String NOT_AN_OBJECT = "not_an_object";
    static final String RAW_MISSING = "raw_missing";
    static final String RAW_NOT_STRING = "raw_not_string";
    static final String RAW_EMPTY = "raw_empty";
    static final String LINE_TOO_LONG = "line_too_long";

    /** 중첩 깊이 상한. Go encoding/json 스캐너와 같은 값이다. */
    static final int MAX_DEPTH = 10_000;

    private NdjsonRaw() {
    }

    /**
     * {@code line[off, off+len)}의 raw 값을 {@code dst} 뒤에 붙인다.
     *
     * @return 거절 사유. 받았으면 null(핫패스라 Optional을 만들지 않는다)
     */
    static String extract(ByteSink dst, byte[] line, int off, int len) {
        int end = off + len;
        if (!valid(line, off, end)) {
            return INVALID_JSON;
        }
        int i = skipWs(line, off, end);
        if (line[i] != '{') {
            return NOT_AN_OBJECT;
        }
        i = skipWs(line, i + 1, end);
        int rawStart = -1;
        int rawEnd = -1;
        while (i < end && line[i] != '}') {
            int keyStart = i;
            i = skipString(line, i, end);
            boolean isRaw = keyIsRaw(line, keyStart + 1, i - 1);
            i = skipWs(line, i, end);
            i = skipWs(line, i + 1, end); // ':'
            int valStart = i;
            i = skipValue(line, i, end);
            if (isRaw) {
                rawStart = valStart;
                rawEnd = i;
            }
            i = skipWs(line, i, end);
            if (i < end && line[i] == ',') {
                i = skipWs(line, i + 1, end);
            }
        }
        if (rawStart < 0) {
            return RAW_MISSING;
        }
        if (line[rawStart] != '"') {
            return RAW_NOT_STRING;
        }
        int before = dst.length();
        unescape(dst, line, rawStart + 1, rawEnd - 1);
        return dst.length() == before ? RAW_EMPTY : null;
    }

    /** 키 원문(따옴표 안)이 "raw"인가. 이스케이프된 키("raw")도 같은 키다. */
    private static boolean keyIsRaw(byte[] b, int s, int e) {
        if (e - s == 3) {
            return b[s] == 'r' && b[s + 1] == 'a' && b[s + 2] == 'w';
        }
        if (e - s > 3 * 6) { // "raw"를 전부 \\uXXXX로 써도 18바이트다
            return false;
        }
        ByteSink tmp = new ByteSink(32); // 드문 경로(이스케이프된 키)라 할당을 허용한다
        unescape(tmp, b, s, e);
        byte[] a = tmp.array();
        return tmp.length() == 3 && a[0] == 'r' && a[1] == 'a' && a[2] == 'w';
    }

    private static int skipWs(byte[] b, int i, int end) {
        while (i < end && (b[i] == ' ' || b[i] == '\t' || b[i] == '\n' || b[i] == '\r')) {
            i++;
        }
        return i;
    }

    /** b[i]의 '"'에서 시작한 문자열 끝 다음 위치. 검사를 통과한 입력만 받는다. */
    private static int skipString(byte[] b, int i, int end) {
        for (i++; i < end; i++) {
            if (b[i] == '\\') {
                i++;
            } else if (b[i] == '"') {
                return i + 1;
            }
        }
        return i;
    }

    /** 값 하나를 건너뛴다. 객체·배열은 깊이를 세며 반복으로 돈다(입력이 재귀 깊이를 정하지 않는다). */
    private static int skipValue(byte[] b, int i, int end) {
        if (b[i] == '"') {
            return skipString(b, i, end);
        }
        if (b[i] == '{' || b[i] == '[') {
            int depth = 0;
            while (i < end) {
                byte c = b[i];
                if (c == '"') {
                    i = skipString(b, i, end);
                    continue;
                }
                if (c == '{' || c == '[') {
                    depth++;
                } else if (c == '}' || c == ']') {
                    depth--;
                    if (depth == 0) {
                        return i + 1;
                    }
                }
                i++;
            }
            return i;
        }
        while (i < end && !isValueEnd(b[i])) { // 숫자·true·false·null
            i++;
        }
        return i;
    }

    private static boolean isValueEnd(byte c) {
        return c == ',' || c == '}' || c == ']' || c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

    /**
     * JSON 문자열 본문(따옴표 제외)을 풀어 붙인다. 검사를 통과한 입력만 받는다. 짝이 맞지 않는 서로게이트는 U+FFFD로
     * 바꾼다(Go encoding/json과 같다). 이스케이프가 아닌 바이트는 그대로 옮긴다.
     */
    static void unescape(ByteSink dst, byte[] s, int from, int to) {
        int i = from;
        int run = from;
        while (i < to) {
            if (s[i] != '\\') {
                i++;
                continue;
            }
            dst.put(s, run, i - run);
            if (i + 1 >= to) {
                return;
            }
            byte e = s[i + 1];
            int consumed = 2;
            switch (e) {
                case '"', '\\', '/' -> putByte(dst, e);
                case 'b' -> putByte(dst, (byte) '\b');
                case 'f' -> putByte(dst, (byte) '\f');
                case 'n' -> putByte(dst, (byte) '\n');
                case 'r' -> putByte(dst, (byte) '\r');
                case 't' -> putByte(dst, (byte) '\t');
                case 'u' -> consumed = decodeU(dst, s, i, to);
                default -> {
                    // 검사를 통과했으므로 오지 않는다
                }
            }
            i += consumed;
            run = i;
        }
        dst.put(s, run, to - run);
    }

    private static void putByte(ByteSink dst, byte b) {
        int at = dst.grow(1);
        dst.array()[at] = b;
    }

    /** \\uXXXX(서로게이트 쌍이면 \\uXXXX\\uXXXX)를 UTF-8로 붙이고 읽은 바이트 수를 돌려준다. */
    private static int decodeU(ByteSink dst, byte[] s, int i, int to) {
        int r1 = hex4(s, i, to);
        if (r1 < 0) {
            putRune(dst, 0xFFFD);
            return 2;
        }
        if (r1 >= 0xD800 && r1 < 0xE000) {
            if (r1 < 0xDC00 && i + 12 <= to && s[i + 6] == '\\' && s[i + 7] == 'u') {
                int r2 = hex4(s, i + 6, to);
                if (r2 >= 0xDC00 && r2 < 0xE000) {
                    putRune(dst, 0x10000 + ((r1 - 0xD800) << 10) + (r2 - 0xDC00));
                    return 12;
                }
            }
            putRune(dst, 0xFFFD);
            return 6;
        }
        putRune(dst, r1);
        return 6;
    }

    private static int hex4(byte[] s, int i, int to) {
        if (i + 6 > to) {
            return -1;
        }
        int r = 0;
        for (int k = i + 2; k < i + 6; k++) {
            byte c = s[k];
            int d;
            if (c >= '0' && c <= '9') {
                d = c - '0';
            } else if (c >= 'a' && c <= 'f') {
                d = c - 'a' + 10;
            } else if (c >= 'A' && c <= 'F') {
                d = c - 'A' + 10;
            } else {
                return -1;
            }
            r = (r << 4) | d;
        }
        return r;
    }

    private static void putRune(ByteSink dst, int cp) {
        if (cp < 0x80) {
            putByte(dst, (byte) cp);
        } else if (cp < 0x800) {
            putByte(dst, (byte) (0xC0 | (cp >> 6)));
            putByte(dst, (byte) (0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            putByte(dst, (byte) (0xE0 | (cp >> 12)));
            putByte(dst, (byte) (0x80 | ((cp >> 6) & 0x3F)));
            putByte(dst, (byte) (0x80 | (cp & 0x3F)));
        } else {
            putByte(dst, (byte) (0xF0 | (cp >> 18)));
            putByte(dst, (byte) (0x80 | ((cp >> 12) & 0x3F)));
            putByte(dst, (byte) (0x80 | ((cp >> 6) & 0x3F)));
            putByte(dst, (byte) (0x80 | (cp & 0x3F)));
        }
    }

    // --- 문법 검사 (Go json.Valid와 같은 판정: 문자열 안 제어문자 금지, UTF-8은 검사하지 않는다) ----------------

    /** 문서 하나가 올바른 JSON인가. 재귀 없이 깊이 표지로 돈다. */
    static boolean valid(byte[] b, int off, int end) {
        // 깊이마다 '{'(true) 또는 '['(false). 상한까지만 쓴다.
        boolean[] stack = null;
        int depth = 0;
        int i = skipWs(b, off, end);
        // 상태: 값을 기대하는가(value), 객체 키를 기대하는가(key)
        final int expectValue = 0;
        final int expectKeyOrEnd = 1;
        final int expectKey = 2;
        final int afterValue = 3;
        final int expectValueOrEnd = 4;
        int state = expectValue;
        while (true) {
            switch (state) {
                case expectValue, expectValueOrEnd -> {
                    if (i >= end) {
                        return false;
                    }
                    byte c = b[i];
                    if (state == expectValueOrEnd && c == ']') {
                        i++;
                        depth--;
                        state = afterValue;
                        break;
                    }
                    if (c == '{' || c == '[') {
                        if (depth >= MAX_DEPTH) {
                            return false;
                        }
                        if (stack == null) {
                            stack = new boolean[64];
                        } else if (depth == stack.length) {
                            stack = java.util.Arrays.copyOf(stack, Math.min(MAX_DEPTH, stack.length * 2));
                        }
                        stack[depth++] = c == '{';
                        i = skipWs(b, i + 1, end);
                        state = c == '{' ? expectKeyOrEnd : expectValueOrEnd;
                        break;
                    }
                    int next = scalar(b, i, end);
                    if (next < 0) {
                        return false;
                    }
                    i = next;
                    state = afterValue;
                }
                case expectKeyOrEnd, expectKey -> {
                    if (i >= end) {
                        return false;
                    }
                    if (state == expectKeyOrEnd && b[i] == '}') {
                        i++;
                        depth--;
                        state = afterValue;
                        break;
                    }
                    if (b[i] != '"') {
                        return false;
                    }
                    int next = string(b, i, end);
                    if (next < 0) {
                        return false;
                    }
                    i = skipWs(b, next, end);
                    if (i >= end || b[i] != ':') {
                        return false;
                    }
                    i = skipWs(b, i + 1, end);
                    state = expectValue;
                }
                default -> { // afterValue
                    i = skipWs(b, i, end);
                    if (depth == 0) {
                        return i == end;
                    }
                    if (i >= end) {
                        return false;
                    }
                    boolean inObject = stack[depth - 1];
                    byte c = b[i];
                    if (c == ',') {
                        i = skipWs(b, i + 1, end);
                        state = inObject ? expectKey : expectValue;
                    } else if (c == (inObject ? '}' : ']')) {
                        i++;
                        depth--;
                    } else {
                        return false;
                    }
                }
            }
            if (state != afterValue) {
                i = skipWs(b, i, end);
            }
        }
    }

    /** 스칼라 값 하나(문자열·수·true·false·null)의 끝 다음 위치. 틀리면 -1. */
    private static int scalar(byte[] b, int i, int end) {
        byte c = b[i];
        if (c == '"') {
            return string(b, i, end);
        }
        if (c == 't') {
            return literal(b, i, end, "true");
        }
        if (c == 'f') {
            return literal(b, i, end, "false");
        }
        if (c == 'n') {
            return literal(b, i, end, "null");
        }
        return number(b, i, end);
    }

    private static int literal(byte[] b, int i, int end, String word) {
        if (end - i < word.length()) {
            return -1;
        }
        for (int k = 0; k < word.length(); k++) {
            if (b[i + k] != word.charAt(k)) {
                return -1;
            }
        }
        return i + word.length();
    }

    private static int string(byte[] b, int i, int end) {
        for (i++; i < end; i++) {
            int c = b[i] & 0xff;
            if (c == '"') {
                return i + 1;
            }
            if (c < 0x20) {
                return -1;
            }
            if (c == '\\') {
                if (i + 1 >= end) {
                    return -1;
                }
                byte e = b[i + 1];
                if (e == 'u') {
                    if (hex4(b, i, end) < 0) {
                        return -1;
                    }
                    i += 5;
                } else if (e == '"' || e == '\\' || e == '/' || e == 'b' || e == 'f' || e == 'n' || e == 'r'
                        || e == 't') {
                    i++;
                } else {
                    return -1;
                }
            }
        }
        return -1;
    }

    private static int number(byte[] b, int i, int end) {
        if (i < end && b[i] == '-') {
            i++;
        }
        if (i >= end) {
            return -1;
        }
        if (b[i] == '0') {
            i++;
        } else if (b[i] >= '1' && b[i] <= '9') {
            while (i < end && b[i] >= '0' && b[i] <= '9') {
                i++;
            }
        } else {
            return -1;
        }
        if (i < end && b[i] == '.') {
            i++;
            int f = i;
            while (i < end && b[i] >= '0' && b[i] <= '9') {
                i++;
            }
            if (i == f) {
                return -1;
            }
        }
        if (i < end && (b[i] == 'e' || b[i] == 'E')) {
            i++;
            if (i < end && (b[i] == '+' || b[i] == '-')) {
                i++;
            }
            int f = i;
            while (i < end && b[i] >= '0' && b[i] <= '9') {
                i++;
            }
            if (i == f) {
                return -1;
            }
        }
        return i;
    }
}
