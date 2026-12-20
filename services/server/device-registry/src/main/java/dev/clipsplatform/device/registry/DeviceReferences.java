package dev.clipsplatform.device.registry;

// 장비가 가리키는 다른 대장(장비 유형·로그 유형·사이트)의 조회 자리.
//
// 장비 유형(사용자 정의분)과 로그 유형은 data 스키마에, 내장분은 콘텐츠 팩에 있다. 장비 계층은 둘 다 볼 수 없으므로
// (ADR-0001) 이 인터페이스를 정하고 data-ingest-config가 구현한다(ConfigChangeLog와 같은 이유).

import java.sql.Connection;
import java.sql.SQLException;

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
        java.util.Optional<DeviceTypeRef> deviceType(long code);

        /** 로그 유형이 있는가(내장 또는 사용자 등록). */
        boolean logTypeExists(String logTypeId);

        /**
         * 그 테넌트에 사이트가 있는가.
         *
         * <p>온프레미스 구현은 기본 사이트(0)만 참으로 본다 — 조직 트리(ADR-0002 §3)가 아직 없어
         * 대조할 대장이 없고, 없는 사이트를 가리키는 값을 받으면 그 장비의 로그가 조용히 사라진다.
         */
        boolean siteExists(long tenantId, long siteId);
    }
}
