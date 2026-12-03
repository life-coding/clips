package dev.clipsplatform.data.journal;

import static dev.clipsplatform.data.journal.JournalRecordDecoder.FIELD_B;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.FIELD_F64;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.FIELD_FIELD_ID;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.FIELD_I64;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.FIELD_I64_LIST;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.FIELD_IP;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.FIELD_STR;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.FIELD_STR_LIST;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.FIELD_TS_US;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.LIST_VALUES;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.RECORD_DEVICE_ID;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.RECORD_DEVICE_TYPE;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.RECORD_EVENT_TIME_US;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.RECORD_FIELDS;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.RECORD_FLAGS;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.RECORD_MODULE_ID;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.RECORD_RAW;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.RECORD_RECV_TIME_US;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.RECORD_SCHEMA_VERSION;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.RECORD_SITE_ID;
import static dev.clipsplatform.data.journal.JournalRecordDecoder.RECORD_TENANT_ID;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Arrays;

/**
 * {@code JournalRecord}({@code spec/journal/record.proto}) 하나를 <b>재사용하며</b> 채우고 protobuf로
 * 직렬화한다. {@link JournalWriter#append(JournalRecordBuilder)}의 입력이다.
 *
 * <h2>왜 생성 코드가 아닌가</h2>
 *
 * <p>reader가 protobuf-java를 쓰지 않는 이유({@code journal/java/README.md} 설계 결정 2)와 같다:
 * proto3 생성 메시지는 불변이라 레코드마다 새로 만들어야 한다. 이 빌더는 {@link #reset()} 뒤 다시
 * 채우므로 예열 뒤에는 할당이 없다. 필드 번호는 {@link JournalRecordDecoder}의 상수를 그대로 쓴다 —
 * 그 상수는 {@code RecordProtoFieldNumberTest}가 {@code record.proto}와 대조한다(C2). 그래서
 * proto가 바뀌면 디코더와 인코더가 함께 깨진다.
 *
 * <h2>바이트 규칙 (Go {@code proto.Marshal}과 같게)</h2>
 *
 * <ul>
 *   <li>필드 번호 순서로 쓴다. proto3 스칼라는 0이면 생략한다({@code raw}도 비면 생략).
 *   <li>{@code oneof} 값은 0이어도 쓴다(존재가 의미다). 목록은 비어도 {@code Field}에 담긴다.
 *   <li>{@code Int64List.values}는 packed다(proto3 기본).
 * </ul>
 *
 * <p>Go writer가 같은 레코드를 쓴 바이트와 같은지는 Go 쪽 {@code TestJavaWrittenFixture}가 본다.
 *
 * <h2>참조 계약</h2>
 *
 * <p>{@code byte[]}를 받는 메서드({@link #raw}, {@link #addString(int, byte[], int, int)},
 * {@link #addIp}, {@link #addStringListValue(byte[], int, int)})는 <b>복사하지 않고 가리킨다.</b>
 * 파서가 수신 버퍼의 구간을 그대로 넘겨 복사를 없애기 위한 것이다. 그 구간은
 * {@code append}가 돌아올 때까지 바뀌면 안 된다. {@link CharSequence}를 받는 메서드는 빌더 안
 * 버퍼로 UTF-8 인코딩해 복사한다.
 *
 * <h2>입력 검증</h2>
 *
 * <p>문자열은 <b>올바른 UTF-8이어야 한다.</b> proto3 {@code string}은 UTF-8이 아니면 Go
 * {@code proto.Unmarshal}이 거절하므로, 그대로 쓰면 Go 소비자가 읽지 못하는 레코드가 된다. 그래서
 * 넣을 때 검사해 {@link IllegalArgumentException}을 던진다(메시지에 값은 넣지 않는다 — 로그 내용은
 * 개인정보일 수 있다, docs/coding-rules.md §3.5). {@code field_id} 0은 "미지정"이라 거절한다.
 *
 * <p>스레드 안전하지 않다. 생산자 스레드마다 하나를 재사용한다.
 */
public final class JournalRecordBuilder {

