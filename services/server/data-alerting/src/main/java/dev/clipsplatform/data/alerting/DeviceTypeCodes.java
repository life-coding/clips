package dev.clipsplatform.data.alerting;

// 장비 유형 이름 → 코드 (alerting.yaml RealtimeRule.device_type_codes "applies_to를 푼 장비 유형 코드").
// 장비 유형 표는 수신 설정 모듈(data-ingest-config: 내장 콘텐츠 + data.device_type)이 가진다. 알람 모듈이 그 모듈에 직접 의존하지
// 않게(Flyway·드라이버·콘텐츠 꾸러미까지 끌려온다) 조립(bootstrap)이 이 함수를 넘긴다.

import java.util.OptionalLong;

/** 장비 유형 이름을 코드로 바꾼다. 구현은 스레드 안전해야 한다(스냅샷 요청·발동 수신·주기 평가 스레드가 부른다). */
@FunctionalInterface
public interface DeviceTypeCodes {

    /**
     * @param name 룰의 {@code applies_to}에 적힌 장비 유형 이름(대소문자는 장비 유형 규칙대로 구현이 본다)
     * @return 코드. 모르는 이름이면 빈 값 — 그 룰은 스냅샷에 싣지 않고 주기 평가도 하지 않는다(엉뚱한 장비에서 세지 않게, AppliesTo)
     * @throws AlertingStorageException 코드표를 읽을 수 없다 — 빈 값으로 답하지 않는다(룰이 조용히 빠진다)
     */
    OptionalLong codeOf(String name);

    /** 아무 이름도 모른다. 조립이 연결하기 전 기본값 — {@code "*"} 룰만 realtime에 간다. */
    static DeviceTypeCodes unresolved() {
        return name -> OptionalLong.empty();
    }
}
