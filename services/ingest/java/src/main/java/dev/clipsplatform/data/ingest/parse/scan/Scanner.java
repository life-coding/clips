package dev.clipsplatform.data.ingest.parse.scan;

import dev.clipsplatform.data.schema.Parsers;
import java.util.Arrays;

/**
 * 줄 하나를 파서 정의의 봉투(syslog RFC 5424·3164)와 본문(CSV·LEEF·CEF·kv·JSON)으로 가른다(작업 A10).
 *
 * <p>모듈·칸 표를 모른다. 결과는 자리 칸(CSV 칸 번호) 목록과 이름 칸((이름, 값)) 목록뿐이다. Go
 * {@code internal/parse/scan}과 <b>같은 결과</b>를 낸다 — 두 구현은 schema/golden/formats의 같은 기대값(expected.txt)과
 * 변형 말뭉치 해시(parity.txt)로 대조한다. 의미와 상한의 설명은 Go 쪽 주석과 docs/plan/tasks/A10.md에 있다.
 *
 * <p>위치: 모든 위치는 줄 시작 기준의 상대 위치다. [줄 | 작업 버퍼]를 이은 가상 버퍼 위치이고, 이스케이프를 풀거나
 * 제어문자를 지운 값이 처음 생기면 줄을 작업 버퍼 앞에 한 번 복사한 뒤 그 뒤에 붙인다(그 전의 위치가 그대로 유효하다).
 * 그래서 값의 바이트는 {@link #array()}의 {@code base() + 위치}에 있다. Go와 위치 값이 같다.
 *
 * <p>데이터 경로 규칙(AGENTS.md §5.6): 정규식 없음, 이벤트마다 할당 없음(배열은 처음 몇 건에서 자란 뒤 재사용),
 * 입력은 적대적이다 — 모든 루프는 앞으로만 가고 칸 수·길이·이름·깊이에 상한이 있다.
 *
 * <p>스레드 안전: 아니다. 파싱 스레드마다 하나씩 둔다. 결과는 다음 {@link #scan} 전까지만 유효하다.
 */
public final class Scanner {

    // 거절 이유(Parsers.RejectReason 순서, 이름은 parse-rules.json).
    public static final int EMPTY_LINE = Parsers.RejectReason.EMPTY_LINE.ordinal();
    public static final int LINE_TOO_LONG = Parsers.RejectReason.LINE_TOO_LONG.ordinal();
    public static final int TOO_FEW_FIELDS = Parsers.RejectReason.TOO_FEW_FIELDS.ordinal();
    public static final int TOO_MANY_FIELDS = Parsers.RejectReason.TOO_MANY_FIELDS.ordinal();
    public static final int FIELD_TOO_LONG = Parsers.RejectReason.FIELD_TOO_LONG.ordinal();
    public static final int FRAMING_INVALID = Parsers.RejectReason.FRAMING_INVALID.ordinal();
    public static final int SYNTAX_INVALID = Parsers.RejectReason.SYNTAX_INVALID.ordinal();
    public static final int NESTING_TOO_DEEP = Parsers.RejectReason.NESTING_TOO_DEEP.ordinal();

    // 봉투 칸의 정적 번호(Parsers.ENVELOPE_FIELDS 인덱스). 헤더 칸의 정적 번호는 NUM_ENVELOPE부터다.
    public static final int ENV_PRI = 0;
    public static final int ENV_FACILITY = 1;
    public static final int ENV_SEVERITY = 2;
    public static final int ENV_VERSION = 3;
    public static final int ENV_TIMESTAMP = 4;
    public static final int ENV_HOSTNAME = 5;
    public static final int ENV_APP_NAME = 6;
    public static final int ENV_PROCID = 7;
    public static final int ENV_MSGID = 8;
    public static final int NUM_ENVELOPE = 9;

    /** 동적 이름 상한. spec/openapi/log-onboarding.yaml SourceField.name의 maxLength. */
    public static final int MAX_NAME_BYTES = 256;

    // RFC 5424 §6 칸 길이(TIMESTAMP는 소수 자릿수가 긴 장비 때문에 64), RFC 3164 TAG는 48(5424 APP-NAME).
    private static final int MAX_TIMESTAMP = 64;
    private static final int MAX_HOSTNAME = 255;
    private static final int MAX_APP_NAME = 48;
    private static final int MAX_PROCID = 128;
    private static final int MAX_MSGID = 32;
    private static final int MAX_SD_NAME = 32;
    private static final int MAX_TAG = 48;
    /** PRI 상한(RFC 5424 §6.2.1: facility 23 * 8 + severity 7). */
    private static final int MAX_PRI = 191;

    private static final byte[] LEEF_MAGIC = {'L', 'E', 'E', 'F', ':'};
    private static final byte[] CEF_MAGIC = {'C', 'E', 'F', ':'};
    private static final byte[] SD_PREFIX = "syslog.sd.".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private static final byte[] MONTHS = "JanFebMarAprMayJunJulAugSepOctNovDec"
            .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private static final byte[] ISO_SHAPE = "dddd-dd-ddTdd:dd:dd".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    /** control_char_policy가 지우는 C0 제어문자. Tab·LF·CR은 남긴다. */
    private static final boolean[] CONTROL = new boolean[256];

    static {
        for (int b = 0; b < 0x20; b++) {
            CONTROL[b] = b != 0x09 && b != 0x0A && b != 0x0D;
        }
    }

    // --- 결과 ---
    private int posCount;
    private int[] posS = new int[256];
    private int[] posE = new int[256];
    private int namedCount;
    private int[] nStatic = new int[256];
    private int[] nKeyS = new int[256];
    private int[] nKeyE = new int[256];
    private int[] nValS = new int[256];
    private int[] nValE = new int[256];
    private int sanitized;
    private boolean malformed;
    private int bodyStart;

    // --- 작업 상태 ---
    private byte[] line;
    private int off;
    private int len;
    /** 줄을 작업 버퍼에 복사했는가. 복사했으면 값은 work에 있다. */
    private boolean copied;
    private byte[] work = new byte[4 << 10];
    private int workLen;
    private int fields;
    private boolean dirty;
    private int reason;
    // JSON 깊이 스택. 깊이는 정의의 max_depth(≤32)까지만 쌓는다.
    private final boolean[] stArray = new boolean[33];
    private final boolean[] stSkip = new boolean[33];
    private final int[] stPathLen = new int[33];
    private final int[] stIndex = new int[33];
    private int depth;
    // 부모 경로(≤ MAX_NAME_BYTES) + '.' + 키 원문(≤ MAX_NAME_BYTES)이 들어가는 크기. 이스케이프를 풀면 길이가 줄기만
    // 하므로 넘칠 일이 없고, 상한 검사(field_too_long)는 Go와 같은 자리에서 한다.
    private final byte[] path = new byte[2 * MAX_NAME_BYTES + 8];
    private int pathLen;