    // 필드 값 종류. FieldView.Kind와 같은 의미지만 배열에 담으려고 byte로 둔다.
    private static final byte K_STR = 1;
    private static final byte K_I64 = 2;
    private static final byte K_F64 = 3;
    private static final byte K_BOOL = 4;
    private static final byte K_IP = 5;
    private static final byte K_TS = 6;
    private static final byte K_STR_LIST = 7;
    private static final byte K_I64_LIST = 8;

    private static final int WT_VARINT = 0;
    private static final int WT_FIXED64 = 1;
    private static final int WT_LEN = 2;

    private static final byte[] EMPTY = new byte[0];

    static {
        // 크기 계산(varintField, fieldMessageSize)이 태그를 1바이트로 센다. 필드 번호가 15를 넘으면
        // 그 가정이 깨져 길이 접두어가 틀린 레코드를 쓰게 되므로, 클래스를 쓰기 전에 막는다.
        int[] numbers = {
            RECORD_EVENT_TIME_US, RECORD_RECV_TIME_US, RECORD_TENANT_ID, RECORD_SITE_ID,
            RECORD_DEVICE_ID, RECORD_DEVICE_TYPE, RECORD_MODULE_ID, RECORD_SCHEMA_VERSION,
            RECORD_FLAGS, RECORD_RAW, RECORD_FIELDS, FIELD_FIELD_ID, FIELD_STR, FIELD_I64,
            FIELD_F64, FIELD_B, FIELD_IP, FIELD_TS_US, FIELD_STR_LIST, FIELD_I64_LIST, LIST_VALUES
        };
        for (int n : numbers) {
            if (n < 1 || n > 15) {
                throw new IllegalStateException("필드 번호 " + n + ": 인코더는 1바이트 태그(1..15)만 센다");
            }
        }
    }

    private long eventTimeUs;
    private long recvTimeUs;
    private int tenantId;
    private int siteId;
    private long deviceId;
    private int deviceType;
    private int moduleId;
    private int schemaVersion;
    private int flags;

    private byte[] rawBuf = EMPTY;
    private int rawOff;
    private int rawLen;

    // --- 필드: 평행 배열. 객체를 만들지 않으려고 Field를 클래스로 두지 않는다 ---
    private int fieldCount;
    private int[] fieldIds = new int[16];
    private byte[] kinds = new byte[16];
    /** i64·ts·bool·f64(비트) 값. 목록이면 목록 원소의 시작 인덱스. */
    private long[] longs = new long[16];
    /** str·ip가 가리키는 배열. {@code null}이면 {@link #arena}를 가리킨다(아래 이유). */
    private byte[][] refs = new byte[16][];
    /** str·ip의 시작 위치. */
    private int[] offs = new int[16];
    /** str·ip의 길이. 목록이면 원소 수. */
    private int[] lens = new int[16];
    /** {@link #prepare()}가 계산한 {@code Field} 메시지 크기. 인코딩이 다시 쓴다. */
    private int[] sizes = new int[16];

    // --- 목록 원소 ---
    private int elemCount;
    private long[] elemLongs = new long[32];
    private byte[][] elemRefs = new byte[32][];
    private int[] elemOffs = new int[32];
    private int[] elemLens = new int[32];

    /** 지금 원소를 받는 목록 필드의 인덱스. 없으면 -1. */
    private int openList = -1;

    /**
     * {@link CharSequence}에서 인코딩한 UTF-8을 담는 버퍼.
     *
     * <p>왜 {@code refs}에 {@code null}로 표시하는가: 버퍼가 커지면 배열이 바뀌므로 배열 참조를 저장하면
     * 낡은 배열을 가리키게 된다. {@code null}을 "지금의 arena"로 읽으면 그 문제가 없다.
     */
    private byte[] arena = new byte[256];
    private int arenaLen;

    private int preparedSize = -1;

    /** 빈 빌더를 만든다. 생산자 스레드마다 하나를 만들어 재사용한다. */
    public JournalRecordBuilder() {
        // 상태는 필드 초기화가 만든다. 명시적 생성자는 공개 API의 계약 주석 자리다.
    }

