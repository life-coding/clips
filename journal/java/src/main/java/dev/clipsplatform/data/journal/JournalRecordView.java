package dev.clipsplatform.data.journal;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.Arrays;

/**
 * 레코드 하나({@code spec/journal/record.proto}의 {@code JournalRecord})를 <b>재사용하는</b>
 * 형태로 들고 있다.
 *
 * <p>{@link JournalReader#record()}가 돌려주는 객체는 <b>다음 {@code next()}에서
 * 덮어쓰인다.</b> 값을 보관하려면 복사해야 한다. 이벤트마다 객체를 만들지 않기 위한
 * 계약이다 (C1 §2, {@code docs/coding-rules.md} §4 Java).
 *
 * <p>{@code raw}와 문자열 필드는 블록 버퍼를 <b>가리키기만 한다.</b> 그래서 레코드를
 * 디코딩하는 데 드는 할당이 없다. {@link #rawBytes()}처럼 복사해 주는 접근자만 할당한다.
 *
 * <p>스레드 안전하지 않다. reader 하나가 소유한다.
 */
public final class JournalRecordView {

    private long eventTimeUs;
    private long recvTimeUs;
    private int tenantId;
    private int siteId;
    private long deviceId;
    private int deviceType;
    private int moduleId;
    private int schemaVersion;
    private int flags;
    private int expandIndex;
    private int expandCount;

    /** {@code raw}가 가리키는 원본 배열과 구간. */
    private byte[] rawBuf = new byte[0];
    private int rawOffset;
    private int rawLength;

    /**
     * 필드 뷰 저장소. <b>계속 재사용한다</b> — 레코드마다 새로 만들지 않고, 가장 많은
     * 필드를 가진 레코드만큼만 커진다.
     */
    private FieldView[] fields = new FieldView[8];

    private int fieldCount;

    /**
     * 빈 뷰를 만든다. 보통은 {@link JournalReader#record()}가 돌려주는 것을 쓴다.
     *
     * <p>공개하는 이유: 소비자 런너({@code dev.clipsplatform.data.store})가 레코드 바이트를 배치
     * 버퍼로 옮긴 뒤 배치의 뷰 하나에 {@link JournalRecordDecoder}로 필요한 레코드를 다시 풀어 쓴다.
     * reader의 뷰는 다음 {@code next()}에서 덮어쓰이므로 쓸 수 없다. 레코드마다 뷰를 두면 필드마다
     * {@link FieldView}가 생겨 배치 메모리가 커진다(C6).
     */
    public JournalRecordView() {
        for (int i = 0; i < fields.length; i++) {
            fields[i] = new FieldView();
        }
    }

    /** 이벤트 발생 시각. epoch 마이크로초(UTC). 검색의 기본 시간 축이다. */
    public long eventTimeUs() {
        return eventTimeUs;
    }

    /** 수신 시각. epoch 마이크로초(UTC). ingest가 채운다. */
    public long recvTimeUs() {
        return recvTimeUs;
    }

    /** 데이터 격리 단위. 온프레미스는 0 (ADR-0002). 부호 없는 32비트다. */
    public int tenantId() {
        return tenantId;
    }

    /** 기록 시점의 장비 소속 사이트. 모르면 0. 부호 없는 32비트다. */
    public int siteId() {
        return siteId;
    }

    /** 장비 계층이 부여한 장비 ID. 미등록 장비는 0. 부호 없는 64비트다. */
    public long deviceId() {
        return deviceId;
    }

    /** 장비 종류 코드. <b>엔진은 이 값으로 분기하지 않는다</b> (ADR-0009 §1). */
    public int deviceType() {
        return deviceType;
    }

    /** 로그 종류(모듈) 코드. {@code schema/log-schema.json}의 {@code moduleId}에 대응한다. */
    public int moduleId() {
        return moduleId;
    }

    /** 이 레코드를 만들 때 쓴 콘텐츠 버전 (ADR-0009 §4). */
    public int schemaVersion() {
        return schemaVersion;
    }

    /** 처리 지시와 상태 비트. 의미는 {@code record.proto}의 {@code Flag} 열거를 본다. */
    public int flags() {
        return flags;
    }

    /**
     * 펼친 레코드의 묶음 안 순번({@code record.proto} 12, spec/journal/expand.md §3.2). 부호 없는 32비트다.
     * 펼치지 않은 레코드는 0이다. <b>와이어 값 그대로다</b> — X2(§4.4: 순번 ≥ 크기이거나 크기 > 64면 둘 다 0으로 본다)는
     * 이 값을 쓰는 소비자가 건다(저장 소비자는 {@code BatchBuffer}).
     */
    public int expandIndex() {
        return expandIndex;
    }

    /** 펼친 레코드의 묶음 크기({@code record.proto} 13). 펼치지 않은 레코드는 0이다. 와이어 값 그대로다({@link #expandIndex}). */
    public int expandCount() {
        return expandCount;
    }

    /** {@code flags}에 {@code bit}가 세워져 있는지. */
    public boolean hasFlag(int bit) {
        return (flags & bit) != 0;
    }

