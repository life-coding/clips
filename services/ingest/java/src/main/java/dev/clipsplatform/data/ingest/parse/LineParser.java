package dev.clipsplatform.data.ingest.parse;

import dev.clipsplatform.data.ingest.parse.scan.Scanner;
import dev.clipsplatform.data.ingest.parse.scan.Spec;
import dev.clipsplatform.data.schema.FieldIds;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.nio.charset.StandardCharsets;

/**
 * 줄 하나를 파서 정의대로 가르고 공통 모델로 정규화해서 JournalRecord(spec/journal/record.proto) 바이트로 쓴다.
 * Go 구현({@code internal/parse})과 같은 입력에 같은 바이트를 낸다.
 *
 * <p>데이터 경로 규칙 (AGENTS.md §5.6):
 * <ul>
 *   <li>정규식을 쓰지 않는다 (schema/README.md §5). 줄을 가르는 일(봉투·본문 형식)은 {@link Scanner}가 하고, 여기서는
 *       가른 칸으로 모듈을 고르고 모듈 칸에 넣은 뒤 정규화한다(작업 A10).
 *   <li>이벤트마다 할당하지 않는다. 칸은 줄(또는 스캐너 작업 버퍼)을 가리키는 (시작, 끝) 쌍이고, 모든 작업 버퍼는 이
 *       객체가 들고 재사용한다.
 *       {@code ParseAllocationTest}가 이것을 지킨다.
 *   <li>장비·모듈 이름으로 분기하지 않는다. 차이는 전부 {@link Catalog}의 표 값이다 (ADR-0009).
 * </ul>
 *
 * <p>왜 {@code JournalRecordBuilder}가 아니라 protobuf를 직접 쓰는가: 빌더는 올바르지 않은 UTF-8을 예외로 거절하는데,
 * 장비 로그에는 깨진 바이트가 섞여 오고 Go 구현은 그것을 U+FFFD로 고쳐 담는다. 두 구현이 같은 바이트를 내야 비교가
 * 되므로(E1 목표) 같은 인코딩 규칙(필드 번호 순, 0 생략, field_id 오름차순, packed int64 목록)을 여기서 직접 쓴다.
 * 바이트 모양은 {@code GoldenTest}가 Journal 디코더로 다시 읽어 확인한다.
 *
 * <p>의미의 기준은 기준 구현(ReferenceParser, ReferenceMapper)과 골든 기대값(schema/golden)이다. 입력은 적대적이다 —
 * 어떤 바이트가 와도 예외 없이 그 건만 거절 이유를 센다 (docs/coding-rules.md §3.1).
 *
 * <p><b>스레드 안전하지 않다.</b> 작업 버퍼를 재사용하기 때문이다. 파싱 스레드마다 하나씩 둔다. {@link Catalog}는
 * 읽기 전용이라 함께 써도 된다.
 */
public final class LineParser {

    // JournalRecord 필드 번호 (record.proto). 번호는 계약이다.
    private static final int REC_EVENT_TIME_US = 1;
    private static final int REC_RECV_TIME_US = 2;
    private static final int REC_TENANT_ID = 3;
    private static final int REC_SITE_ID = 4;
    private static final int REC_DEVICE_ID = 5;
    private static final int REC_DEVICE_TYPE = 6;
    private static final int REC_MODULE_ID = 7;
    private static final int REC_SCHEMA_VERSION = 8;
    private static final int REC_FLAGS = 9;
    private static final int REC_RAW = 10;
    private static final int REC_FIELDS = 11;

    // Field 필드 번호.
    private static final int F_ID = 1;
    private static final int F_STR = 2;
    private static final int F_I64 = 3;
    private static final int F_F64 = 4;
    private static final int F_B = 5;
    private static final int F_IP = 6;
    private static final int F_TS_US = 7;
    private static final int F_STR_LIST = 8;
    private static final int F_I64_LIST = 9;
    /** StringList.values, Int64List.values. */
    private static final int LIST_VALUES = 1;

    private static final int WIRE_VARINT = 0;
    private static final int WIRE_FIXED64 = 1;
    private static final int WIRE_BYTES = 2;

    // Field.value의 oneof 자리.
    private static final int K_STR = 0;
    private static final int K_I64 = 1;
    private static final int K_F64 = 2;
    private static final int K_BOOL = 3;
    private static final int K_IP = 4;
    private static final int K_TS = 5;
    private static final int K_STR_LIST = 6;
    private static final int K_I64_LIST = 7;
    /** 국가 코드. 값이 outIp 앞 두 바이트에 있고 str로 쓴다. */
    private static final int K_COUNTRY = 8;