    /** 모든 값을 지운다. 버퍼는 유지한다(다음 레코드에서 할당하지 않는다). */
    public JournalRecordBuilder reset() {
        eventTimeUs = 0;
        recvTimeUs = 0;
        tenantId = 0;
        siteId = 0;
        deviceId = 0;
        deviceType = 0;
        moduleId = 0;
        schemaVersion = 0;
        flags = 0;
        rawBuf = EMPTY;
        rawOff = 0;
        rawLen = 0;
        // 가리키던 배열을 붙잡아 두지 않는다. 큰 수신 버퍼가 GC되지 못하는 일을 막는다.
        Arrays.fill(refs, 0, fieldCount, null);
        Arrays.fill(elemRefs, 0, elemCount, null);
        fieldCount = 0;
        elemCount = 0;
        openList = -1;
        arenaLen = 0;
        preparedSize = -1;
        return this;
    }

    // --- 고정 헤더 ------------------------------------------------------------

    /** {@code event_time_us}. epoch 마이크로초(UTC). */
    public JournalRecordBuilder eventTimeUs(long v) {
        eventTimeUs = v;
        preparedSize = -1;
        return this;
    }

    /** {@code event_time_us}의 현재 값. writer가 블록 min/max에 쓴다. */
    public long eventTimeUs() {
        return eventTimeUs;
    }

    /** {@code recv_time_us}. */
    public JournalRecordBuilder recvTimeUs(long v) {
        recvTimeUs = v;
        preparedSize = -1;
        return this;
    }

    /** {@code tenant_id} (u32). 온프레미스는 0 (ADR-0002). */
    public JournalRecordBuilder tenantId(int v) {
        tenantId = v;
        preparedSize = -1;
        return this;
    }

    /** {@code site_id} (u32). */
    public JournalRecordBuilder siteId(int v) {
        siteId = v;
        preparedSize = -1;
        return this;
    }

    /** {@code device_id} (u64). */
    public JournalRecordBuilder deviceId(long v) {
        deviceId = v;
        preparedSize = -1;
        return this;
    }

    /** {@code device_type} (u32). */
    public JournalRecordBuilder deviceType(int v) {
        deviceType = v;
        preparedSize = -1;
        return this;
    }

    /** {@code module_id} (u32). */
    public JournalRecordBuilder moduleId(int v) {
        moduleId = v;
        preparedSize = -1;
        return this;
    }

    /** {@code schema_version} (u32). */
    public JournalRecordBuilder schemaVersion(int v) {
        schemaVersion = v;
        preparedSize = -1;
        return this;
    }

    /** {@code flags} (u32). 비트 의미는 {@code record.proto}의 {@code Flag}. */
    public JournalRecordBuilder flags(int v) {
        flags = v;
        preparedSize = -1;
        return this;
    }

    /** {@code raw}. <b>가리키기만 한다</b>(클래스 주석 참조 계약). */
    @SuppressFBWarnings(
            value = "EI_EXPOSE_REP2",
            justification =
                    "수신 버퍼를 복사하지 않고 가리키는 것이 이 메서드의 목적이다(레코드마다 raw를 복사하지 않는다, "
                            + "AGENTS.md §5.6). 유효 기간(append가 돌아올 때까지)은 클래스 주석이 계약으로 적어 두었다")
    public JournalRecordBuilder raw(byte[] buf, int off, int len) {
        checkRange(buf, off, len);
        rawBuf = buf;
        rawOff = off;
        rawLen = len;
        preparedSize = -1;
        return this;
    }

    /** {@code raw} 전체. <b>가리키기만 한다.</b> */
    public JournalRecordBuilder raw(byte[] buf) {
        return raw(buf, 0, buf.length);
    }

    // --- 필드 -----------------------------------------------------------------