    /** {@code raw}의 바이트 수. */
    public int rawLength() {
        return rawLength;
    }

    /** {@code raw}가 가리키는 원본 배열. <b>다음 레코드까지만 유효하다.</b> */
    @SuppressFBWarnings(
            value = "EI_EXPOSE_REP",
            justification =
                    "블록 버퍼를 공유하는 것이 이 클래스의 목적이다. raw는 레코드마다 올 수 "
                            + "있고 최대 1MiB이므로(segment-format.md §7) 복사하면 그대로 "
                            + "GC 압력이 된다. 복사가 필요하면 rawBytes()를 쓴다")
    public byte[] rawArray() {
        return rawBuf;
    }

    /** {@code raw}의 원본 배열 안 시작 위치. */
    public int rawOffset() {
        return rawOffset;
    }

    /**
     * {@code raw}를 새 배열로 복사해 돌려준다.
     *
     * <p><b>여기서 할당이 생긴다.</b> 핫 패스에서는 {@link #rawArray()}와
     * {@link #rawOffset()}으로 구간을 직접 본다.
     *
     * @return 원본 바이트 복사본
     */
    public byte[] rawBytes() {
        return Arrays.copyOfRange(rawBuf, rawOffset, rawOffset + rawLength);
    }

    /** 이 레코드의 필드 수. */
    public int fieldCount() {
        return fieldCount;
    }

    /**
     * {@code index}번째 필드.
     *
     * <p>돌려주는 {@link FieldView}도 <b>재사용된다.</b> 다음 레코드를 읽으면 덮어쓰인다.
     *
     * @param index 0부터
     * @throws IndexOutOfBoundsException 범위를 벗어났을 때
     */
    public FieldView field(int index) {
        if (index < 0 || index >= fieldCount) {
            throw new IndexOutOfBoundsException(
                    "필드 인덱스 %d, 필드 수 %d".formatted(index, fieldCount));
        }
        return fields[index];
    }

    /**
     * {@code fieldId}를 가진 첫 필드를 찾는다. 없으면 {@code null}이다.
     *
     * <p>순차 탐색이다. 레코드의 필드 수는 수십 개 수준이고
     * ({@code schema/log-schema.json}), {@code field_id} 오름차순 정렬은 <b>권고일 뿐</b>
     * 보장이 아니므로(§record.proto) 이진 탐색을 쓰지 않는다.
     *
     * <p>{@code null}을 돌려주는 이유: 핫 패스에서 {@code Optional}을 만들면 레코드마다
     * 할당이 생긴다 ({@code docs/coding-rules.md} §4 Java의 예외 조항).
     *
     * @param fieldId 찾을 {@code field_id}
     * @return 찾은 필드 뷰, 없으면 {@code null}
     */
    public FieldView findField(int fieldId) {
        for (int i = 0; i < fieldCount; i++) {
            if (fields[i].fieldId() == fieldId) {
                return fields[i];
            }
        }
        return null;
    }

    // --- 디코더만 쓰는 쓰기 경로 -------------------------------------------------

    void resetHeader() {
        eventTimeUs = 0;
        recvTimeUs = 0;
        tenantId = 0;
        siteId = 0;
        deviceId = 0;
        deviceType = 0;
        moduleId = 0;
        schemaVersion = 0;
        flags = 0;
        expandIndex = 0;
        expandCount = 0;
        rawOffset = 0;
        rawLength = 0;
        fieldCount = 0;
    }

    void setEventTimeUs(long v) {
        eventTimeUs = v;
    }

    void setRecvTimeUs(long v) {
        recvTimeUs = v;
    }

    void setTenantId(int v) {
        tenantId = v;
    }

    void setSiteId(int v) {
        siteId = v;
    }

    void setDeviceId(long v) {
        deviceId = v;
    }

    void setDeviceType(int v) {
        deviceType = v;
    }

    void setModuleId(int v) {
        moduleId = v;
    }

    void setSchemaVersion(int v) {
        schemaVersion = v;
    }

    void setFlags(int v) {
        flags = v;
    }

    void setExpandIndex(int v) {
        expandIndex = v;
    }

    void setExpandCount(int v) {
        expandCount = v;
    }

    void setRaw(byte[] buf, int offset, int length) {
        rawBuf = buf;
        rawOffset = offset;
        rawLength = length;
    }

    /**
     * 다음 필드 뷰를 꺼내 쓸 준비를 한다. 저장소가 모자라면 그때만 늘린다.
     *
     * @param fieldId 새 필드의 {@code field_id}
     * @return 재사용할 필드 뷰
     */
    FieldView nextField(int fieldId) {
        if (fieldCount == fields.length) {
            int oldLength = fields.length;
            fields = Arrays.copyOf(fields, oldLength * 2);
            for (int i = oldLength; i < fields.length; i++) {
                fields[i] = new FieldView();
            }
        }
        FieldView view = fields[fieldCount++];
        view.reset(fieldId);
        return view;
    }
}
