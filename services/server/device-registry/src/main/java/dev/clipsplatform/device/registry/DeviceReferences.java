package dev.clipsplatform.device.registry;

// 장비가 가리키는 다른 대장(장비 유형·로그 유형·사이트)의 조회 자리.
//
// 장비 유형(사용자 정의분)과 로그 유형은 data 스키마에, 내장분은 콘텐츠 팩에 있다. 장비 계층은 둘 다 볼 수 없으므로
// (ADR-0001) 이 인터페이스를 정하고 data-ingest-config가 구현한다(ConfigChangeLog와 같은 이유).
// v3(H40): 장비의 유효 로그 유형 목록을 푸는 일과 겹침 검사(ingest-config.md §4.11·§4.12 R5)도 여기로 받는다 — 규칙이
// 콘텐츠(기본 제공 묶음)와 사용자 유형의 고르기 키를 알아야 해서다. 푸는 함수는 data 계층 한 곳에 있다(IC-D31).

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

/** 참조 대장. 구현은 스레드 안전해야 한다. */
public interface DeviceReferences {

    /**
     * 이 트랜잭션에서 본 참조 대장. 장비 검사·조회 한 번 동안 쓴다(목록 1,000행에 질의 1,000번을 하지 않게).
     *
     * @throws SQLException DB 실패
     */
    View view(Connection tx) throws SQLException;

    /** 어느 한 시점의 참조 대장. 불변이어야 한다. */
    interface View {

        /** 장비 유형(폐기된 것 포함). 모르는 코드면 빈 값. */
        Optional<DeviceTypeRef> deviceType(long code);

        /** 로그 유형이 있는가(내장 또는 사용자 등록). */
        boolean logTypeExists(String logTypeId);

        /**
         * 그 테넌트에 사이트가 있는가.
         *
         * <p>온프레미스 구현은 기본 사이트(0)만 참으로 본다 — 조직 트리(ADR-0002 §3)가 아직 없어
         * 대조할 대장이 없고, 없는 사이트를 가리키는 값을 받으면 그 장비의 로그가 조용히 사라진다.
         */
        boolean siteExists(long tenantId, long siteId);

        /**
         * 목록에 저장할 로그 유형 ID. 기본 제공 묶음의 멤버 파서 id는 그 묶음의 ID로 바꾼다(ingest-config.md §4.11 "목록에 넣는 ID").
         *
         * @return 모르는 ID면 빈 값
         */
        Optional<String> canonicalLogTypeId(String logTypeId);

        /**
         * 장비 유형 목록에 이 유형이 있나(기본 제공 묶음 또는 붙인 것 — 아직 적용된 판이 없는 것도). 이관 규칙 "X가 그 장비 유형의
         * 기본인가"(§4.16)가 쓴다.
         */
        boolean inDeviceTypeList(long deviceTypeCode, String canonicalLogTypeId);

        /** 장비 유형 목록(기본 제공 묶음 + 그 유형에 붙인 사용자 유형, 순서 그대로). 모르는 유형이면 빈 목록. */
        List<LogTypeEntry> deviceTypeLogTypes(long deviceTypeCode);

        /**
         * 유효 목록(§4.11): {@code useDeviceTypeLogTypes}면 장비 유형 목록, 그 뒤에 장비에만 붙인 것. 같은 ID는 앞의 것만.
         * 적용된 판이 없는 사용자 유형은 넣지 않는다(스냅샷에 실리지 않아 ingest가 모른다).
         */
        List<LogTypeEntry> effectiveLogTypes(long deviceTypeCode, boolean useDeviceTypeLogTypes,
                List<String> deviceLogTypeIds);

        /** 유효 목록 하나의 겹침·상한(§4.12 R5). 문제가 없으면 빈 목록. */
        List<SelectionIssue> selectionIssues(List<String> effectiveLogTypeIds);
    }
}
