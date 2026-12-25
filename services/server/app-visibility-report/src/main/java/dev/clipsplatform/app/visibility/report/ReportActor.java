package dev.clipsplatform.app.visibility.report;

// 보고서 API를 부른 사람 (access.md §4.2). 조립이 세션의 주체(platform-iam Principal)에서 만든다 — 이 모듈은 계정 모듈을 모른다.
// 권한 판정은 경로 필터가 계약의 x-permission으로 이미 했다(common.yaml §5). 여기서는 "읽기 관리자는 바꾸지 못한다"만 한 번 더 본다.

import java.util.Optional;

/**
 * 부른 사람. 불변이다.
 *
 * @param tenantId 테넌트(ADR-0002 — 요청이 아니라 세션에서)
 * @param email 계정 메일. 예약 소유자의 생성 실패 메일 주소가 된다(RP-R9). 없으면 빈 값
 * @param canChange 일반 관리자 이상인가(읽기 관리자는 보기만 — RP-D8)
 */
public record ReportActor(long tenantId, String userId, Optional<String> displayName, Optional<String> email,
        boolean canChange) {
}