    /** {@code str} 필드. UTF-8 바이트 구간을 <b>가리킨다.</b> */
    public JournalRecordBuilder addString(int fieldId, byte[] utf8, int off, int len) {
        checkRange(utf8, off, len);
        requireUtf8(utf8, off, len, fieldId);
        int i = addField(fieldId, K_STR);
        refs[i] = utf8;
        offs[i] = off;
        lens[i] = len;
        return this;
    }

    /** {@code str} 필드. UTF-8로 인코딩해 빌더 안에 복사한다. */
    public JournalRecordBuilder addString(int fieldId, CharSequence value) {
        int start = encodeToArena(value, fieldId);
        int i = addField(fieldId, K_STR);
        refs[i] = null;
        offs[i] = start;
        lens[i] = arenaLen - start;
        return this;
    }

    /** {@code i64} 필드(표준 타입 int32·int64). */
    public JournalRecordBuilder addInt64(int fieldId, long value) {
        // 인덱스를 먼저 받아 둔다. `longs[addField(...)] = v`로 쓰면 Java는 배열 참조 `longs`를
        // addField 호출 전에 평가한다(JLS 15.26.1). addField가 배열을 키우면 값이 옛 배열에 쓰여
        // 17번째 필드에서 ArrayIndexOutOfBoundsException이 난다(필드가 16개를 넘는 레코드).
        int i = addField(fieldId, K_I64);
        longs[i] = value;
        return this;
    }

    /** {@code f64} 필드. */
    public JournalRecordBuilder addDouble(int fieldId, double value) {
        // 인덱스를 먼저 받는다 — addInt64의 주석(JLS 15.26.1) 참고.
        int i = addField(fieldId, K_F64);
        longs[i] = Double.doubleToRawLongBits(value);
        return this;
    }

    /** {@code b} 필드. */
    public JournalRecordBuilder addBool(int fieldId, boolean value) {
        // 인덱스를 먼저 받는다 — addInt64의 주석(JLS 15.26.1) 참고.
        int i = addField(fieldId, K_BOOL);
        longs[i] = value ? 1 : 0;
        return this;
    }

    /**
     * {@code ip} 필드. 네트워크 바이트 순서 4바이트(IPv4) 또는 16바이트(IPv6)를 <b>가리킨다.</b>
     *
     * <p>길이를 검사하지 않는다. Go writer도 검사하지 않고(형식 위반 판단은 소비자 몫이다,
     * {@link FieldView#ipBytes()}), 같은 레코드에 대해 두 writer가 다르게 동작하면 안 된다.
     */
    public JournalRecordBuilder addIp(int fieldId, byte[] ip, int off, int len) {
        checkRange(ip, off, len);
        int i = addField(fieldId, K_IP);
        refs[i] = ip;
        offs[i] = off;
        lens[i] = len;
        return this;
    }

    /** {@code ts_us} 필드. epoch 마이크로초(UTC). */
    public JournalRecordBuilder addTimestampMicros(int fieldId, long value) {
        // 인덱스를 먼저 받는다 — addInt64의 주석(JLS 15.26.1) 참고.
        int i = addField(fieldId, K_TS);
        longs[i] = value;
        return this;
    }

    /** {@code str_list} 필드를 연다. 뒤이어 {@code addStringListValue}로 원소를 넣는다(0개도 된다). */
    public JournalRecordBuilder beginStringList(int fieldId) {
        int i = addField(fieldId, K_STR_LIST);
        longs[i] = elemCount;
        lens[i] = 0;
        openList = i;
        return this;
    }

    /** 열린 {@code str_list}에 UTF-8 구간 하나를 <b>가리켜</b> 넣는다. */
    public JournalRecordBuilder addStringListValue(byte[] utf8, int off, int len) {
        checkRange(utf8, off, len);
        int list = requireOpenList(K_STR_LIST);
        requireUtf8(utf8, off, len, fieldIds[list]);
        int e = addElem(list);
        elemRefs[e] = utf8;
        elemOffs[e] = off;
        elemLens[e] = len;
        return this;
    }

