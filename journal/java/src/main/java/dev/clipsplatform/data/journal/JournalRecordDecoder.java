package dev.clipsplatform.data.journal;

/**
 * {@code JournalRecord} protobuf 바이트를 {@link JournalRecordView}에 풀어 넣는다
 * ({@code spec/journal/record.proto}).
 *
 * <p>할당하지 않는다. 모든 문자열·바이트 값은 입력 배열의 구간으로 가리키고, 필드 뷰는
 * {@link JournalRecordView}가 재사용한다. 왜 생성 코드를 쓰지 않는지는 {@link ProtoWire}의
 * 클래스 주석에 있다.
 *
 * <p>모르는 필드 번호는 <b>건너뛴다</b>(추가 호환, §10). 모르는 것을 오류로 만들면 새 필드를
 * 추가하는 순간 옛 소비자가 전부 멈춘다.
 *
 * <p>스레드 안전하지 않다. reader 하나가 하나를 재사용한다.
 *
 * <p>공개하는 이유: 소비자 런너({@code dev.clipsplatform.data.store})가 배치 버퍼로 옮긴 레코드
 * 바이트를 다시 풀 때 쓴다. 필드 번호 상수는 공개하지 않는다(대조 테스트만 본다).
 */
public final class JournalRecordDecoder {

    /** 디코더를 만든다. 커서 버퍼를 들고 있으므로 스레드마다 하나를 재사용한다. */
    public JournalRecordDecoder() {
        // 상태는 필드 초기화가 만든다. 명시적 생성자는 공개 API의 계약 주석 자리다.
    }

    // JournalRecord 필드 번호 (record.proto).
    //
    // 패키지 전용인 이유: RecordProtoFieldNumberTest가 같은 패키지에서 이 이름과 값을 읽어
    // record.proto와 대조한다(C2). 손으로 쓴 디코더라 proto가 바뀌어도 컴파일이 알려 주지 않는다.
    // 이름 규칙(RECORD_/FIELD_/LIST_ + proto 필드 이름 대문자)을 그 테스트가 쓴다.
    static final int RECORD_EVENT_TIME_US = 1;
    static final int RECORD_RECV_TIME_US = 2;
    static final int RECORD_TENANT_ID = 3;
    static final int RECORD_SITE_ID = 4;
    static final int RECORD_DEVICE_ID = 5;
    static final int RECORD_DEVICE_TYPE = 6;
    static final int RECORD_MODULE_ID = 7;
    static final int RECORD_SCHEMA_VERSION = 8;
    static final int RECORD_FLAGS = 9;
    static final int RECORD_RAW = 10;
    static final int RECORD_FIELDS = 11;
    static final int RECORD_EXPAND_INDEX = 12;
    static final int RECORD_EXPAND_COUNT = 13;

    // Field 필드 번호 (record.proto)
    static final int FIELD_FIELD_ID = 1;
    static final int FIELD_STR = 2;
    static final int FIELD_I64 = 3;
    static final int FIELD_F64 = 4;
    static final int FIELD_B = 5;
    static final int FIELD_IP = 6;
    static final int FIELD_TS_US = 7;
    static final int FIELD_STR_LIST = 8;
    static final int FIELD_I64_LIST = 9;

    /** {@code StringList.values}와 {@code Int64List.values}는 둘 다 필드 번호 1이다. */
    static final int LIST_VALUES = 1;

    private final ProtoWire wire = new ProtoWire();
    private final ProtoWire nested = new ProtoWire();

    /**
     * 리스트 필드({@code str_list}, {@code i64_list})를 읽는 커서.
     *
     * <p>커서를 네 개 따로 두는 이유: 중첩 깊이가 형식상 고정이다
     * (레코드 → Field → List → packed 묶음). 깊이마다 커서를 하나씩 두면 레코드마다
     * 할당이 없다. 리스트 안에 리스트가 들어가는 일은 {@code record.proto}에 없다.
     */
    private final ProtoWire listCursor = new ProtoWire();

    private final ProtoWire packedCursor = new ProtoWire();