    private final Catalog catalog;
    private final int maxRawBytes;
    private final Convert conv = new Convert();

    private final Scanner sc = new Scanner();
    /** 칸 위치(valS·valE)가 가리키는 배열: 줄 자체 또는 스캐너 작업 버퍼({@link Scanner#array()}). */
    private byte[] src;

    // 모듈 칸 번호 → 값 [시작, 끝). src 안의 절대 위치다. 시작이 -1이면 값이 없다.
    private final int[] valS;
    private final int[] valE;
    /** 모듈 칸 번호 → 이름 칸이 이미 채웠는가(duplicate_key). */
    private final boolean[] seen;

    // 레코드에 담을 필드들. 값의 바이트는 줄(또는 정리 버퍼)이나 정적 표를 가리키므로 복사하지 않는다.
    private final int[] outId;
    private final int[] outKind;
    private final byte[][] outBuf;
    private final int[] outOff;
    private final int[] outLen;
    private final long[] outN;
    private final double[] outF;
    private final byte[] outIp;
    private final int[] outIpLen;
    private final int[] order;
    private int outs;

    /** 칸 번호 → raw.&lt;칸&gt;을 이미 담았는가. */
    private final boolean[] rawSet;
    private final ByteSink fields = new ByteSink(16 << 10);
    private final byte[] upper = new byte[256];

    private boolean partial;
    private int sanitized;
    /** 매핑이 event_time을 채웠는가. 0도 올바른 시각이라 값으로 가를 수 없다. */
    private boolean eventTimeKnown;
    private long eventTimeUs;

    // 목록 칸을 도는 상태(람다를 만들지 않으려고 필드로 둔다).
    private int itCur;
    private int itEnd;
    private int itS;
    private int itE;

    /**
     * @param maxRawBytes JournalRecord.raw 상한. 넘는 줄은 잘라서 담고 FLAG_RAW_TRUNCATED를 세운다
     *                    (spec/journal/segment-format.md §7). 파싱은 원문 전체로 한다
     */
    public LineParser(Catalog catalog, int maxRawBytes) {
        if (maxRawBytes <= 0) {
            throw new IllegalArgumentException("maxRawBytes는 양수여야 한다: " + maxRawBytes);
        }
        this.catalog = catalog;
        this.maxRawBytes = maxRawBytes;
        int maxCols = 1;
        int maxRules = 0;
        for (Catalog.ModuleDef m : catalog.modules()) {
            maxCols = Math.max(maxCols, m.colCount);
            maxRules = Math.max(maxRules, m.rules.length);
        }
        valS = new int[maxCols];
        seen = new boolean[maxCols];
        valE = new int[maxCols];
        rawSet = new boolean[maxCols];
        // category 1 + 규칙마다 하나 + 칸마다 (장비 고유 또는 raw) 하나 + 규칙이 남기는 raw.
        int maxOuts = 1 + maxRules + 2 * maxCols;
        outId = new int[maxOuts];
        outKind = new int[maxOuts];
        outBuf = new byte[maxOuts][];
        outOff = new int[maxOuts];
        outLen = new int[maxOuts];
        outN = new long[maxOuts];
        outF = new double[maxOuts];
        outIp = new byte[maxOuts * 16];
        outIpLen = new int[maxOuts];
        order = new int[maxOuts];
    }