    /** 열린 {@code str_list}에 문자열 하나를 UTF-8로 복사해 넣는다. */
    public JournalRecordBuilder addStringListValue(CharSequence value) {
        int list = requireOpenList(K_STR_LIST);
        int start = encodeToArena(value, fieldIds[list]);
        int e = addElem(list);
        elemRefs[e] = null;
        elemOffs[e] = start;
        elemLens[e] = arenaLen - start;
        return this;
    }

    /** {@code i64_list} 필드를 연다. 뒤이어 {@link #addInt64ListValue}로 원소를 넣는다. */
    public JournalRecordBuilder beginInt64List(int fieldId) {
        int i = addField(fieldId, K_I64_LIST);
        longs[i] = elemCount;
        lens[i] = 0;
        openList = i;
        return this;
    }

    /** 열린 {@code i64_list}에 값 하나를 넣는다. */
    public JournalRecordBuilder addInt64ListValue(long value) {
        int list = requireOpenList(K_I64_LIST);
        elemLongs[addElem(list)] = value;
        return this;
    }

    /** 지금까지 넣은 필드 수. */
    public int fieldCount() {
        return fieldCount;
    }

    // --- 직렬화 ---------------------------------------------------------------

    /**
     * 직렬화한 바이트 수를 계산하고 인코딩 준비를 한다. {@link #encodeTo}보다 먼저 부른다.
     * 값을 바꾸지 않는 한 다시 계산하지 않는다.
     */
    int prepare() {
        if (preparedSize >= 0) {
            return preparedSize;
        }
        long size = 0;
        size += varintField(eventTimeUs);
        size += varintField(recvTimeUs);
        size += varintField(u32(tenantId));
        size += varintField(u32(siteId));
        size += varintField(deviceId);
        size += varintField(u32(deviceType));
        size += varintField(u32(moduleId));
        size += varintField(u32(schemaVersion));
        size += varintField(u32(flags));
        if (rawLen > 0) {
            size += 1 + varintSize(rawLen) + rawLen;
        }
        for (int i = 0; i < fieldCount; i++) {
            int fieldSize = fieldMessageSize(i);
            sizes[i] = fieldSize;
            size += 1 + varintSize(fieldSize) + (long) fieldSize;
        }
        if (size > Integer.MAX_VALUE) {
            // 상한(max_record_bytes, 최대 1MiB)을 한참 넘는다. writer가 크기로 거절하도록 최대값을 준다.
            size = Integer.MAX_VALUE;
        }
        preparedSize = (int) size;
        return preparedSize;
    }

    /**
     * {@code dst[off..]}에 직렬화한다. {@link #prepare()}가 준 만큼의 자리가 있어야 한다.
     *
     * @return 쓴 뒤의 위치
     */
    int encodeTo(byte[] dst, int off) {
        prepare();
        int p = off;
        p = putVarintField(dst, p, RECORD_EVENT_TIME_US, eventTimeUs);
        p = putVarintField(dst, p, RECORD_RECV_TIME_US, recvTimeUs);
        p = putVarintField(dst, p, RECORD_TENANT_ID, u32(tenantId));
        p = putVarintField(dst, p, RECORD_SITE_ID, u32(siteId));
        p = putVarintField(dst, p, RECORD_DEVICE_ID, deviceId);
        p = putVarintField(dst, p, RECORD_DEVICE_TYPE, u32(deviceType));
        p = putVarintField(dst, p, RECORD_MODULE_ID, u32(moduleId));
        p = putVarintField(dst, p, RECORD_SCHEMA_VERSION, u32(schemaVersion));
        p = putVarintField(dst, p, RECORD_FLAGS, u32(flags));
        if (rawLen > 0) {
            p = putBytes(dst, p, RECORD_RAW, rawBuf, rawOff, rawLen);
        }
        for (int i = 0; i < fieldCount; i++) {
            p = putTag(dst, p, RECORD_FIELDS, WT_LEN);
            p = putVarint(dst, p, sizes[i]);
            p = encodeField(dst, p, i);
        }
        return p;
    }

