package dev.clipsplatform.data.journal;

/**
 * {@code JournalRecord}를 읽기 위한 최소 protobuf 와이어 디코더.
 *
 * <p><b>왜 생성 코드(protobuf-java)를 쓰지 않는가</b>
 *
 * <ol>
 *   <li>C1 §2가 "힙에 레코드를 쌓지 않는다, 이벤트 객체 재사용"을 요구하고
 *       {@code docs/coding-rules.md} §4 Java가 "데이터 경로에서는 이벤트마다 객체를 만들지
 *       않는다"고 요구한다. proto3의 생성 메시지는 <b>불변</b>이라 레코드마다 새로 만들어야
 *       하고, 재사용할 방법이 없다. 이 reader는 블록 하나에 수천 건을 읽으므로 그것이
 *       그대로 GC 압력이 된다.
 *   <li>생성 코드를 쓰려면 빌드에 protoc(또는 buf 원격 플러그인)이 필요하다. 지금 저장소는
 *       Go 쪽 생성물을 커밋해서 "buf·protoc 없이도 빌드된다"를 지키고 있다
 *       ({@code journal/go/buf.gen.yaml}). Java 쪽에 네트워크 의존 생성 단계를 넣으면
 *       그 성질이 깨진다.
 *   <li>읽어야 하는 메시지가 작고 고정적이다({@code JournalRecord}, {@code Field},
 *       {@code StringList}, {@code Int64List}).
 * </ol>
 *
 * <p><b>그래서 생기는 위험과 대응:</b> 손으로 쓴 디코더는 {@code record.proto}와 어긋날 수
 * 있다. 그것을 막는 것이 <b>언어 호환 테스트</b>다 — Go writer가 모든 필드 타입을 담은
 * 레코드를 쓰고 Java reader가 같은 값을 복원하는지 본다
 * ({@code GoWrittenSegmentCompatibilityTest}). 형식이 바뀌면 그 테스트가 먼저 깨진다.
 *
 * <p><b>이 클래스가 신뢰 경계다.</b> 모든 길이·개수는 외부에서 온 값이므로
 *
 * <ul>
 *   <li>버퍼를 넘는 읽기는 예외다. 인덱스 접근 전에 길이를 먼저 본다
 *   <li>varint는 10바이트에서 끊는다(무한 루프 방지)
 *   <li>길이 필드로 <b>할당하지 않는다.</b> 전부 원본 배열의 구간으로 가리킨다
 *   <li>모르는 필드는 건너뛴다(추가 호환). 건너뛰기도 범위를 검사한다
 * </ul>
 *
 * <p>인스턴스는 커서를 들고 있으므로 <b>스레드 안전하지 않다.</b> reader 하나가 하나를
 * 재사용한다.
 */
final class ProtoWire {

    /** varint 최대 바이트 수. 64비트 값은 10바이트를 넘지 않는다. */
    private static final int MAX_VARINT_BYTES = 10;

    static final int WIRETYPE_VARINT = 0;
    static final int WIRETYPE_FIXED64 = 1;
    static final int WIRETYPE_LENGTH_DELIMITED = 2;
    static final int WIRETYPE_FIXED32 = 5;

    private byte[] buf = new byte[0];
    private int pos;
    private int limit;

    /**
     * 커서를 {@code buf}의 한 구간으로 되돌린다. 할당하지 않는다.
     *
     * @param buf 읽을 배열
     * @param offset 시작 위치
     * @param length 바이트 수
     */
    void reset(byte[] buf, int offset, int length) {
        this.buf = buf;
        this.pos = offset;
        this.limit = offset + length;
    }

    /** 현재 위치. */
    int position() {
        return pos;
    }

    /** 구간의 끝(배타적). */
    int limit() {
        return limit;
    }

    /** 아직 읽을 바이트가 있는지. */
    boolean hasRemaining() {
        return pos < limit;
    }

    /**
     * 다음 태그를 읽는다. 필드 번호는 {@code >>> 3}, 와이어 타입은 {@code & 7}이다.
     *
     * @return 태그 값. 구간이 끝났으면 0
     * @throws JournalFormatException varint가 깨졌거나 필드 번호가 0일 때
     */
    int readTag() throws JournalFormatException {
        if (!hasRemaining()) {
            return 0;
        }
        int tag = (int) readVarint();
        if ((tag >>> 3) == 0) {
            // 필드 번호 0은 protobuf에서 쓸 수 없다. 여기까지 왔으면 바이트가 깨졌다.
            throw new JournalFormatException("protobuf 필드 번호가 0이다 (pos=%d)".formatted(pos));
        }
        return tag;
    }

