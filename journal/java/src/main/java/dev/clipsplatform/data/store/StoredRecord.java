// StoreWriter 경계 타입. spec/interfaces/store-writer.md §2를 문서 그대로 옮겼다.
package dev.clipsplatform.data.store;

/**
 * 저장할 레코드 하나.
 *
 * <p>Journal 레코드(spec/journal/record.proto)에 **그 레코드의 offset을 붙인 것**이다.
 * offset은 멱등 키이므로 저장소가 함께 보관한다(§4).
 */
public interface StoredRecord {

    /** 멱등 키의 뒷부분. 스트림 안에서 유일하다. */
    long offset();

    /** 이벤트 발생 시각. epoch 마이크로초(UTC). 보관 기간의 기준이다(§6.1). */
    long eventTimeMicros();

    /** 수신 시각. epoch 마이크로초(UTC). */
    long recvTimeMicros();

    /** 데이터 격리 단위. 온프레미스는 0 (ADR-0002). 부호 없는 32비트다. */
    int tenantId();

    /** 기록 시점의 장비 소속 사이트. 부호 없는 32비트다. */
    int siteId();

    /** 장비 ID. 부호 없는 64비트다. */
    long deviceId();

    /** 장비 종류 코드. 데이터 엔진은 이 값으로 분기하지 않는다 (ADR-0009). */
    int deviceType();

    /** 로그 종류(모듈) 코드. */
    int moduleId();

    /** 이 레코드를 만들 때 쓴 콘텐츠 버전. */
    int schemaVersion();

    /** 처리 지시와 상태 비트 (record.proto의 {@code Flag}). */
    int flags();

    /**
     * 펼친 레코드의 묶음 안 순번(spec/journal/expand.md §3.2, record.proto 12). 펼치지 않은 레코드는 0이다.
     * 런너가 X2(§4.4)를 이미 걸었으므로 음수가 아니고 64 미만이다. 원문({@link #raw})은 순번 0인 머리에만 있고,
     * 머리의 offset은 {@code offset() − expandIndex()}다(§4.2). 묶음의 다른 레코드가 배치에 있다고 가정하지 않는다(X1).
     *
     * <p>기본 구현은 0이다 — 펼치기를 모르는 시험용 구현이 그대로 컴파일되게 한다(X3: 모르면 보통 레코드로 저장).
     */
    default int expandIndex() {
        return 0;
    }

    /** 원본 바이트. 저장소가 원본을 보관하지 않으면 읽지 않는다. */
    byte[] raw();

    /** field_id 오름차순 접근. 값이 없는 필드는 들어 있지 않다. */
    FieldCursor fields();
}