    /**
     * 직렬화한 바이트를 새 배열로 돌려준다. <b>할당한다</b> — 테스트와
     * {@link JournalWriter#appendRaw}용 사전 직렬화에 쓴다. 핫 패스는 {@code append}를 쓴다.
     */
    public byte[] toByteArray() {
        byte[] out = new byte[prepare()];
        encodeTo(out, 0);
        return out;
    }

    private int fieldMessageSize(int i) {
        int size = 1 + varintSize(u32(fieldIds[i]));
        switch (kinds[i]) {
            case K_STR, K_IP -> size += 1 + varintSize(lens[i]) + lens[i];
            case K_I64, K_TS -> size += 1 + varintSize(longs[i]);
            case K_F64 -> size += 1 + 8;
            case K_BOOL -> size += 2;
            case K_STR_LIST -> {
                int inner = stringListSize(i);
                size += 1 + varintSize(inner) + inner;
            }
            case K_I64_LIST -> {
                int inner = int64ListSize(i);
                size += 1 + varintSize(inner) + inner;
            }
            default -> throw new IllegalStateException("모르는 필드 종류 " + kinds[i]);
        }
        return size;
    }

    private int stringListSize(int i) {
        int start = (int) longs[i];
        int size = 0;
        for (int e = start; e < start + lens[i]; e++) {
            size += 1 + varintSize(elemLens[e]) + elemLens[e];
        }
        return size;
    }

    /** {@code Int64List} 메시지 크기. 원소가 없으면 packed 묶음 자체를 쓰지 않는다(0). */
    private int int64ListSize(int i) {
        int packed = packedSize(i);
        return lens[i] == 0 ? 0 : 1 + varintSize(packed) + packed;
    }

    private int packedSize(int i) {
        int start = (int) longs[i];
        int size = 0;
        for (int e = start; e < start + lens[i]; e++) {
            size += varintSize(elemLongs[e]);
        }
        return size;
    }

    private int encodeField(byte[] dst, int p, int i) {
        p = putTag(dst, p, FIELD_FIELD_ID, WT_VARINT);
        p = putVarint(dst, p, u32(fieldIds[i]));
        switch (kinds[i]) {
            case K_STR -> p = putBytes(dst, p, FIELD_STR, arrayOf(refs[i]), offs[i], lens[i]);
            case K_IP -> p = putBytes(dst, p, FIELD_IP, refs[i], offs[i], lens[i]);
            case K_I64 -> {
                p = putTag(dst, p, FIELD_I64, WT_VARINT);
                p = putVarint(dst, p, longs[i]);
            }
            case K_TS -> {
                p = putTag(dst, p, FIELD_TS_US, WT_VARINT);
                p = putVarint(dst, p, longs[i]);
            }
            case K_F64 -> {
                p = putTag(dst, p, FIELD_F64, WT_FIXED64);
                LittleEndian.putLong(dst, p, longs[i]);
                p += 8;
            }
            case K_BOOL -> {
                p = putTag(dst, p, FIELD_B, WT_VARINT);
                dst[p++] = (byte) longs[i];
            }
            case K_STR_LIST -> {
                p = putTag(dst, p, FIELD_STR_LIST, WT_LEN);
                p = putVarint(dst, p, stringListSize(i));
                int start = (int) longs[i];
                for (int e = start; e < start + lens[i]; e++) {
                    p = putBytes(dst, p, LIST_VALUES, arrayOf(elemRefs[e]), elemOffs[e], elemLens[e]);
                }
            }
            case K_I64_LIST -> {
                p = putTag(dst, p, FIELD_I64_LIST, WT_LEN);
                p = putVarint(dst, p, int64ListSize(i));
                if (lens[i] > 0) {
                    p = putTag(dst, p, LIST_VALUES, WT_LEN);
                    p = putVarint(dst, p, packedSize(i));
                    int start = (int) longs[i];
                    for (int e = start; e < start + lens[i]; e++) {
                        p = putVarint(dst, p, elemLongs[e]);
                    }
                }
            }
            default -> throw new IllegalStateException("모르는 필드 종류 " + kinds[i]);
        }
        return p;
    }