    // ===== 결과 접근 ===========================================================================

    /** 거절 이유. {@link #scan}이 false일 때만 뜻이 있다. */
    public int reason() {
        return reason;
    }

    /** delimited 칸 수. */
    public int posCount() {
        return posCount;
    }

    /** delimited 칸 i의 시작(상대 위치). */
    public int posStart(int i) {
        return posS[i];
    }

    /** delimited 칸 i의 끝(상대 위치). */
    public int posEnd(int i) {
        return posE[i];
    }

    /** 이름 칸 수. */
    public int namedCount() {
        return namedCount;
    }

    /** 이름 칸 i의 정적 번호. 동적 이름이면 -1. */
    public int namedStatic(int i) {
        return nStatic[i];
    }

    public int keyStart(int i) {
        return nKeyS[i];
    }

    public int keyEnd(int i) {
        return nKeyE[i];
    }

    public int valStart(int i) {
        return nValS[i];
    }

    public int valEnd(int i) {
        return nValE[i];
    }

    /** 값에서 지운 제어문자 수. */
    public int sanitized() {
        return sanitized;
    }

    /** 거절할 정도는 아니지만 형식에 맞지 않는 토막이 있었다('='가 없는 쌍, 빈 키 등). */
    public boolean malformed() {
        return malformed;
    }

    /** 본문이 시작하는 줄 안 상대 위치. */
    public int bodyStart() {
        return bodyStart;
    }

    /**
     * 값 바이트가 있는 배열. 상대 위치 p의 바이트는 {@code array()[base() + p]}다. 복사하지 않고 가리킨다(AGENTS.md §5.6) —
     * 호출자는 다음 scan 전까지만 읽고 고치지 않는다.
     */
    public byte[] array() {
        return copied ? work : line;
    }

    /** {@link #array()}에서 상대 위치 0의 자리. */
    public int base() {
        return copied ? 0 : off;
    }

    /** 이름 칸 i의 동적 이름이 key와 같은가. */
    public boolean keyEquals(int i, byte[] key) {
        int s = nKeyS[i];
        int e = nKeyE[i];
        if (nStatic[i] >= 0 || e - s != key.length) {
            return false;
        }
        byte[] a = array();
        int b = base();
        for (int k = 0; k < key.length; k++) {
            if (a[b + s + k] != key[k]) {
                return false;
            }
        }
        return true;
    }

    // ===== 진입점 ==============================================================================

    /**
     * {@code line[off, off+len)}을 spec대로 가른다. 거절이면 false이고 이유는 {@link #reason()}. 줄은 다음 scan 전까지
     * 바뀌면 안 된다(값이 줄을 가리킨다). 검사 순서는 Go와 같다: 줄 길이 → 빈 줄 → 봉투 → 본문 → 칸 수 하한.
     */
    @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(value = "EI_EXPOSE_REP2",
            justification = "줄을 복사하지 않고 가리키는 것이 설계다(AGENTS.md §5.6). 다음 scan 전까지만 쓴다")
    public boolean scan(byte[] line, int off, int len, Spec sp) {
        this.line = line;
        this.off = off;
        this.len = len;
        posCount = 0;
        namedCount = 0;
        sanitized = 0;
        malformed = false;
        bodyStart = 0;
        copied = false;
        workLen = 0;
        fields = 0;
        reason = 0;
        if (len > sp.maxLineBytes) {
            return reject(LINE_TOO_LONG);
        }
        if (isBlank()) {
            return reject(EMPTY_LINE);
        }
        dirty = false;
        for (int i = 0; i < len; i++) {
            if (CONTROL[line[off + i] & 0xff]) {
                dirty = true;
                break;
            }
        }
        if (!envelope(sp)) {
            return false;
        }
        boolean ok = switch (sp.body) {
            case Spec.BODY_DELIMITED -> delimited(sp);
            case Spec.BODY_LEEF -> leef(sp);
            case Spec.BODY_CEF -> cef(sp);
            case Spec.BODY_KV -> kv(sp);
            case Spec.BODY_JSON -> json(sp);
            default -> reject(FRAMING_INVALID);
        };
        if (!ok) {
            return false;
        }
        if (dirty) {
            sanitize();
        }
        return true;
    }

    private boolean reject(int why) {
        reason = why;
        return false;
    }

    private boolean isBlank() {
        for (int i = 0; i < len; i++) {
            byte b = line[off + i];
            if (b != ' ' && b != '\t' && b != '\r' && b != '\n') {
                return false;
            }
        }
        return true;
    }

    // ===== 공통 도우미 =========================================================================

    /** 줄의 상대 위치 p 바이트(0 ≤ p &lt; len). */
    private byte at(int p) {
        return line[off + p];
    }

    private static boolean isDigit(byte b) {
        return b >= '0' && b <= '9';
    }