    /**
     * {@code buf}의 구간에 담긴 레코드를 {@code into}에 풀어 넣는다.
     *
     * @param buf 압축 해제된 블록 payload
     * @param offset 레코드 protobuf 바이트의 시작
     * @param length 레코드 protobuf 바이트 수
     * @param into 결과를 받을 재사용 뷰
     * @throws JournalFormatException 와이어 포맷이 깨졌을 때
     */
    public void decode(byte[] buf, int offset, int length, JournalRecordView into)
            throws JournalFormatException {
        into.resetHeader();
        wire.reset(buf, offset, length);

        int tag;
        while ((tag = wire.readTag()) != 0) {
            int fieldNumber = tag >>> 3;
            int wireType = tag & 7;
            switch (fieldNumber) {
                case RECORD_EVENT_TIME_US -> into.setEventTimeUs(readVarintField(tag, wireType));
                case RECORD_RECV_TIME_US -> into.setRecvTimeUs(readVarintField(tag, wireType));
                case RECORD_TENANT_ID -> into.setTenantId((int) readVarintField(tag, wireType));
                case RECORD_SITE_ID -> into.setSiteId((int) readVarintField(tag, wireType));
                case RECORD_DEVICE_ID -> into.setDeviceId(readVarintField(tag, wireType));
                case RECORD_DEVICE_TYPE -> into.setDeviceType((int) readVarintField(tag, wireType));
                case RECORD_MODULE_ID -> into.setModuleId((int) readVarintField(tag, wireType));
                case RECORD_SCHEMA_VERSION ->
                        into.setSchemaVersion((int) readVarintField(tag, wireType));
                case RECORD_FLAGS -> into.setFlags((int) readVarintField(tag, wireType));
                case RECORD_EXPAND_INDEX -> into.setExpandIndex((int) readVarintField(tag, wireType));
                case RECORD_EXPAND_COUNT -> into.setExpandCount((int) readVarintField(tag, wireType));
                case RECORD_RAW -> {
                    if (wireType != ProtoWire.WIRETYPE_LENGTH_DELIMITED) {
                        wire.skipField(tag);
                        break;
                    }
                    int size = wire.readLengthDelimitedSize();
                    into.setRaw(wire.array(), wire.position(), size);
                    wire.skip(size);
                }
                case RECORD_FIELDS -> {
                    if (wireType != ProtoWire.WIRETYPE_LENGTH_DELIMITED) {
                        wire.skipField(tag);
                        break;
                    }
                    int size = wire.readLengthDelimitedSize();
                    int start = wire.position();
                    decodeField(wire.array(), start, size, into);
                    wire.skip(size);
                }
                // 모르는 필드는 건너뛴다. 새 필드 추가는 같은 메이저 버전에서 허용된다.
                default -> wire.skipField(tag);
            }
        }
    }

    /**
     * 스칼라 varint 필드를 읽는다. 와이어 타입이 다르면 건너뛰고 0을 돌려준다.
     *
     * <p>왜 오류로 만들지 않는가: 와이어 타입이 다른 것은 "다른 스키마가 쓴 바이트"라는
     * 뜻이고, 그 한 필드를 못 읽는다고 레코드 전체를 버릴 이유는 없다. 깨진 입력은
     * 일상이다 (§6).
     */
    private long readVarintField(int tag, int wireType) throws JournalFormatException {
        if (wireType != ProtoWire.WIRETYPE_VARINT) {
            wire.skipField(tag);
            return 0;
        }
        return wire.readVarint();
    }