    private byte[] arrayOf(byte[] ref) {
        return ref == null ? arena : ref;
    }

    // --- 내부: 필드·원소 추가 --------------------------------------------------

    private int addField(int fieldId, byte kind) {
        if (fieldId == 0) {
            throw new IllegalArgumentException("field_id 0은 '미지정'이라 쓰지 않는다 (record.proto Field)");
        }
        if (fieldCount == fieldIds.length) {
            int n = fieldCount * 2;
            fieldIds = Arrays.copyOf(fieldIds, n);
            kinds = Arrays.copyOf(kinds, n);
            longs = Arrays.copyOf(longs, n);
            refs = Arrays.copyOf(refs, n);
            offs = Arrays.copyOf(offs, n);
            lens = Arrays.copyOf(lens, n);
            sizes = Arrays.copyOf(sizes, n);
        }
        int i = fieldCount++;
        fieldIds[i] = fieldId;
        kinds[i] = kind;
        longs[i] = 0;
        refs[i] = null;
        offs[i] = 0;
        lens[i] = 0;
        openList = -1;
        preparedSize = -1;
        return i;
    }

    private int requireOpenList(byte kind) {
        if (openList < 0 || kinds[openList] != kind) {
            throw new IllegalStateException(
                    "열린 %s 목록이 없다. begin…List 바로 뒤에서만 원소를 넣는다"
                            .formatted(kind == K_STR_LIST ? "str_list" : "i64_list"));
        }
        return openList;
    }

    private int addElem(int list) {
        if (elemCount == elemLongs.length) {
            int n = elemCount * 2;
            elemLongs = Arrays.copyOf(elemLongs, n);
            elemRefs = Arrays.copyOf(elemRefs, n);
            elemOffs = Arrays.copyOf(elemOffs, n);
            elemLens = Arrays.copyOf(elemLens, n);
        }
        int e = elemCount++;
        elemLongs[e] = 0;
        elemRefs[e] = null;
        lens[list]++;
        preparedSize = -1;
        return e;
    }

    /**
     * {@code value}를 UTF-8로 {@link #arena} 뒤에 붙이고 시작 위치를 돌려준다.
     *
     * <p>{@code String.getBytes}는 호출마다 배열을 만든다. 직접 인코딩해 재사용 버퍼에 쓴다. 짝이 없는
     * surrogate는 UTF-8로 표현할 수 없으므로 거절한다(Go 문자열에는 생길 수 없는 값이다).
     */
    private int encodeToArena(CharSequence value, int fieldId) {
        int n = value.length();
        ensureArena((long) n * 3);
        int start = arenaLen;
        int p = start;
        byte[] a = arena;
        for (int i = 0; i < n; i++) {
            char c = value.charAt(i);
            if (c < 0x80) {
                a[p++] = (byte) c;
            } else if (c < 0x800) {
                a[p++] = (byte) (0xC0 | (c >>> 6));
                a[p++] = (byte) (0x80 | (c & 0x3F));
            } else if (Character.isHighSurrogate(c)
                    && i + 1 < n
                    && Character.isLowSurrogate(value.charAt(i + 1))) {
                int cp = Character.toCodePoint(c, value.charAt(++i));
                a[p++] = (byte) (0xF0 | (cp >>> 18));
                a[p++] = (byte) (0x80 | ((cp >>> 12) & 0x3F));
                a[p++] = (byte) (0x80 | ((cp >>> 6) & 0x3F));
                a[p++] = (byte) (0x80 | (cp & 0x3F));
            } else if (Character.isSurrogate(c)) {
                throw new IllegalArgumentException(
                        "field %d: 짝이 없는 surrogate(위치 %d)는 UTF-8로 쓸 수 없다".formatted(fieldId, i));
            } else {
                a[p++] = (byte) (0xE0 | (c >>> 12));
                a[p++] = (byte) (0x80 | ((c >>> 6) & 0x3F));
                a[p++] = (byte) (0x80 | (c & 0x3F));
            }
        }
        arenaLen = p;
        return start;
    }