    private boolean hasPrefix(int p, byte[] prefix) {
        if (p < 0 || p + prefix.length > len) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (at(p + i) != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private int indexOf(byte c, int from, int to) {
        for (int i = from; i < to; i++) {
            if (at(i) == c) {
                return i;
            }
        }
        return -1;
    }

    private void ensureCopied() {
        if (copied) {
            return;
        }
        ensureWork(len);
        System.arraycopy(line, off, work, 0, len);
        workLen = len;
        copied = true;
    }

    private void ensureWork(int extra) {
        if (workLen + extra > work.length) {
            work = Arrays.copyOf(work, Math.max(work.length * 2, workLen + extra));
        }
    }

    /** 작업 버퍼에 바이트 하나를 붙인다. 부르기 전에 {@link #ensureCopied()}. */
    private void put(byte b) {
        ensureWork(1);
        work[workLen++] = b;
    }

    /** 가상 버퍼의 상대 위치 p 바이트. */
    private byte virt(int p) {
        return copied ? work[p] : line[off + p];
    }

    private void addStatic(int id, int s, int e) {
        ensureNamed();
        nStatic[namedCount] = id;
        nKeyS[namedCount] = -1;
        nKeyE[namedCount] = -1;
        nValS[namedCount] = s;
        nValE[namedCount] = e;
        namedCount++;
    }

    /** 칸 상한을 넘으면 false. */
    private boolean addDynamic(int ks, int ke, int vs, int ve, Spec sp) {
        fields++;
        if (fields > sp.maxFields) {
            return false;
        }
        ensureNamed();
        nStatic[namedCount] = -1;
        nKeyS[namedCount] = ks;
        nKeyE[namedCount] = ke;
        nValS[namedCount] = vs;
        nValE[namedCount] = ve;
        namedCount++;
        return true;
    }

    private void ensureNamed() {
        if (namedCount == nStatic.length) {
            int n = nStatic.length * 2;
            nStatic = Arrays.copyOf(nStatic, n);
            nKeyS = Arrays.copyOf(nKeyS, n);
            nKeyE = Arrays.copyOf(nKeyE, n);
            nValS = Arrays.copyOf(nValS, n);
            nValE = Arrays.copyOf(nValE, n);
        }
    }

    private void addPos(int s, int e) {
        if (posCount == posS.length) {
            posS = Arrays.copyOf(posS, posCount * 2);
            posE = Arrays.copyOf(posE, posCount * 2);
        }
        posS[posCount] = s;
        posE[posCount] = e;
        posCount++;
    }

    /** 10진수를 작업 버퍼에 쓰고 시작 위치를 돌려준다. 끝은 {@link #workLen}. */
    private int appendUint(int v) {
        ensureCopied();
        int start = workLen;
        // 할당 없이 쓰려고 자릿수를 먼저 센다.
        int n = 1;
        for (int t = v; t >= 10; t /= 10) {
            n++;
        }
        ensureWork(n);
        for (int i = n - 1, t = v; i >= 0; i--, t /= 10) {
            work[start + i] = (byte) ('0' + t % 10);
        }
        workLen += n;
        return start;
    }

    /** 제어문자가 든 값·동적 이름을 지운 사본으로 바꾼다. 줄에 제어문자가 있을 때만 부른다. */
    private void sanitize() {
        for (int i = 0; i < posCount; i++) {
            int s = cleanedStart(posS[i], posE[i]);
            if (s >= 0) {
                posS[i] = s;
                posE[i] = workLen;
            }
        }
        for (int i = 0; i < namedCount; i++) {
            int s = cleanedStart(nValS[i], nValE[i]);
            if (s >= 0) {
                nValS[i] = s;
                nValE[i] = workLen;
            }
            if (nStatic[i] < 0) {
                s = cleanedStart(nKeyS[i], nKeyE[i]);
                if (s >= 0) {
                    nKeyS[i] = s;
                    nKeyE[i] = workLen;
                }
            }
        }
    }

    /** 제어문자가 있으면 지운 사본을 작업 버퍼 끝에 쓰고 그 시작을 돌려준다(끝은 workLen). 없으면 -1. */
    private int cleanedStart(int s, int e) {
        if (s < 0 || e <= s) {
            return -1;
        }
        boolean has = false;
        for (int i = s; i < e; i++) {
            if (CONTROL[virt(i) & 0xff]) {
                has = true;
                break;
            }
        }
        if (!has) {
            return -1;
        }
        ensureCopied();
        ensureWork(e - s);
        int start = workLen;
        for (int i = s; i < e; i++) {
            byte c = work[i];
            if (CONTROL[c & 0xff]) {
                sanitized++;
                continue;
            }
            work[workLen++] = c;
        }
        return start;
    }

    // ===== 봉투 ================================================================================

    private boolean envelope(Spec sp) {
        boolean ok;
        switch (sp.framing) {
            case Spec.FRAMING_NONE -> {
                return true;
            }
            case Spec.FRAMING_SYSLOG_RFC5424 -> ok = rfc5424(sp);
            case Spec.FRAMING_SYSLOG_RFC3164 -> ok = rfc3164(sp);
            case Spec.FRAMING_SYSLOG -> ok = looksLike5424() ? rfc5424(sp) : rfc3164(sp);
            default -> ok = false;
        }
        if (ok) {
            return true;
        }
        if (sp.framingRequired) {
            return reject(FRAMING_INVALID);
        }
        // 봉투가 없어도 되는 정의다. 읽다 만 봉투 값을 버리고 줄 전체를 본문으로 본다.
        namedCount = 0;
        copied = false;
        workLen = 0;
        fields = 0;
        bodyStart = 0;
        return true;
    }

    /** '&lt;' 1~3자리 '&gt;'. 성공하면 '&gt;' 다음 위치, 실패하면 -1. 값은 {@link #pri}. */
    private int parsePri() {
        if (len < 3 || at(0) != '<') {
            return -1;
        }
        int v = 0;
        int i = 1;
        while (i < len && i <= 3 && isDigit(at(i))) {
            v = v * 10 + (at(i) - '0');
            i++;
        }
        if (i == 1 || i >= len || at(i) != '>' || v > MAX_PRI) {
            return -1;
        }
        pri = v;
        return i + 1;
    }

    private int pri;

    private boolean looksLike5424() {
        int p = parsePri();
        if (p < 0) {
            return false;
        }
        if (p < len && isDigit(at(p))) {
            if (p + 1 < len && at(p + 1) == ' ') {
                return true;
            }
            return p + 2 < len && isDigit(at(p + 1)) && at(p + 2) == ' ';
        }
        return false;
    }

    private void emitPri(int end) {
        addStatic(ENV_PRI, 1, end - 1);
        int s = appendUint(pri / 8);
        addStatic(ENV_FACILITY, s, workLen);
        s = appendUint(pri % 8);
        addStatic(ENV_SEVERITY, s, workLen);
    }

    private static final int[] HEADER_IDS = {ENV_TIMESTAMP, ENV_HOSTNAME, ENV_APP_NAME, ENV_PROCID, ENV_MSGID};
    private static final int[] HEADER_LIMITS = {MAX_TIMESTAMP, MAX_HOSTNAME, MAX_APP_NAME, MAX_PROCID, MAX_MSGID};

    private boolean rfc5424(Spec sp) {
        int p = parsePri();
        if (p < 0) {
            return false;
        }
        emitPri(p);
        int v0 = p;
        while (p < len && p - v0 < 2 && isDigit(at(p))) {
            p++;
        }
        if (p == v0 || at(v0) == '0' || p >= len || at(p) != ' ') {
            return false;
        }
        addStatic(ENV_VERSION, v0, p);
        p++;
        for (int k = 0; k < HEADER_IDS.length; k++) {
            int start = p;
            while (p < len && at(p) != ' ') {
                p++;
            }
            if (p == start || p >= len || p - start > HEADER_LIMITS[k]) {
                return false;
            }
            if (p - start != 1 || at(start) != '-') {
                addStatic(HEADER_IDS[k], start, p);
            }
            p++;
        }
        if (p >= len) {
            return false;
        }
        if (at(p) == '-') {
            p++;
        } else if (at(p) == '[') {
            p = structuredData(p, sp);
            if (p < 0) {
                return false;
            }
        } else {
            return false;
        }
        if (p == len) {
            bodyStart = len;
            return true;
        }
        if (at(p) != ' ') {
            return false;
        }
        p++;
        if (p + 3 <= len && at(p) == (byte) 0xEF && at(p + 1) == (byte) 0xBB && at(p + 2) == (byte) 0xBF) {
            p += 3;
        }
        bodyStart = p;
        return true;
    }

    private static boolean isSdName(byte b) {
        return b >= 33 && b <= 126 && b != '=' && b != ']' && b != '"';
    }

    /** 구조화 데이터 묶음들을 읽고 다음 위치를 돌려준다. 깨졌으면 -1. */
    private int structuredData(int p, Spec sp) {
        while (p < len && at(p) == '[') {
            p++;
            int id0 = p;
            while (p < len && isSdName(at(p))) {
                p++;
            }
            int id1 = p;
            if (id1 == id0 || id1 - id0 > MAX_SD_NAME) {
                return -1;
            }
            while (true) {
                if (p >= len) {
                    return -1;
                }
                if (at(p) == ']') {
                    p++;
                    break;
                }
                if (at(p) != ' ') {
                    return -1;
                }
                p++;
                int n0 = p;
                while (p < len && isSdName(at(p))) {
                    p++;
                }
                int n1 = p;
                if (n1 == n0 || n1 - n0 > MAX_SD_NAME || p + 1 >= len || at(p) != '=' || at(p + 1) != '"') {
                    return -1;
                }
                p += 2;
                int v0 = p;
                boolean escaped = false;
                while (p < len && at(p) != '"') {
                    if (at(p) == '\\' && p + 1 < len) {
                        escaped = true;
                        p++;
                    }
                    p++;
                }
                if (p >= len || p - v0 > sp.maxFieldBytes) {
                    return -1;
                }
                int v1 = p;
                p++;
                int ks = sdName(id0, id1, n0, n1);
                int ke = workLen;
                int vs = v0;
                int ve = v1;
                if (escaped) {
                    vs = unescapeSd(v0, v1);
                    ve = workLen;
                }
                if (!addDynamic(ks, ke, vs, ve, sp)) {
                    return -1;
                }
            }
        }
        return p;
    }

    private int sdName(int id0, int id1, int n0, int n1) {
        ensureCopied();
        ensureWork(SD_PREFIX.length + (id1 - id0) + 1 + (n1 - n0));
        int start = workLen;
        System.arraycopy(SD_PREFIX, 0, work, workLen, SD_PREFIX.length);
        workLen += SD_PREFIX.length;
        for (int i = id0; i < id1; i++) {
            work[workLen++] = at(i);
        }
        work[workLen++] = '.';
        for (int i = n0; i < n1; i++) {
            work[workLen++] = at(i);
        }
        return start;
    }

    private int unescapeSd(int from, int to) {
        ensureCopied();
        ensureWork(to - from);
        int start = workLen;
        for (int i = from; i < to; i++) {
            byte c = at(i);
            if (c == '\\' && i + 1 < to) {
                byte next = at(i + 1);
                if (next == '"' || next == '\\' || next == ']') {
                    work[workLen++] = next;
                    i++;
                    continue;
                }
            }
            work[workLen++] = c;
        }
        return start;
    }

    private byte[] magicOf(Spec sp) {
        return switch (sp.body) {
            case Spec.BODY_LEEF -> LEEF_MAGIC;
            case Spec.BODY_CEF -> CEF_MAGIC;
            default -> null;
        };
    }

    private boolean rfc3164(Spec sp) {
        int p = parsePri();
        if (p < 0) {
            return false;
        }
        emitPri(p);
        byte[] magic = magicOf(sp);
        int content = p;
        int tsEnd = bsdTimestamp(p);
        if (tsEnd < 0) {
            tsEnd = isoTimestamp(p);
        }
        if (tsEnd > 0) {
            addStatic(ENV_TIMESTAMP, p, tsEnd);
            p = tsEnd;
            if (p < len) {
                p++;
            }
            int h0 = p;
            while (p < len && at(p) != ' ') {
                p++;
            }
            if (p > h0 && p - h0 <= MAX_HOSTNAME && isHostname(h0, p) && !(magic != null && hasPrefix(h0, magic))) {
                addStatic(ENV_HOSTNAME, h0, p);
                if (p < len) {
                    p++;
                }
            } else {
                p = h0;
            }
            content = p;
        }
        if (magic != null && hasPrefix(content, magic)) {
            bodyStart = content;
            return true;
        }
        bodyStart = tag(content);
        return true;
    }

    private boolean isHostname(int s, int e) {
        if (at(e - 1) == ':') {
            return false;
        }
        for (int i = s; i < e; i++) {
            byte b = at(i);
            if (!(b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || isDigit(b) || b == '.' || b == '-' || b == '_'
                    || b == ':')) {
                return false;
            }
        }
        return true;
    }

    private static boolean isTagChar(byte b) {
        return b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || isDigit(b) || b == '_' || b == '-' || b == '.' || b == '/';
    }

    private int tag(int content) {
        int i = content;
        while (i < len && i - content < MAX_TAG && isTagChar(at(i))) {
            i++;
        }
        if (i == content || i >= len) {
            return content;
        }
        if (at(i) == ':') {
            addStatic(ENV_APP_NAME, content, i);
            i++;
        } else if (at(i) == '[') {
            int p0 = i + 1;
            int j = p0;
            while (j < len && j - p0 < MAX_PROCID && at(j) != ']' && at(j) != ' ') {
                j++;
            }
            if (j >= len || at(j) != ']' || j == p0) {
                return content;
            }
            addStatic(ENV_APP_NAME, content, i);
            addStatic(ENV_PROCID, p0, j);
            i = j + 1;
            if (i < len && at(i) == ':') {
                i++;
            }
        } else {
            return content;
        }
        if (i < len && at(i) == ' ') {
            i++;
        }
        return i;
    }

    private boolean isMonth(int p) {
        for (int m = 0; m + 3 <= MONTHS.length; m += 3) {
            if (at(p) == MONTHS[m] && at(p + 1) == MONTHS[m + 1] && at(p + 2) == MONTHS[m + 2]) {
                return true;
            }
        }
        return false;
    }

    private int bsdTimestamp(int p) {
        if (p + 3 > len || !isMonth(p)) {
            return -1;
        }
        p += 3;
        if (p >= len || at(p) != ' ') {
            return -1;
        }
        p++;
        if (p < len && at(p) == ' ') {
            p++;
        }
        int d0 = p;
        while (p < len && p - d0 < 2 && isDigit(at(p))) {
            p++;
        }
        if (p == d0 || p >= len || at(p) != ' ') {
            return -1;
        }
        p++;
        if (p + 5 <= len && isDigit(at(p)) && isDigit(at(p + 1)) && isDigit(at(p + 2)) && isDigit(at(p + 3))
                && at(p + 4) == ' ') {
            p += 5;
        }
        if (p + 8 > len || !isDigit(at(p)) || !isDigit(at(p + 1)) || at(p + 2) != ':' || !isDigit(at(p + 3))
                || !isDigit(at(p + 4)) || at(p + 5) != ':' || !isDigit(at(p + 6)) || !isDigit(at(p + 7))) {
            return -1;
        }
        p += 8;
        if (p < len && at(p) == '.') {
            int f0 = p + 1;
            int q = f0;
            while (q < len && q - f0 < 9 && isDigit(at(q))) {
                q++;
            }
            if (q == f0) {
                return -1;
            }
            p = q;
        }
        if (p < len && at(p) != ' ') {
            return -1;
        }
        return p;
    }

    private int isoTimestamp(int p) {
        if (p + ISO_SHAPE.length > len) {
            return -1;
        }
        for (int i = 0; i < ISO_SHAPE.length; i++) {
            byte c = at(p + i);
            if (ISO_SHAPE[i] == 'd') {
                if (!isDigit(c)) {
                    return -1;
                }
            } else if (c != ISO_SHAPE[i]) {
                return -1;
            }
        }
        int q = p + ISO_SHAPE.length;
        while (q < len && at(q) != ' ') {
            byte c = at(q);
            if (!isDigit(c) && c != '.' && c != ':' && c != '+' && c != '-' && c != 'Z') {
                return -1;
            }
            q++;
            if (q - p > MAX_TIMESTAMP) {
                return -1;
            }
        }
        return q;
    }

    // ===== 본문: 구분자 ========================================================================

    private boolean delimited(Spec sp) {
        int start = bodyStart;
        while (true) {
            if (sp.quote != 0 && start < len && at(start) == sp.quote) {
                int next = quotedCell(start, sp);
                if (next < 0) {
                    return false;
                }
                if (posCount >= sp.maxFields) {
                    return reject(TOO_MANY_FIELDS);
                }
                addPos(cellS, cellE);
                if (next >= len) {
                    break;
                }
                start = next + 1;
                continue;
            }
            int i = indexOf(sp.delimiter, start, len);
            int end = i >= 0 ? i : len;
            if (end - start > sp.maxFieldBytes) {
                return reject(FIELD_TOO_LONG);
            }
            if (posCount >= sp.maxFields) {
                return reject(TOO_MANY_FIELDS);
            }
            addPos(start, end);
            if (i < 0) {
                break;
            }
            start = end + 1;
        }
        if (posCount < sp.minFields) {
            return reject(TOO_FEW_FIELDS);
        }
        return true;
    }

    private int cellS;
    private int cellE;

    /** 따옴표 칸 하나. 값은 cellS·cellE, 칸 다음 위치를 돌려준다. 실패면 -1(이유는 reason). */
    private int quotedCell(int start, Spec sp) {
        byte q = sp.quote;
        int i = start + 1;
        boolean escaped = false;
        while (true) {
            if (i >= len) {
                return failInt(SYNTAX_INVALID);
            }
            if (at(i) == q) {
                if (i + 1 < len && at(i + 1) == q) {
                    escaped = true;
                    i += 2;
                    continue;
                }
                break;
            }
            i++;
        }
        if (i - start - 1 > sp.maxFieldBytes) {
            return failInt(FIELD_TOO_LONG);
        }
        int next = i + 1;
        if (next < len && at(next) != sp.delimiter) {
            return failInt(SYNTAX_INVALID);
        }
        if (!escaped) {
            cellS = start + 1;
            cellE = i;
            return next;
        }
        ensureCopied();
        ensureWork(i - start);
        cellS = workLen;
        for (int j = start + 1; j < i; j++) {
            work[workLen++] = at(j);
            if (at(j) == q) {
                j++;
            }
        }
        cellE = workLen;
        return next;
    }

    private int failInt(int why) {
        reason = why;
        return -1;
    }

    // ===== 본문: LEEF ==========================================================================

    private boolean leef(Spec sp) {
        int p = bodyStart;
        int want = sp.headerCount;
        int count = 0;
        byte pairSep = sp.pairSep;
        while (count < want) {
            int i = indexOf(sp.headerSep, p, len);
            if (count == sp.pairSepHeader) {
                if (i < 0 || i - p > 4 || indexOf(sp.kvSep, p, i) >= 0) {
                    break; // 2.0인데 구분자 칸이 없다. 여기부터 속성이다
                }
                int d = leefDelimiter(p, i);
                if (d >= 0) {
                    pairSep = (byte) d;
                }
            }
            if (i < 0) {
                p = len;
                break;
            }
            addStatic(NUM_ENVELOPE + count, p, i);
            count++;
            p = i + 1;
            if (count == 1 && sp.pairSepHeader >= 0 && isLeef1(bodyStart, p - 1)) {
                want = sp.pairSepHeader;
            }
        }
        if (count < sp.minFields) {
            return reject(TOO_FEW_FIELDS);
        }
        if (!hasPrefix(bodyStart, LEEF_MAGIC)) {
            return reject(FRAMING_INVALID);
        }
        return pairs(p, pairSep, sp.kvSep, sp);
    }

    private boolean isLeef1(int s, int e) {
        return e - s >= 6 && hasPrefix(s, LEEF_MAGIC) && at(s + 5) == '1';
    }

    /** LEEF 2.0 구분자 표기. 알아보지 못하면 -1. */
    private int leefDelimiter(int s, int e) {
        int n = e - s;
        if (n == 1) {
            return at(s) & 0xff;
        }
        if (n == 3 && (at(s) == 'x' || at(s) == 'X')) {
            return hexByte(at(s + 1), at(s + 2));
        }
        if (n == 4 && at(s) == '0' && (at(s + 1) == 'x' || at(s + 1) == 'X')) {
            return hexByte(at(s + 2), at(s + 3));
        }
        return -1;
    }

    private static int hexVal(byte c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    private static int hexByte(byte hi, byte lo) {
        int h = hexVal(hi);
        int l = hexVal(lo);
        return h < 0 || l < 0 ? -1 : h << 4 | l;
    }

    private boolean pairs(int start, byte pairSep, byte kvSep, Spec sp) {
        if (start >= len) {
            return true;
        }
        while (true) {
            int i = indexOf(pairSep, start, len);
            int end = i >= 0 ? i : len;
            if (end - start > sp.maxFieldBytes) {
                return reject(FIELD_TOO_LONG);
            }
            fields++;
            if (fields > sp.maxFields) {
                return reject(TOO_MANY_FIELDS);
            }
            if (end > start) {
                int eq = indexOf(kvSep, start, end);
                if (eq <= start) {
                    malformed = true;
                } else {
                    ensureNamed();
                    nStatic[namedCount] = -1;
                    nKeyS[namedCount] = start;
                    nKeyE[namedCount] = eq;
                    nValS[namedCount] = eq + 1;
                    nValE[namedCount] = end;
                    namedCount++;
                }
            }
            if (i < 0) {
                break;
            }
            start = end + 1;
        }
        return true;
    }

    // ===== 본문: CEF ===========================================================================

    private boolean cef(Spec sp) {
        int p = bodyStart;
        int count = 0;
        while (count < sp.headerCount) {
            int i = p;
            boolean escaped = false;
            while (i < len && at(i) != '|') {
                if (at(i) == '\\' && i + 1 < len) {
                    escaped = true;
                    i++;
                }
                i++;
            }
            if (i >= len && !(count == sp.headerCount - 1 && i > p)) {
                p = len;
                break;
            }
            if (i - p > sp.maxFieldBytes) {
                return reject(FIELD_TOO_LONG);
            }
            if (escaped) {
                int s = unescapeCefHeader(p, i);
                addStatic(NUM_ENVELOPE + count, s, workLen);
            } else {
                addStatic(NUM_ENVELOPE + count, p, i);
            }
            count++;
            p = i + 1;
        }
        if (count < sp.minFields) {
            return reject(TOO_FEW_FIELDS);
        }
        if (!hasPrefix(bodyStart, CEF_MAGIC)) {
            return reject(FRAMING_INVALID);
        }
        if (p >= len) {
            return true;
        }
        return cefExtension(p, sp);
    }

    private int unescapeCefHeader(int from, int to) {
        ensureCopied();
        ensureWork(to - from);
        int start = workLen;
        for (int i = from; i < to; i++) {
            byte c = at(i);
            if (c == '\\' && i + 1 < to && (at(i + 1) == '|' || at(i + 1) == '\\')) {
                i++;
                c = at(i);
            }
            work[workLen++] = c;
        }
        return start;
    }

    private static boolean isCefKeyChar(byte b) {
        return b >= 'a' && b <= 'z' || b >= 'A' && b <= 'Z' || isDigit(b) || b == '_' || b == '.' || b == '-';
    }

    private boolean cefExtension(int p, Spec sp) {
        while (p < len && at(p) == ' ') {
            p++;
        }
        while (p < len) {
            int k0 = p;
            while (p < len && isCefKeyChar(at(p))) {
                p++;
            }
            if (p >= len || at(p) != '=' || p == k0 || p - k0 > MAX_NAME_BYTES) {
                malformed = true;
                return true;
            }
            int k1 = p;
            p++;
            int v0 = p;
            cefValueEnd(v0);
            int end = valEnd;
            while (end > v0 && at(end - 1) == ' ') {
                end--;
            }
            if (end - v0 > sp.maxFieldBytes) {
                return reject(FIELD_TOO_LONG);
            }
            int vs = v0;
            int ve = end;
            if (valEscaped) {
                vs = unescapeCefValue(v0, end);
                ve = workLen;
            }
            if (!addDynamic(k0, k1, vs, ve, sp)) {
                return reject(TOO_MANY_FIELDS);
            }
            p = valNext;
        }
        return true;
    }

    private int valEnd;
    private int valNext;
    private boolean valEscaped;

    /** 값의 끝(뒤 공백 포함)·다음 키 위치·이스케이프 여부를 valEnd·valNext·valEscaped에 둔다. */
    private void cefValueEnd(int v0) {
        int cand = -1;
        boolean keyOk = false;
        valEscaped = false;
        for (int i = v0; i < len; i++) {
            byte c = at(i);
            if (c == '\\') {
                valEscaped = true;
                keyOk = false;
                if (i + 1 < len) {
                    i++;
                }
            } else if (c == ' ') {
                cand = i + 1;
                keyOk = true;
            } else if (c == '=') {
                if (cand >= 0 && keyOk && i > cand && i - cand <= MAX_NAME_BYTES) {
                    valEnd = cand - 1;
                    valNext = cand;
                    return;
                }
                keyOk = false;
            } else if (!isCefKeyChar(c)) {
                keyOk = false;
            }
        }
        valEnd = len;
        valNext = len;
    }

    private int unescapeCefValue(int from, int to) {
        ensureCopied();
        ensureWork(to - from);
        int start = workLen;
        for (int i = from; i < to; i++) {
            byte c = at(i);
            if (c == '\\' && i + 1 < to) {
                byte e = at(i + 1);
                if (e == '=' || e == '\\') {
                    c = e;
                    i++;
                } else if (e == 'n') {
                    c = '\n';
                    i++;
                } else if (e == 'r') {
                    c = '\r';
                    i++;
                }
            }
            work[workLen++] = c;
        }
        return start;
    }

    // ===== 본문: key=value =====================================================================

    private boolean kv(Spec sp) {
        int p = bodyStart;
        while (true) {
            while (p < len && (at(p) == sp.pairSep || at(p) == ' ' || at(p) == '\t')) {
                p++;
            }
            if (p >= len) {
                break;
            }
            int k0 = p;
            while (p < len && at(p) != sp.kvSep && at(p) != sp.pairSep) {
                p++;
            }
            if (p >= len || at(p) != sp.kvSep) {
                malformed = true;
                continue;
            }
            int k1 = p;
            while (k1 > k0 && (at(k1 - 1) == ' ' || at(k1 - 1) == '\t')) {
                k1--;
            }
            p++;
            if (k1 - k0 > MAX_NAME_BYTES) {
                return reject(FIELD_TOO_LONG);
            }
            int vs;
            int ve;
            if (p < len && sp.quote1 != 0 && (at(p) == sp.quote1 || at(p) == sp.quote2)) {
                int next = quotedValue(p, sp);
                if (next < 0) {
                    return false;
                }
                vs = cellS;
                ve = cellE;
                p = next;
            } else {
                int v0 = p;
                while (p < len && at(p) != sp.pairSep) {
                    p++;
                }
                int end = p;
                if (sp.pairSep != ' ' && sp.pairSep != '\t') {
                    while (v0 < end && (at(v0) == ' ' || at(v0) == '\t')) {
                        v0++;
                    }
                    while (end > v0 && (at(end - 1) == ' ' || at(end - 1) == '\t')) {
                        end--;
                    }
                }
                if (end - v0 > sp.maxFieldBytes) {
                    return reject(FIELD_TOO_LONG);
                }
                vs = v0;
                ve = end;
            }
            if (k1 == k0) {
                malformed = true;
                continue;
            }
            if (!addDynamic(k0, k1, vs, ve, sp)) {
                return reject(TOO_MANY_FIELDS);
            }
        }
        if (fields < sp.minFields) {
            return reject(TOO_FEW_FIELDS);
        }
        return true;
    }

    /** 따옴표 값. 값은 cellS·cellE, 다음 위치를 돌려준다. 실패면 -1. */
    private int quotedValue(int p, Spec sp) {
        byte q = at(p);
        int i = p + 1;
        boolean escaped = false;
        while (i < len && at(i) != q) {
            if (sp.backslash && at(i) == '\\' && i + 1 < len) {
                escaped = true;
                i++;
            }
            i++;
        }
        if (i >= len) {
            return failInt(SYNTAX_INVALID);
        }
        if (i - p - 1 > sp.maxFieldBytes) {
            return failInt(FIELD_TOO_LONG);
        }
        if (escaped) {
            ensureCopied();
            ensureWork(i - p);
            cellS = workLen;
            for (int j = p + 1; j < i; j++) {
                byte c = at(j);
                if (c == '\\' && j + 1 < i && (at(j + 1) == '\\' || at(j + 1) == '"' || at(j + 1) == '\'')) {
                    j++;
                    c = at(j);
                }
                work[workLen++] = c;
            }
            cellE = workLen;
        } else {
            cellS = p + 1;
            cellE = i;
        }
        int j = i + 1;
        if (j < len && at(j) != sp.pairSep) {
            if (at(j) != ' ' && at(j) != '\t') {
                return failInt(SYNTAX_INVALID);
            }
            while (j < len && (at(j) == ' ' || at(j) == '\t')) {
                j++;
            }
            if (j < len && at(j) != sp.pairSep && sp.pairSep != ' ' && sp.pairSep != '\t') {
                return failInt(SYNTAX_INVALID);
            }
        }
        return j;
    }

    // ===== 본문: JSON ==========================================================================

    private static final int JS_KEY_OR_CLOSE = 0;
    private static final int JS_KEY = 1;
    private static final int JS_ELEM_OR_CLOSE = 2;
    private static final int JS_ELEM = 3;
    private static final int JS_VALUE = 4;
    private static final int JS_AFTER = 5;

    private static boolean isJsonSpace(byte b) {
        return b == ' ' || b == '\t' || b == '\r' || b == '\n';
    }

    private boolean json(Spec sp) {
        int p = bodyStart;
        while (p < len && isJsonSpace(at(p))) {
            p++;
        }
        if (p >= len || at(p) != '{') {
            return reject(SYNTAX_INVALID);
        }
        depth = 0;
        push(false, false, 0);
        pathLen = 0;
        p++;
        int state = JS_KEY_OR_CLOSE;
        while (depth > 0) {
            while (p < len && isJsonSpace(at(p))) {
                p++;
            }
            if (p >= len) {
                return reject(SYNTAX_INVALID);
            }
            int top = depth - 1;
            switch (state) {
                case JS_KEY_OR_CLOSE, JS_KEY -> {
                    if (state == JS_KEY_OR_CLOSE && at(p) == '}') {
                        depth--;
                        p++;
                        state = JS_AFTER;
                        continue;
                    }
                    p = jsonKey(p, top);
                    if (p < 0) {
                        return false;
                    }
                    state = JS_VALUE;
                }
                case JS_ELEM_OR_CLOSE, JS_ELEM -> {
                    if (state == JS_ELEM_OR_CLOSE && at(p) == ']') {
                        depth--;
                        p++;
                        state = JS_AFTER;
                        continue;
                    }
                    if (!stSkip[top]) {
                        pathLen = stPathLen[top];
                        if (pathLen > 0) {
                            path[pathLen++] = '.';
                        }
                        if (!appendPathDecimal(stIndex[top])) {
                            return reject(FIELD_TOO_LONG);
                        }
                    }
                    stIndex[top]++;
                    state = JS_VALUE;
                }
                case JS_VALUE -> {
                    byte c = at(p);
                    int next = jsonValue(p, top, sp);
                    if (next < 0) {
                        return false;
                    }
                    state = c == '{' ? JS_KEY_OR_CLOSE : c == '[' ? JS_ELEM_OR_CLOSE : JS_AFTER;
                    p = next;
                }
                default -> {
                    byte c = at(p);
                    if (c == ',') {
                        p++;
                        state = stArray[top] ? JS_ELEM : JS_KEY;
                    } else if (c == '}' && !stArray[top] || c == ']' && stArray[top]) {
                        depth--;
                        p++;
                    } else {
                        return reject(SYNTAX_INVALID);
                    }
                }
            }
        }
        while (p < len && isJsonSpace(at(p))) {
            p++;
        }
        if (p != len) {
            return reject(SYNTAX_INVALID);
        }
        if (fields < sp.minFields) {
            return reject(TOO_FEW_FIELDS);
        }
        return true;
    }

    private void push(boolean array, boolean skip, int pl) {
        stArray[depth] = array;
        stSkip[depth] = skip;
        stPathLen[depth] = pl;
        stIndex[depth] = 0;
        depth++;
    }

    /** 경로 끝에 10진수를 붙인다. 이름 상한을 넘으면 false. */
    private boolean appendPathDecimal(int v) {
        int n = 1;
        for (int t = v; t >= 10; t /= 10) {
            n++;
        }
        if (pathLen + n > MAX_NAME_BYTES) {
            return false;
        }
        for (int i = n - 1, t = v; i >= 0; i--, t /= 10) {
            path[pathLen + i] = (byte) ('0' + t % 10);
        }
        pathLen += n;
        return true;
    }

    private int jsonKey(int p, int top) {
        if (at(p) != '"') {
            return failInt(SYNTAX_INVALID);
        }
        int q = jsonStringEnd(p);
        if (q < 0) {
            return failInt(SYNTAX_INVALID);
        }
        if (!stSkip[top]) {
            pathLen = stPathLen[top];
            if (pathLen > 0) {
                path[pathLen++] = '.';
            }
            if (q - p - 1 > MAX_NAME_BYTES) {
                return failInt(FIELD_TOO_LONG);
            }
            if (strEscaped) {
                // 이름의 제어문자는 지우기만 한다. sanitized는 값에서 지운 수다.
                if (!decodeJsonString(p + 1, q, true)) {
                    return failInt(SYNTAX_INVALID);
                }
            } else {
                if (pathLen + (q - p - 1) > path.length) {
                    return failInt(FIELD_TOO_LONG);
                }
                for (int i = p + 1; i < q; i++) {
                    path[pathLen++] = at(i);
                }
            }
            if (pathLen > MAX_NAME_BYTES) {
                return failInt(FIELD_TOO_LONG);
            }
        }
        p = q + 1;
        while (p < len && isJsonSpace(at(p))) {
            p++;
        }
        if (p >= len || at(p) != ':') {
            return failInt(SYNTAX_INVALID);
        }
        return p + 1;
    }

    private int jsonValue(int p, int top, Spec sp) {
        boolean skip = stSkip[top];
        byte c = at(p);
        if (c == '{' || c == '[') {
            if (depth >= sp.maxDepth) {
                return failInt(NESTING_TOO_DEEP);
            }
            boolean array = c == '[';
            push(array, skip || (array && sp.arraysSkip), pathLen);
            return p + 1;
        }
        if (c == '"') {
            int q = jsonStringEnd(p);
            if (q < 0) {
                return failInt(SYNTAX_INVALID);
            }
            if (q - p - 1 > sp.maxFieldBytes) {
                return failInt(FIELD_TOO_LONG);
            }
            if (skip) {
                return q + 1;
            }
            int vs = p + 1;
            int ve = q;
            if (strEscaped) {
                ensureCopied();
                vs = workLen;
                if (!decodeJsonString(p + 1, q, false)) {
                    return failInt(SYNTAX_INVALID);
                }
                ve = workLen;
            }
            return jsonLeaf(q + 1, vs, ve, sp);
        }
        if (c == 't' || c == 'f' || c == 'n') {
            int end = jsonLiteralEnd(p);
            if (end < 0) {
                return failInt(SYNTAX_INVALID);
            }
            if (skip || c == 'n') {
                return end;
            }
            return jsonLeaf(end, p, end, sp);
        }
        int end = jsonNumberEnd(p);
        if (end < 0) {
            return failInt(SYNTAX_INVALID);
        }
        if (end - p > sp.maxFieldBytes) {
            return failInt(FIELD_TOO_LONG);
        }
        if (skip) {
            return end;
        }
        return jsonLeaf(end, p, end, sp);
    }

    private int jsonLeaf(int next, int vs, int ve, Spec sp) {
        ensureCopied();
        ensureWork(pathLen);
        int ks = workLen;
        System.arraycopy(path, 0, work, workLen, pathLen);
        workLen += pathLen;
        if (!addDynamic(ks, workLen, vs, ve, sp)) {
            return failInt(TOO_MANY_FIELDS);
        }
        return next;
    }

    private boolean strEscaped;

    /** 닫는 '"' 위치. 모양이 틀리면 -1. 이스케이프가 있었는지는 strEscaped. */
    private int jsonStringEnd(int p) {
        strEscaped = false;
        int i = p + 1;
        while (i < len) {
            byte c = at(i);
            if (c == '"') {
                return i;
            }
            if ((c & 0xff) < 0x20) {
                return -1;
            }
            if (c == '\\') {
                strEscaped = true;
                if (i + 1 >= len) {
                    return -1;
                }
                byte e = at(i + 1);
                if (e == '"' || e == '\\' || e == '/' || e == 'b' || e == 'f' || e == 'n' || e == 'r' || e == 't') {
                    i += 2;
                } else if (e == 'u') {
                    if (i + 6 > len || hex4(i + 2) < 0) {
                        return -1;
                    }
                    i += 6;
                } else {
                    return -1;
                }
                continue;
            }
            i++;
        }
        return -1;
    }

    private int hex4(int p) {
        int r = 0;
        for (int i = 0; i < 4; i++) {
            int v = hexVal(at(p + i));
            if (v < 0) {
                return -1;
            }
            r = r << 4 | v;
        }
        return r;
    }

    /**
     * jsonStringEnd가 검사한 [from, to)의 이스케이프를 풀어 경로(toPath) 또는 작업 버퍼 끝에 붙인다. 풀어서 생긴 C0
     * 제어문자는 지운다(값이면 sanitized에 센다). 짝 없는 서로게이트는 실패다.
     */
    private boolean decodeJsonString(int from, int to, boolean toPath) {
        int i = from;
        while (i < to) {
            byte c = at(i);
            if (c != '\\') {
                if (!emit(c, toPath)) {
                    return false;
                }
                i++;
                continue;
            }
            byte e = at(i + 1);
            i += 2;
            int r;
            switch (e) {
                case '"', '\\', '/' -> r = e;
                case 'b' -> r = '\b';
                case 'f' -> r = '\f';
                case 'n' -> r = '\n';
                case 'r' -> r = '\r';
                case 't' -> r = '\t';
                default -> { // 'u' (jsonStringEnd가 다른 글자를 막았다)
                    r = hex4(i);
                    i += 4;
                    if (r >= 0xD800 && r <= 0xDBFF) {
                        if (i + 6 > to || at(i) != '\\' || at(i + 1) != 'u') {
                            return false;
                        }
                        int lo = hex4(i + 2);
                        if (lo < 0xDC00 || lo > 0xDFFF) {
                            return false;
                        }
                        r = 0x10000 + ((r - 0xD800) << 10) + (lo - 0xDC00);
                        i += 6;
                    } else if (r >= 0xDC00 && r <= 0xDFFF) {
                        return false;
                    }
                }
            }
            if (r < 0x20 && CONTROL[r]) {
                if (!toPath) {
                    sanitized++;
                }
                continue;
            }
            if (!emitRune(r, toPath)) {
                return false;
            }
        }
        return true;
    }

    private boolean emit(byte b, boolean toPath) {
        if (toPath) {
            if (pathLen >= path.length) {
                return false;
            }
            path[pathLen++] = b;
            return true;
        }
        put(b);
        return true;
    }

    /** 코드 포인트를 UTF-8로 쓴다(utf8.AppendRune과 같다). */
    private boolean emitRune(int r, boolean toPath) {
        if (r < 0x80) {
            return emit((byte) r, toPath);
        }
        if (r < 0x800) {
            return emit((byte) (0xC0 | r >> 6), toPath) && emit((byte) (0x80 | r & 0x3F), toPath);
        }
        if (r < 0x10000) {
            return emit((byte) (0xE0 | r >> 12), toPath) && emit((byte) (0x80 | r >> 6 & 0x3F), toPath)
                    && emit((byte) (0x80 | r & 0x3F), toPath);
        }
        return emit((byte) (0xF0 | r >> 18), toPath) && emit((byte) (0x80 | r >> 12 & 0x3F), toPath)
                && emit((byte) (0x80 | r >> 6 & 0x3F), toPath) && emit((byte) (0x80 | r & 0x3F), toPath);
    }

    private static final byte[][] LITERALS = {
        "true".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
        "false".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
        "null".getBytes(java.nio.charset.StandardCharsets.US_ASCII)};

    private int jsonLiteralEnd(int p) {
        for (byte[] lit : LITERALS) {
            if (hasPrefix(p, lit)) {
                return p + lit.length;
            }
        }
        return -1;
    }

    private int jsonNumberEnd(int p) {
        int i = p;
        if (i < len && at(i) == '-') {
            i++;
        }
        if (i < len && at(i) == '0') {
            i++;
        } else if (i < len && at(i) >= '1' && at(i) <= '9') {
            while (i < len && isDigit(at(i))) {
                i++;
            }
        } else {
            return -1;
        }
        if (i < len && at(i) == '.') {
            i++;
            int d = i;
            while (i < len && isDigit(at(i))) {
                i++;
            }
            if (i == d) {
                return -1;
            }
        }
        if (i < len && (at(i) == 'e' || at(i) == 'E')) {
            i++;
            if (i < len && (at(i) == '+' || at(i) == '-')) {
                i++;
            }
            int d = i;
            while (i < len && isDigit(at(i))) {
                i++;
            }
            if (i == d) {
                return -1;
            }
        }
        return i;
    }
}
