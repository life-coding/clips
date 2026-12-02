package dev.clipsplatform.data.journal;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * {@code Field} 하나({@code field_id} + 타입 있는 값)를 <b>재사용하는</b> 형태로 들고 있다
 * ({@code spec/journal/record.proto}).
 *
 * <p>값은 종류({@link Kind})에 따라 서로 다른 슬롯에 들어간다. 문자열과 IP는 <b>레코드
 * 바이트를 가리키기만 한다</b> — {@link #stringValue()}를 부를 때까지 {@code String}을
 * 만들지 않는다. 이벤트마다 객체를 만들지 않기 위한 설계다
 * ({@code docs/coding-rules.md} §4 Java).
 *
 * <p><b>이 객체는 다음 레코드를 읽으면 덮어쓰인다.</b> 값을 보관하려면 복사해야 한다.
 * {@link #stringValue()}·{@link #ipBytes()}·{@link #stringListValue()}는 새 객체를
 * 만들어 돌려주므로 보관해도 된다.
 *
 * <p>스레드 안전하지 않다. reader 하나가 소유한다.
 */
public final class FieldView {

    /** 값의 종류. {@code record.proto}의 {@code oneof value}에 대응한다. */
    public enum Kind {
        /** 값이 없다. 형식 위반이다 — 값이 없는 필드는 {@code Field}를 담지 않는다. */
        NONE,
        /** {@code string str = 2}. 표준 타입 {@code string}, {@code country}. */
        STR,
        /** {@code int64 i64 = 3}. 표준 타입 {@code int32}, {@code int64}. */
        I64,
        /** {@code double f64 = 4}. */
        F64,
        /** {@code bool b = 5}. */
        BOOL,
        /** {@code bytes ip = 6}. IPv4는 4바이트, IPv6는 16바이트. */
        IP,
        /** {@code int64 ts_us = 7}. epoch 마이크로초(UTC). */
        TS_US,
        /** {@code StringList str_list = 8}. */
        STR_LIST,
        /** {@code Int64List i64_list = 9}. */
        I64_LIST
    }

    private int fieldId;
    private Kind kind = Kind.NONE;

    /** {@code i64}, {@code ts_us}, {@code bool}(0/1)이 들어간다. */
    private long longValue;

    private double doubleValue;

    /** {@code str}·{@code ip}가 가리키는 원본 배열과 구간. */
    private byte[] bytesBuf = new byte[0];
    private int bytesOffset;
    private int bytesLength;

    /** {@code i64_list}의 재사용 저장소. */
    private long[] int64List = new long[8];
    private int int64ListSize;

    /** {@code str_list}의 재사용 저장소: 원본 배열 안의 구간 목록. */
    private int[] stringListOffsets = new int[8];
    private int[] stringListLengths = new int[8];
    private int stringListSize;

    /** {@code field_id}. {@code schema/}의 할당 대장이 부여한다. 0은 쓰지 않는다. */
    public int fieldId() {
        return fieldId;
    }

    /** 값의 종류. */
    public Kind kind() {
        return kind;
    }

    /**
     * {@code i64}·{@code ts_us} 값.
     *
     * @throws IllegalStateException 종류가 {@link Kind#I64}·{@link Kind#TS_US}가 아닐 때
     */
    public long longValue() {
        requireKind(Kind.I64, Kind.TS_US);
        return longValue;
    }

    /**
     * {@code f64} 값.
     *
     * @throws IllegalStateException 종류가 {@link Kind#F64}가 아닐 때
     */
    public double doubleValue() {
        requireKind(Kind.F64, Kind.F64);
        return doubleValue;
    }

    /**
     * {@code b} 값.
     *
     * @throws IllegalStateException 종류가 {@link Kind#BOOL}이 아닐 때
     */
    public boolean booleanValue() {
        requireKind(Kind.BOOL, Kind.BOOL);
        return longValue != 0;
    }

    /**
     * {@code str} 값을 {@code String}으로 만든다.
     *
     * <p><b>여기서 할당이 생긴다.</b> 핫 패스에서 문자열이 필요 없으면
     * {@link #bytesArray()}·{@link #bytesOffset()}·{@link #bytesLength()}로 바이트를 직접
     * 본다. 레코드 바이트는 다음 레코드를 읽을 때까지만 유효하다.
     *
     * @return UTF-8로 해석한 문자열
     * @throws IllegalStateException 종류가 {@link Kind#STR}가 아닐 때
     */
    public String stringValue() {
        requireKind(Kind.STR, Kind.STR);
        return new String(bytesBuf, bytesOffset, bytesLength, StandardCharsets.UTF_8);
    }

    /**
     * {@code ip} 값을 새 배열로 복사해 돌려준다.
     *
     * <p>길이가 4(IPv4)나 16(IPv6)이 아니면 형식 위반이지만(§record.proto) 여기서 거절하지
     * 않는다 — 길이를 그대로 보여 호출자가 판단하게 한다. 깨진 한 건 때문에 소비를 멈추지
     * 않는 쪽이 맞다.
     *
     * @return IP 바이트 복사본
     * @throws IllegalStateException 종류가 {@link Kind#IP}가 아닐 때
     */
    public byte[] ipBytes() {
        requireKind(Kind.IP, Kind.IP);
        return Arrays.copyOfRange(bytesBuf, bytesOffset, bytesOffset + bytesLength);
    }

    /** {@code str}·{@code ip}가 가리키는 원본 배열. 다음 레코드까지만 유효하다. */
    @SuppressFBWarnings(
            value = "EI_EXPOSE_REP",
            justification =
                    "버퍼를 공유하는 것이 이 클래스의 목적이다. 값마다 배열을 복사하면 "
                            + "레코드마다 할당이 생긴다(C1 §2, 코딩 규칙 §4 Java). 복사가 "
                            + "필요한 호출자는 ipBytes()·stringValue()를 쓴다. 유효 기간은 "
                            + "클래스 주석이 계약으로 적어 두었다")
    public byte[] bytesArray() {
        return bytesBuf;
    }

    /** {@code str}·{@code ip} 값의 원본 배열 안 시작 위치. */
    public int bytesOffset() {
        return bytesOffset;
    }

    /** {@code str}·{@code ip} 값의 바이트 수. */
    public int bytesLength() {
        return bytesLength;
    }

    /**
     * {@code i64_list}의 원소 수.
     *
     * @throws IllegalStateException 종류가 {@link Kind#I64_LIST}가 아닐 때
     */
    public int int64ListSize() {
        requireKind(Kind.I64_LIST, Kind.I64_LIST);
        return int64ListSize;
    }

    /**
     * {@code i64_list}의 {@code index}번째 값.
     *
     * @param index 0부터
     * @throws IndexOutOfBoundsException 범위를 벗어났을 때
     * @throws IllegalStateException 종류가 {@link Kind#I64_LIST}가 아닐 때
     */
    public long int64ListValue(int index) {
        requireKind(Kind.I64_LIST, Kind.I64_LIST);
        if (index < 0 || index >= int64ListSize) {
            throw new IndexOutOfBoundsException(
                    "i64_list 인덱스 %d, 크기 %d".formatted(index, int64ListSize));
        }
        return int64List[index];
    }

    /**
     * {@code str_list}의 원소 수.
     *
     * @throws IllegalStateException 종류가 {@link Kind#STR_LIST}가 아닐 때
     */
    public int stringListSize() {
        requireKind(Kind.STR_LIST, Kind.STR_LIST);
        return stringListSize;
    }

    /**
     * {@code str_list}의 {@code index}번째 값을 {@code String}으로 만든다.
     *
     * @param index 0부터
     * @throws IndexOutOfBoundsException 범위를 벗어났을 때
     * @throws IllegalStateException 종류가 {@link Kind#STR_LIST}가 아닐 때
     */
    public String stringListValue(int index) {
        requireKind(Kind.STR_LIST, Kind.STR_LIST);
        if (index < 0 || index >= stringListSize) {
            throw new IndexOutOfBoundsException(
                    "str_list 인덱스 %d, 크기 %d".formatted(index, stringListSize));
        }
        return new String(
                bytesBuf, stringListOffsets[index], stringListLengths[index], StandardCharsets.UTF_8);
    }

    /**
     * {@code str_list}의 {@code index}번째 원소가 {@link #bytesArray()} 안에서 시작하는 위치.
     * 문자열을 만들지 않고 바이트를 보려는 호출자(소비자 런너의 커서)가 쓴다.
     *
     * @throws IndexOutOfBoundsException 범위를 벗어났을 때
     * @throws IllegalStateException 종류가 {@link Kind#STR_LIST}가 아닐 때
     */
    public int stringListOffset(int index) {
        checkStringListIndex(index);
        return stringListOffsets[index];
    }

    /**
     * {@code str_list}의 {@code index}번째 원소의 바이트 수.
     *
     * @throws IndexOutOfBoundsException 범위를 벗어났을 때
     * @throws IllegalStateException 종류가 {@link Kind#STR_LIST}가 아닐 때
     */
    public int stringListLength(int index) {
        checkStringListIndex(index);
        return stringListLengths[index];
    }

    private void checkStringListIndex(int index) {
        requireKind(Kind.STR_LIST, Kind.STR_LIST);
        if (index < 0 || index >= stringListSize) {
            throw new IndexOutOfBoundsException(
                    "str_list 인덱스 %d, 크기 %d".formatted(index, stringListSize));
        }
    }

    // --- 디코더만 쓰는 쓰기 경로 -------------------------------------------------

    void reset(int fieldId) {
        this.fieldId = fieldId;
        this.kind = Kind.NONE;
        this.longValue = 0;
        this.doubleValue = 0;
        this.bytesOffset = 0;
        this.bytesLength = 0;
        this.int64ListSize = 0;
        this.stringListSize = 0;
    }

    void setFieldId(int fieldId) {
        this.fieldId = fieldId;
    }

    void setLong(Kind kind, long value) {
        this.kind = kind;
        this.longValue = value;
    }

    void setDouble(double value) {
        this.kind = Kind.F64;
        this.doubleValue = value;
    }

    void setBytes(Kind kind, byte[] buf, int offset, int length) {
        this.kind = kind;
        this.bytesBuf = buf;
        this.bytesOffset = offset;
        this.bytesLength = length;
    }

    void beginInt64List() {
        this.kind = Kind.I64_LIST;
        this.int64ListSize = 0;
    }

    void addInt64(long value) {
        if (int64ListSize == int64List.length) {
            // 늘릴 때만 할당한다. 재사용하는 동안에는 가장 길었던 목록 크기를 유지한다.
            int64List = Arrays.copyOf(int64List, int64List.length * 2);
        }
        int64List[int64ListSize++] = value;
    }

    void beginStringList(byte[] buf) {
        this.kind = Kind.STR_LIST;
        this.bytesBuf = buf;
        this.stringListSize = 0;
    }

    void addString(int offset, int length) {
        if (stringListSize == stringListOffsets.length) {
            stringListOffsets = Arrays.copyOf(stringListOffsets, stringListOffsets.length * 2);
            stringListLengths = Arrays.copyOf(stringListLengths, stringListLengths.length * 2);
        }
        stringListOffsets[stringListSize] = offset;
        stringListLengths[stringListSize] = length;
        stringListSize++;
    }

    private void requireKind(Kind a, Kind b) {
        if (kind != a && kind != b) {
            throw new IllegalStateException(
                    "field %d의 값 종류가 %s다. %s로 읽으려 했다".formatted(fieldId, kind, a));
        }
    }
}