    private void ensureArena(long extra) {
        long need = arenaLen + extra;
        if (need > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("문자열이 너무 크다(" + extra + "바이트)");
        }
        if (need > arena.length) {
            arena = Arrays.copyOf(arena, (int) Math.max(need, (long) arena.length * 2));
        }
    }

    /**
     * {@code b[off..off+len)}이 올바른 UTF-8인지 검사한다 (RFC 3629: 최단 형식, surrogate 금지,
     * U+10FFFF 이하). Go의 {@code utf8.Valid}와 같은 판정이다.
     */
    static boolean isValidUtf8(byte[] b, int off, int len) {
        int i = off;
        int end = off + len;
        while (i < end) {
            int c = b[i] & 0xFF;
            if (c < 0x80) {
                i++;
                continue;
            }
            int need;
            int min;
            if (c >= 0xC2 && c <= 0xDF) {
                need = 1;
                min = 0x80;
            } else if (c >= 0xE0 && c <= 0xEF) {
                need = 2;
                min = 0x800;
            } else if (c >= 0xF0 && c <= 0xF4) {
                need = 3;
                min = 0x10000;
            } else {
                return false;
            }
            if (end - i - 1 < need) {
                return false;
            }
            int cp = c & (0x3F >>> need);
            for (int k = 1; k <= need; k++) {
                int cc = b[i + k] & 0xFF;
                if ((cc & 0xC0) != 0x80) {
                    return false;
                }
                cp = (cp << 6) | (cc & 0x3F);
            }
            if (cp < min || cp > 0x10FFFF || (cp >= 0xD800 && cp <= 0xDFFF)) {
                return false;
            }
            i += need + 1;
        }
        return true;
    }

    private static void requireUtf8(byte[] b, int off, int len, int fieldId) {
        if (!isValidUtf8(b, off, len)) {
            throw new IllegalArgumentException(
                    "field %d: 올바른 UTF-8이 아니다. proto3 string은 UTF-8이어야 한다 (record.proto)"
                            .formatted(fieldId));
        }
    }

    private static void checkRange(byte[] b, int off, int len) {
        if (b == null) {
            throw new IllegalArgumentException("배열이 null이다");
        }
        if (off < 0 || len < 0 || off > b.length - len) {
            throw new IndexOutOfBoundsException(
                    "구간 [%d, %d+%d)가 배열(%d바이트)을 벗어난다".formatted(off, off, len, b.length));
        }
    }

    // --- 와이어 인코딩 ---------------------------------------------------------

    private static long u32(int v) {
        return v & 0xFFFF_FFFFL;
    }

    /** 0이면 생략하는 varint 필드의 크기(태그 1바이트 + 값). 이 메시지의 번호는 전부 15 이하다. */
    private static int varintField(long v) {
        return v == 0 ? 0 : 1 + varintSize(v);
    }

    static int varintSize(long v) {
        if (v < 0) {
            return 10;
        }
        int n = 1;
        while (v >= 0x80) {
            v >>>= 7;
            n++;
        }
        return n;
    }

    private static int putTag(byte[] dst, int p, int fieldNumber, int wireType) {
        // 이 메시지들의 필드 번호는 전부 15 이하라 태그는 1바이트다. 번호가 커지면 varint로 넘긴다.
        return putVarint(dst, p, ((long) fieldNumber << 3) | wireType);
    }

    private static int putVarint(byte[] dst, int p, long v) {
        while ((v & ~0x7FL) != 0) {
            dst[p++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        dst[p++] = (byte) v;
        return p;
    }

    private static int putVarintField(byte[] dst, int p, int fieldNumber, long v) {
        if (v == 0) {
            return p;
        }
        p = putTag(dst, p, fieldNumber, WT_VARINT);
        return putVarint(dst, p, v);
    }

    private static int putBytes(byte[] dst, int p, int fieldNumber, byte[] src, int off, int len) {
        p = putTag(dst, p, fieldNumber, WT_LEN);
        p = putVarint(dst, p, len);
        System.arraycopy(src, off, dst, p, len);
        return p + len;
    }
}