    private void decodeField(byte[] buf, int offset, int length, JournalRecordView into)
            throws JournalFormatException {
        nested.reset(buf, offset, length);

        // field_id가 값보다 앞에 온다고 **가정하지 않는다.** protobuf는 필드 순서를
        // 보장하지 않으므로, 뷰를 먼저 잡아 두고 field_id를 읽을 때 채운다.
        FieldView view = into.nextField(0);

        int tag;
        while ((tag = nested.readTag()) != 0) {
            int fieldNumber = tag >>> 3;
            int wireType = tag & 7;
            switch (fieldNumber) {
                case FIELD_FIELD_ID -> {
                    if (wireType != ProtoWire.WIRETYPE_VARINT) {
                        nested.skipField(tag);
                        break;
                    }
                    view.setFieldId((int) nested.readVarint());
                }
                case FIELD_STR -> readBytesValue(tag, wireType, view, FieldView.Kind.STR);
                case FIELD_IP -> readBytesValue(tag, wireType, view, FieldView.Kind.IP);
                case FIELD_I64 -> {
                    if (wireType != ProtoWire.WIRETYPE_VARINT) {
                        nested.skipField(tag);
                        break;
                    }
                    view.setLong(FieldView.Kind.I64, nested.readVarint());
                }
                case FIELD_TS_US -> {
                    if (wireType != ProtoWire.WIRETYPE_VARINT) {
                        nested.skipField(tag);
                        break;
                    }
                    view.setLong(FieldView.Kind.TS_US, nested.readVarint());
                }
                case FIELD_B -> {
                    if (wireType != ProtoWire.WIRETYPE_VARINT) {
                        nested.skipField(tag);
                        break;
                    }
                    view.setLong(FieldView.Kind.BOOL, nested.readVarint());
                }
                case FIELD_F64 -> {
                    if (wireType != ProtoWire.WIRETYPE_FIXED64) {
                        nested.skipField(tag);
                        break;
                    }
                    view.setDouble(Double.longBitsToDouble(nested.readFixed64()));
                }
                case FIELD_STR_LIST -> {
                    if (wireType != ProtoWire.WIRETYPE_LENGTH_DELIMITED) {
                        nested.skipField(tag);
                        break;
                    }
                    int size = nested.readLengthDelimitedSize();
                    decodeStringList(buf, nested.position(), size, view);
                    nested.skip(size);
                }
                case FIELD_I64_LIST -> {
                    if (wireType != ProtoWire.WIRETYPE_LENGTH_DELIMITED) {
                        nested.skipField(tag);
                        break;
                    }
                    int size = nested.readLengthDelimitedSize();
                    decodeInt64List(buf, nested.position(), size, view);
                    nested.skip(size);
                }
                default -> nested.skipField(tag);
            }
        }
    }

    private void readBytesValue(int tag, int wireType, FieldView view, FieldView.Kind kind)
            throws JournalFormatException {
        if (wireType != ProtoWire.WIRETYPE_LENGTH_DELIMITED) {
            nested.skipField(tag);
            return;
        }
        int size = nested.readLengthDelimitedSize();
        view.setBytes(kind, nested.array(), nested.position(), size);
        nested.skip(size);
    }

    /** {@code StringList}를 읽는다. 원소마다 구간을 기억하고 {@code String}은 만들지 않는다. */
    private void decodeStringList(byte[] buf, int offset, int length, FieldView view)
            throws JournalFormatException {
        view.beginStringList(buf);
        ProtoWire list = listCursor;
        list.reset(buf, offset, length);
        int tag;
        while ((tag = list.readTag()) != 0) {
            if ((tag >>> 3) != LIST_VALUES || (tag & 7) != ProtoWire.WIRETYPE_LENGTH_DELIMITED) {
                list.skipField(tag);
                continue;
            }
            int size = list.readLengthDelimitedSize();
            view.addString(list.position(), size);
            list.skip(size);
        }
    }

    /**
     * {@code Int64List}를 읽는다.
     *
     * <p><b>packed와 unpacked를 둘 다 받는다.</b> proto3의 repeated 스칼라는 기본이
     * packed이므로 Go writer는 packed로 쓰지만, 형식상 unpacked도 올바른 인코딩이다.
     * 한쪽만 읽으면 다른 구현이 쓴 세그먼트에서 값을 조용히 잃는다.
     */
    private void decodeInt64List(byte[] buf, int offset, int length, FieldView view)
            throws JournalFormatException {
        view.beginInt64List();
        ProtoWire list = listCursor;
        list.reset(buf, offset, length);
        int tag;
        while ((tag = list.readTag()) != 0) {
            if ((tag >>> 3) != LIST_VALUES) {
                list.skipField(tag);
                continue;
            }
            switch (tag & 7) {
                case ProtoWire.WIRETYPE_LENGTH_DELIMITED -> {
                    // packed: 길이 안에 varint가 연속으로 들어 있다.
                    int size = list.readLengthDelimitedSize();
                    ProtoWire packed = packedCursor;
                    packed.reset(buf, list.position(), size);
                    while (packed.hasRemaining()) {
                        view.addInt64(packed.readVarint());
                    }
                    list.skip(size);
                }
                case ProtoWire.WIRETYPE_VARINT -> view.addInt64(list.readVarint());
                default -> list.skipField(tag);
            }
        }
    }
}