    /**
     * {@code line[off, off+len)}을 파싱해서 JournalRecord 하나를 {@code dst} 뒤에 붙이고 결과를 {@code out}에 담는다.
     *
     * <p>줄은 프레이밍(줄바꿈, octet-count)을 벗긴 메시지 하나다. 호출 중에만 읽고 보관하지 않는다. 빈 줄이면 아무것도
     * 붙이지 않고 {@link Outcome#skipped}다. 그 밖의 거절은 raw만 담은 레코드를 쓴다.
     *
     * @param recvTimeUs 수신 시각(epoch µs). event_time을 알 수 없으면 이 값이 event_time이 된다
     *                   (D1 중 결정 ②, S3)
     */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP2",
            justification = "줄을 복사하지 않고 가리키는 것이 설계다(AGENTS.md §5.6). 호출 중에만 쓰고 보관하지 않는다")
    public void appendRecord(ByteSink dst, byte[] line, int off, int len, Source source, long recvTimeUs,
                             Outcome out) {
        out.clear();
        fields.reset();
        partial = false;
        sanitized = 0;
        eventTimeKnown = false;
        eventTimeUs = 0;
        src = line;
        int flags = source.flags();
        int moduleId = 0;

        Catalog.ModuleDef mod = parseLine(line, off, len, source.parser(), out);
        out.sanitized = sanitized;
        if (mod == null) {
            if (out.reason == Catalog.REJECT_EMPTY_LINE) {
                out.skipped = true;
                return;
            }
            out.failed = true;
            flags |= RecordFlags.PARSE_FAILED;
        } else {
            out.module = mod;
            moduleId = mod.id;
            normalize(mod);
            if (partial) {
                flags |= RecordFlags.PARSE_PARTIAL;
            }
        }
        if (!eventTimeKnown) {
            // event_time을 알 수 없다(줄 전체 파싱 실패, 시각 칸이 비었거나 변환 실패). 수신 시각으로 채운다 — 0으로
            // 두면 저장소의 1970 파티션에 쌓이고 보관 TTL에 바로 걸려 사라진다(D1 중 결정 ②, S3). 구분은 기존
            // 플래그로 한다: FLAG_PARSE_FAILED, 또는 PARTIAL + raw.<시각 칸>.
            eventTimeUs = recvTimeUs;
        }
        int rawLen = len;
        if (rawLen > maxRawBytes) {
            rawLen = maxRawBytes;
            flags |= RecordFlags.RAW_TRUNCATED;
        }
        out.flags = flags;
        out.eventTimeUs = eventTimeUs;

        putVarintField(dst, REC_EVENT_TIME_US, eventTimeUs);
        putVarintField(dst, REC_RECV_TIME_US, recvTimeUs);
        putVarintField(dst, REC_TENANT_ID, source.tenantId() & 0xFFFFFFFFL);
        putVarintField(dst, REC_SITE_ID, source.siteId() & 0xFFFFFFFFL);
        putVarintField(dst, REC_DEVICE_ID, source.deviceId());
        putVarintField(dst, REC_DEVICE_TYPE, source.deviceType() & 0xFFFFFFFFL);
        putVarintField(dst, REC_MODULE_ID, moduleId & 0xFFFFFFFFL);
        putVarintField(dst, REC_SCHEMA_VERSION, catalog.schemaVersion() & 0xFFFFFFFFL);
        putVarintField(dst, REC_FLAGS, flags & 0xFFFFFFFFL);
        if (rawLen > 0) {
            dst.putTag(REC_RAW, WIRE_BYTES);
            dst.putVarint(rawLen);
            dst.put(line, off, rawLen);
        }
        dst.put(fields.array(), 0, fields.length());
    }

    /** proto3는 기본값(0)을 쓰지 않는다. */
    private static void putVarintField(ByteSink dst, int number, long v) {
        if (v == 0) {
            return;
        }
        dst.putTag(number, WIRE_VARINT);
        dst.putVarint(v);
    }

    // --- 가르기 ------------------------------------------------------------------------------

    /**
     * 줄을 가르고({@link Scanner}) 모듈을 고른 뒤 모듈 칸에 값을 넣는다. 검사 순서는 기준 구현 ReferenceParser.parse·Go와
     * 같다: 줄 상한 → 빈 줄 → 봉투 → 본문 → 칸 수 → 모듈. 거절이면 {@code null}이고 이유는 {@code out.reason}.
     */
    private Catalog.ModuleDef parseLine(byte[] line, int off, int len, Catalog.ParserDef pd, Outcome out) {
        if (!sc.scan(line, off, len, pd.spec)) {
            return reject(out, sc.reason());
        }
        src = sc.array();
        sanitized = sc.sanitized();
        Catalog.ModuleDef mod = selectModule(pd);
        if (mod == null) {
            return reject(out, selectReason);
        }
        resetVals(mod.colCount);
        if (pd.body == Spec.BODY_DELIMITED) {
            assignPositional(mod);
        }
        if (!assignNamed(mod, pd)) {
            return reject(out, Catalog.REJECT_DUPLICATE_KEY);
        }
        if (sc.malformed() || sanitized > 0) {
            partial = true;
        }
        return mod;
    }

    /** {@link #selectModule}이 null을 돌려줄 때의 이유. */
    private int selectReason;

    /** 파서 정의의 module_id_source 자리에서 모듈 토막을 읽어 모듈을 고른다. 없으면 null(이유는 selectReason). */
    private Catalog.ModuleDef selectModule(Catalog.ParserDef pd) {
        int base = sc.base();
        Catalog.ModuleDef mod = null;
        selectReason = Catalog.REJECT_UNKNOWN_MODULE;
        switch (pd.moduleSource) {
            case Catalog.SRC_COLUMN -> {
                int c = pd.moduleColumn;
                if (c < 0 || c >= sc.posCount()) {
                    selectReason = Catalog.REJECT_TOO_FEW_FIELDS;
                    return null;
                }
                mod = pd.byToken.get(src, base + sc.posStart(c), sc.posEnd(c) - sc.posStart(c));
            }
            case Catalog.SRC_HEADER -> {
                boolean found = false;
                for (int i = 0; i < sc.namedCount(); i++) {
                    if (sc.namedStatic(i) == pd.moduleStatic) {
                        mod = pd.byToken.get(src, base + sc.valStart(i), sc.valEnd(i) - sc.valStart(i));
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    selectReason = Catalog.REJECT_TOO_FEW_FIELDS;
                    return null;
                }
            }
            case Catalog.SRC_KEY -> {
                // 모듈 키가 둘이면 앞의 것이다 — 모듈을 고른 뒤에야 duplicate_key 정책을 적용할 칸 표가 생긴다.
                for (int i = 0; i < sc.namedCount(); i++) {
                    if (sc.keyEquals(i, pd.moduleKey)) {
                        mod = pd.byToken.get(src, base + sc.valStart(i), sc.valEnd(i) - sc.valStart(i));
                        break;
                    }
                }
            }
            default -> mod = pd.constModule;
        }
        return mod;
    }

    private static Catalog.ModuleDef reject(Outcome out, int reason) {
        out.reason = reason;
        return null;
    }

    private void resetVals(int n) {
        for (int i = 0; i < n; i++) {
            valS[i] = -1;
            valE[i] = -1;
            seen[i] = false;
        }
    }

    /**
     * delimited 칸을 칸 번호대로 넣는다. field_count_rules: 칸이 모자라면 있는 만큼 매핑하고, 넘치면 초과분은 raw에만
     * 남는다. 끝 구분자 때문에 생긴 빈 칸은 값이 없으니 세지 않는다 (parsers/parse-rules.json).
     */
    private void assignPositional(Catalog.ModuleDef mod) {
        int toks = sc.posCount();
        int declared = mod.colCount;
        boolean extraWithValue = false;
        for (int t = declared; t < toks; t++) {
            if (sc.posEnd(t) > sc.posStart(t)) {
                extraWithValue = true;
                break;
            }
        }
        partial = toks < declared || extraWithValue;
        int base = sc.base();
        int usable = Math.min(toks, declared);
        for (int t = 0; t < usable; t++) {
            if (sc.posEnd(t) > sc.posStart(t)) {
                valS[t] = base + sc.posStart(t);
                valE[t] = base + sc.posEnd(t);
            }
        }
    }

    /**
     * 이름 칸(봉투·헤더·본문 키)을 모듈 칸에 넣는다. 정적 이름은 기동 때 푼 표로, 동적 이름은 칸 이름 표로 찾는다. 칸이
     * 없는 본문 키는 raw에만 남고 PARTIAL이다. 칸이 없는 봉투·헤더 칸은 그 모듈이 쓰지 않는 값이라 표시하지 않는다. 빈
     * 값은 값 없음이다. 같은 칸에 두 번째 값이 오면 duplicate_key 정책을 따른다(Go와 같다). 거절이면 false.
     */
    private boolean assignNamed(Catalog.ModuleDef mod, Catalog.ParserDef pd) {
        int base = sc.base();
        for (int i = 0; i < sc.namedCount(); i++) {
            int col = -1;
            int st = sc.namedStatic(i);
            if (st >= 0) {
                col = mod.staticCols[st];
            } else {
                Integer c = mod.byName.get(src, base + sc.keyStart(i), sc.keyEnd(i) - sc.keyStart(i));
                if (c != null) {
                    col = c;
                } else {
                    partial = true;
                }
            }
            if (col < 0) {
                continue;
            }
            if (seen[col]) {
                if (pd.duplicateKey == Catalog.DUP_FIRST) {
                    continue;
                }
                if (pd.duplicateKey == Catalog.DUP_REJECT) {
                    return false;
                }
            }
            seen[col] = true;
            if (sc.valEnd(i) > sc.valStart(i)) {
                valS[col] = base + sc.valStart(i);
                valE[col] = base + sc.valEnd(i);
            } else {
                valS[col] = -1;
                valE[col] = -1;
            }
        }
        return true;
    }

    // --- 정규화 ----------------------------------------------------------------------------------

    /**
     * 가른 칸 → 공통·카테고리·장비 고유 필드. 규칙의 원천은 생성물의 매핑 표와 schema/README.md §11의 실행 순서다.
     * 변환에 실패하거나 사전에 없는 코드를 만나면 값을 버리지 않는다 — 원래 문자열을 raw.&lt;칸&gt;으로 보존하고
     * FLAG_PARSE_PARTIAL을 세운다 (schema/model/transforms.json).
     */
    private void normalize(Catalog.ModuleDef mod) {
        outs = 0;
        for (int i = 0; i < mod.colCount; i++) {
            rawSet[i] = false;
        }
        // category는 module_id로 정해지는 공통 필드다. ingest가 채운다.
        int f = newOut(FieldIds.CATEGORY, K_STR);
        setBytes(f, mod.category, 0, mod.category.length);
        outs++;

        for (Catalog.Rule r : mod.rules) {
            applyRule(r);
        }

        // 매핑이 쓰지 않은 칸은 원래 이름을 유지한 장비 고유 필드가 된다 (3계층).
        for (int i = 0; i < mod.colCount; i++) {
            if (mod.colMapped[i] || valS[i] < 0) {
                continue;
            }
            f = newOut(mod.colFieldId[i], K_STR);
            boolean ok;
            if (mod.colType[i] == Catalog.T_TIMESTAMP) {
                ok = conv.convertTime(src, valS[i], valE[i] - valS[i], mod.colTime[i]);
                outKind[f] = K_TS;
                outN[f] = conv.num;
            } else {
                ok = convert(f, mod.colType[i], src, valS[i], valE[i] - valS[i]);
            }
            if (!ok) {
                addRaw(i, mod.colRawFieldId[i]);
                continue;
            }
            outs++;
        }

        sortOuts();
        for (int k = 0; k < outs; k++) {
            int o = order[k];
            if (outKind[o] == K_COUNTRY) {
                outKind[o] = K_STR;
                setBytes(o, outIp, o * 16, 2);
            }
            writeField(o);
        }
    }

    /** 다음 자리를 비우고 번호를 돌려준다. 확정은 호출자가 {@code outs++}로 한다. */
    private int newOut(int id, int kind) {
        int f = outs;
        outId[f] = id;
        outKind[f] = kind;
        outBuf[f] = null;
        outOff[f] = 0;
        outLen[f] = 0;
        outN[f] = 0;
        outF[f] = 0;
        outIpLen[f] = 0;
        return f;
    }

    private void setBytes(int f, byte[] b, int off, int len) {
        outBuf[f] = b;
        outOff[f] = off;
        outLen[f] = len;
    }

    /**
     * field_id 오름차순으로 정렬한다(spec/journal/README.md §2 권고). 대부분 이미 정렬되어 있어(규칙·칸이 번호 순)
     * 삽입 정렬이 거의 선형이고 할당이 없다. 같은 번호의 순서는 지킨다(안정).
     */
    private void sortOuts() {
        for (int i = 0; i < outs; i++) {
            order[i] = i;
        }
        for (int i = 1; i < outs; i++) {
            for (int j = i; j > 0 && outId[order[j - 1]] > outId[order[j]]; j--) {
                int t = order[j - 1];
                order[j - 1] = order[j];
                order[j] = t;
            }
        }
    }

    /**
     * 칸 {@code col}의 원래 값을 raw.&lt;칸&gt;으로 담는다. 같은 칸을 두 규칙이 쓰다 둘 다 실패해도 한 번만 담는다
     * (같은 field_id를 두 번 담지 않는다, spec/journal/README.md §2).
     */
    private void addRaw(int col, int rawId) {
        partial = true;
        if (rawSet[col]) {
            return;
        }
        rawSet[col] = true;
        int f = newOut(rawId, K_STR);
        setBytes(f, src, valS[col], valE[col] - valS[col]);
        outs++;
    }

    private void applyRule(Catalog.Rule r) {
        int f = newOut(r.target, K_I64);
        switch (r.transform) {
            case Catalog.X_CONST -> {
                if (r.constStr != null) {
                    outKind[f] = K_STR;
                    setBytes(f, r.constStr, 0, r.constStr.length);
                } else {
                    outKind[f] = r.type == Catalog.T_TIMESTAMP ? K_TS : r.type == Catalog.T_BOOL ? K_BOOL : K_I64;
                    outN[f] = r.constInt;
                }
            }
            case Catalog.X_COPY -> {
                int c = r.from[0];
                if (valS[c] < 0) {
                    return;
                }
                if (!convert(f, r.type, src, valS[c], valE[c] - valS[c])) {
                    addRaw(c, r.rawFieldIds[0]);
                    return;
                }
            }
            case Catalog.X_DICT -> {
                int c = r.from[0];
                if (valS[c] < 0) {
                    return;
                }
                if (!lookup(f, r, src, valS[c], valE[c] - valS[c])) {
                    addRaw(c, r.rawFieldIds[0]);
                    return;
                }
            }
            case Catalog.X_TIME -> {
                int c = r.from[0];
                if (valS[c] < 0) {
                    return; // 첫 칸이 비었다. 아무것도 담지 않는다
                }
                if (!timeRule(r)) {
                    addRaw(c, r.rawFieldIds[0]);
                    return;
                }
                if (r.eventTime) {
                    eventTimeUs = conv.num; // 헤더 칸이다. Field로 중복해 담지 않는다
                    eventTimeKnown = true;
                    return;
                }
                outKind[f] = K_TS;
                outN[f] = conv.num;
            }
            case Catalog.X_SUM -> {
                long total = 0;
                boolean any = false;
                for (int k = 0; k < r.from.length; k++) {
                    int c = r.from[k];
                    if (valS[c] < 0) {
                        continue;
                    }
                    boolean ok = conv.parseInt64(src, valS[c], valE[c] - valS[c]);
                    long n = conv.num;
                    // 적대적 입력이 합계를 넘치게 할 수 있다. 그 필드만 비우고 원값을 남긴다.
                    if (!ok || (n > 0 && total > Long.MAX_VALUE - n) || (n < 0 && total < Long.MIN_VALUE - n)) {
                        addRaw(c, r.rawFieldIds[k]);
                        return;
                    }
                    total += n;
                    any = true;
                }
                if (!any) {
                    return;
                }
                outKind[f] = K_I64;
                outN[f] = total;
            }
            default -> {
                return; // Catalog가 다른 변환을 만들지 않는다
            }
        }
        if (r.eventTime) {
            // time이 아닌 변환으로 event_time을 채우는 매핑은 Catalog가 만들지 않지만, 혹시 오면 헤더에 담는다.
            eventTimeUs = outN[f];
            eventTimeKnown = true;
            return;
        }
        outs++;
    }

    /** time 변환. 첫 칸은 있다(호출자가 확인). 결과는 {@code conv.num}. */
    private boolean timeRule(Catalog.Rule r) {
        int c0 = r.from[0];
        if (r.time != Catalog.TF_YYYYMMDD_HHMMSS) {
            return conv.convertTime(src, valS[c0], valE[c0] - valS[c0], r.time);
        }
        int c1 = r.from[1];
        if (valS[c1] < 0) {
            return false;
        }
        int mOff = 0;
        int mLen = -1;
        if (r.from.length > 2 && valS[r.from[2]] >= 0) { // 밀리초 칸은 선택이다
            mOff = valS[r.from[2]];
            mLen = valE[r.from[2]] - mOff;
        }
        return conv.parseYmdHms(src, valS[c0], valE[c0] - valS[c0], src, valS[c1], valE[c1] - valS[c1],
                src, mOff, mLen);
    }

    /** 코드값 사전으로 바꾼다. 사전에 없으면 false. */
    private boolean lookup(int f, Catalog.Rule r, byte[] b, int off, int len) {
        byte[] key = b;
        int keyOff = off;
        if (r.dict.caseInsensitive) {
            if (len > upper.length) {
                return false; // 사전 키는 짧다. 이보다 긴 토막은 사전에 있을 수 없다
            }
            for (int i = 0; i < len; i++) {
                upper[i] = Convert.upperAscii(b[off + i]);
            }
            key = upper;
            keyOff = 0;
        }
        Object v = r.dict.values.get(key, keyOff, len);
        if (v == null) {
            return false;
        }
        if (!r.dict.ints) {
            byte[] mapped = (byte[]) v;
            return convert(f, r.type, mapped, 0, mapped.length);
        }
        long n = (Long) v;
        switch (r.type) {
            case Catalog.T_INT32 -> {
                if (n < Integer.MIN_VALUE || n > Integer.MAX_VALUE) {
                    return false;
                }
                outKind[f] = K_I64;
            }
            case Catalog.T_INT64 -> outKind[f] = K_I64;
            case Catalog.T_TIMESTAMP -> outKind[f] = K_TS;
            default -> {
                return false;
            }
        }
        outN[f] = n;
        return true;
    }

    /** 원문을 표준 타입으로 바꿔 자리 {@code f}에 담는다. 실패하면 false. */
    private boolean convert(int f, int type, byte[] b, int off, int len) {
        switch (type) {
            case Catalog.T_STRING -> {
                outKind[f] = K_STR;
                setBytes(f, b, off, len);
                return true;
            }
            case Catalog.T_COUNTRY -> {
                if (!conv.parseCountry(b, off, len)) {
                    return false;
                }
                outKind[f] = K_COUNTRY;
                outIp[f * 16] = conv.country0;
                outIp[f * 16 + 1] = conv.country1;
                return true;
            }
            case Catalog.T_INT32, Catalog.T_INT64 -> {
                outKind[f] = K_I64;
                boolean ok = type == Catalog.T_INT32 ? conv.parseInt32(b, off, len) : conv.parseInt64(b, off, len);
                outN[f] = conv.num;
                return ok;
            }
            case Catalog.T_TIMESTAMP -> {
                // 매핑의 copy로 timestamp를 채우면 값을 이미 마이크로초로 본다(기준 구현과 같다).
                outKind[f] = K_TS;
                boolean ok = conv.parseInt64(b, off, len);
                outN[f] = conv.num;
                return ok;
            }
            case Catalog.T_DOUBLE -> {
                outKind[f] = K_F64;
                boolean ok = conv.parseDouble(b, off, len);
                outF[f] = conv.dbl;
                return ok;
            }
            case Catalog.T_BOOL -> {
                outKind[f] = K_BOOL;
                boolean ok = conv.parseBool(b, off, len);
                outN[f] = conv.num;
                return ok;
            }
            case Catalog.T_IP -> {
                if (!conv.parseIp(b, off, len)) {
                    return false;
                }
                outKind[f] = K_IP;
                System.arraycopy(conv.ip, 0, outIp, f * 16, conv.ipLen);
                outIpLen[f] = conv.ipLen;
                return true;
            }
            case Catalog.T_STRING_LIST -> {
                outKind[f] = K_STR_LIST;
                setBytes(f, b, off, len);
                return true;
            }
            case Catalog.T_INT64_LIST -> {
                outKind[f] = K_I64_LIST;
                setBytes(f, b, off, len);
                startItems(off, off + len);
                while (nextItem(b)) {
                    if (!conv.parseInt64(b, itS, itE - itS)) {
                        return false;
                    }
                }
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    // --- 인코딩 ----------------------------------------------------------------------------------

    /**
     * 쉼표로 가르고 앞뒤 공백(제어문자 포함, ≤ ' ')을 벗긴 빈 아닌 항목을 차례로 돈다. 기준 구현의 splitList
     * (Java {@code String.trim})와 같다. {@link #nextItem}이 다음 항목을 {@code [itS, itE)}에 둔다.
     */
    private void startItems(int off, int end) {
        itCur = off;
        itEnd = end;
    }

    private boolean nextItem(byte[] b) {
        while (itCur <= itEnd) {
            int start = itCur;
            int i = start;
            while (i < itEnd && b[i] != ',') {
                i++;
            }
            itCur = i + 1;
            int s = start;
            int e = i;
            while (s < e && (b[s] & 0xff) <= ' ') {
                s++;
            }
            while (e > s && (b[e - 1] & 0xff) <= ' ') {
                e--;
            }
            if (e > s) {
                itS = s;
                itE = e;
                return true;
            }
        }
        return false;
    }

    private static int sizeVarint(long v) {
        int n = 1;
        while ((v & ~0x7FL) != 0) {
            v >>>= 7;
            n++;
        }
        return n;
    }

    /** 태그 하나와 길이 접두 본문의 크기. 이 메시지의 필드 번호는 전부 15 이하라 태그가 1바이트다. */
    private static int sizeBytes(int len) {
        return sizeVarint(len) + len;
    }

    private int listBodyLen(int f) {
        byte[] b = outBuf[f];
        startItems(outOff[f], outOff[f] + outLen[f]);
        if (outKind[f] == K_STR_LIST) {
            int n = 0;
            while (nextItem(b)) {
                n += 1 + sizeBytes(Utf8.fixedLength(b, itS, itE - itS));
            }
            return n;
        }
        int packed = 0;
        while (nextItem(b)) {
            conv.parseInt64(b, itS, itE - itS); // 담기 전에 검사를 통과한 값이다
            packed += sizeVarint(conv.num);
        }
        return packed == 0 ? 0 : 1 + sizeBytes(packed);
    }

    private int fieldBodyLen(int f) {
        int n = 1 + sizeVarint(outId[f] & 0xFFFFFFFFL);
        return n + switch (outKind[f]) {
            case K_STR -> 1 + sizeBytes(Utf8.fixedLength(outBuf[f], outOff[f], outLen[f]));
            case K_I64, K_TS, K_BOOL -> 1 + sizeVarint(outN[f]);
            case K_F64 -> 1 + 8;
            case K_IP -> 1 + sizeBytes(outIpLen[f]);
            case K_STR_LIST, K_I64_LIST -> 1 + sizeBytes(listBodyLen(f));
            default -> 0;
        };
    }

    private void putStr(int number, byte[] b, int off, int len) {
        fields.putTag(number, WIRE_BYTES);
        fields.putVarint(Utf8.fixedLength(b, off, len));
        Utf8.appendFixed(fields, b, off, len);
    }

    /** JournalRecord.fields 원소 하나(태그 포함)를 {@link #fields}에 쓴다. */
    private void writeField(int f) {
        fields.putTag(REC_FIELDS, WIRE_BYTES);
        fields.putVarint(fieldBodyLen(f));
        fields.putTag(F_ID, WIRE_VARINT);
        fields.putVarint(outId[f] & 0xFFFFFFFFL);
        switch (outKind[f]) {
            case K_STR -> putStr(F_STR, outBuf[f], outOff[f], outLen[f]);
            case K_I64 -> {
                fields.putTag(F_I64, WIRE_VARINT);
                fields.putVarint(outN[f]);
            }
            case K_TS -> {
                fields.putTag(F_TS_US, WIRE_VARINT);
                fields.putVarint(outN[f]);
            }
            case K_BOOL -> {
                fields.putTag(F_B, WIRE_VARINT);
                fields.putVarint(outN[f]);
            }
            case K_F64 -> {
                fields.putTag(F_F64, WIRE_FIXED64);
                fields.putFixed64(Double.doubleToRawLongBits(outF[f]));
            }
            case K_IP -> {
                fields.putTag(F_IP, WIRE_BYTES);
                fields.putVarint(outIpLen[f]);
                fields.put(outIp, f * 16, outIpLen[f]);
            }
            case K_STR_LIST -> {
                fields.putTag(F_STR_LIST, WIRE_BYTES);
                fields.putVarint(listBodyLen(f));
                byte[] b = outBuf[f];
                startItems(outOff[f], outOff[f] + outLen[f]);
                while (nextItem(b)) {
                    putStr(LIST_VALUES, b, itS, itE - itS);
                }
            }
            case K_I64_LIST -> writeInt64List(f);
            default -> {
                // newOut이 정한 종류뿐이다
            }
        }
    }

    private void writeInt64List(int f) {
        fields.putTag(F_I64_LIST, WIRE_BYTES);
        int body = listBodyLen(f);
        fields.putVarint(body);
        if (body == 0) {
            return;
        }
        int packed = body - 1;
        packed -= sizeVarint(packed); // sizeBytes = 길이 varint + 내용
        fields.putTag(LIST_VALUES, WIRE_BYTES);
        fields.putVarint(packed);
        byte[] b = outBuf[f];
        startItems(outOff[f], outOff[f] + outLen[f]);
        while (nextItem(b)) {
            conv.parseInt64(b, itS, itE - itS);
            fields.putVarint(conv.num);
        }
    }

    // --- 진단·테스트용 -------------------------------------------------------------------------

    /** 마지막 줄에서 칸 {@code col}의 값이 있었는가. 골든 테스트가 가른 칸을 대조할 때 쓴다. */
    public boolean hasValue(int col) {
        return valS[col] >= 0;
    }

    /** 마지막 줄에서 칸 {@code col}의 값(UTF-8 해석). 할당한다 — 테스트·진단용이다. */
    public String valueText(int col) {
        return new String(src, valS[col], valE[col] - valS[col], StandardCharsets.UTF_8);
    }

    /** 이 파서가 정한 raw 상한. */
    public int maxRawBytes() {
        return maxRawBytes;
    }
}