    /**
     * varint 하나를 읽는다.
     *
     * <p>{@code MAX_VARINT_BYTES}에서 끊는다. 외부 입력이 루프 횟수를 정하게 두면
     * 무한 루프가 된다 ({@code docs/coding-rules.md} §3.1).
     *
     * @return 읽은 값. 64비트 raw다(음수일 수 있다)
     * @throws JournalFormatException 구간을 넘거나 10바이트를 넘길 때
     */
    long readVarint() throws JournalFormatException {
        long value = 0;
        for (int shift = 0, read = 0; read < MAX_VARINT_BYTES; shift += 7, read++) {
            if (pos >= limit) {
                throw new JournalFormatException(
                        "varint가 구간(%d바이트)을 넘어 잘렸다".formatted(limit));
            }
            byte b = buf[pos++];
            value |= ((long) (b & 0x7F)) << shift;
            if ((b & 0x80) == 0) {
                return value;
            }
        }
        throw new JournalFormatException(
                "varint가 %d바이트를 넘는다. 바이트가 깨졌다".formatted(MAX_VARINT_BYTES));
    }

    /**
     * fixed64 하나를 읽는다(리틀 엔디언). {@code double}은 호출자가
     * {@link Double#longBitsToDouble}로 바꾼다.
     *
     * @throws JournalFormatException 구간을 넘을 때
     */
    long readFixed64() throws JournalFormatException {
        requireRemaining(8);
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (buf[pos + i] & 0xFFL);
        }
        pos += 8;
        return v;
    }

    /**
     * fixed32 하나를 읽는다(리틀 엔디언).
     *
     * @throws JournalFormatException 구간을 넘을 때
     */
    int readFixed32() throws JournalFormatException {
        requireRemaining(4);
        int v = 0;
        for (int i = 3; i >= 0; i--) {
            v = (v << 8) | (buf[pos + i] & 0xFF);
        }
        pos += 4;
        return v;
    }

    /**
     * length-delimited 필드의 길이를 읽고 범위를 검사한다. 커서는 값의 시작에 둔다.
     *
     * <p><b>이 길이로 할당하지 않는다.</b> 호출자는 {@code (position(), 길이)} 구간을
     * 그대로 가리킨다.
     *
     * @return 값의 바이트 수
     * @throws JournalFormatException 길이가 음수이거나 구간을 넘을 때
     */
    int readLengthDelimitedSize() throws JournalFormatException {
        long len = readVarint();
        if (len < 0 || len > Integer.MAX_VALUE) {
            throw new JournalFormatException("protobuf 길이가 범위를 벗어났다: %d".formatted(len));
        }
        if (pos + len > limit) {
            throw new JournalFormatException(
                    "protobuf 길이 %d가 구간을 넘는다 (남은 %d바이트)".formatted(len, limit - pos));
        }
        return (int) len;
    }

    /** 커서를 {@code n}바이트 건너뛴다. 범위를 검사한다. */
    void skip(int n) throws JournalFormatException {
        requireRemaining(n);
        pos += n;
    }

    /**
     * 모르는 필드 하나를 건너뛴다 (추가 호환, {@code record.proto}).
     *
     * <p>모르는 필드를 오류로 만들면 새 필드를 추가하는 순간 옛 reader가 전부 멈춘다.
     * 같은 메이저 버전에서 새 필드 추가는 허용되므로(§10) 건너뛰는 것이 맞다.
     *
     * @param tag {@link #readTag()}가 돌려준 태그
     * @throws JournalFormatException 와이어 타입을 모르거나 범위를 넘을 때
     */
    void skipField(int tag) throws JournalFormatException {
        switch (tag & 7) {
            case WIRETYPE_VARINT -> readVarint();
            case WIRETYPE_FIXED64 -> skip(8);
            case WIRETYPE_LENGTH_DELIMITED -> skip(readLengthDelimitedSize());
            case WIRETYPE_FIXED32 -> skip(4);
            default -> throw new JournalFormatException(
                    "모르는 protobuf 와이어 타입 %d (필드 %d)".formatted(tag & 7, tag >>> 3));
        }
    }

    /** 읽을 배열. 호출자가 구간을 가리킬 때 쓴다. */
    byte[] array() {
        return buf;
    }

    private void requireRemaining(int n) throws JournalFormatException {
        if (n < 0) {
            throw new JournalFormatException("음수 길이 %d".formatted(n));
        }
        if (pos + n > limit) {
            throw new JournalFormatException(
                    "%d바이트를 읽으려는데 %d바이트만 남았다".formatted(n, limit - pos));
        }
    }
}
