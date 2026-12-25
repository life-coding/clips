# FC1: 마무리 정리 묶음 — 미뤄 둔 계약·서버 보강

- 흐름: S → H → J (작은 항목 여럿)
- 브랜치: 계약 `spec/final-cleanup`, 구현 `feat/final-cleanup`
- 상태: 대기
- 입력(각 작업의 남은 문제):
  - J41 #402: 룰 API가 IR만 받아 화면이 DSL → IR을 따로 변환(`web/apps/poc-console/src/alerting/dsl-ir.ts`) → **server에 `POST /api/v1/query/parse`(DSL → IR, 검증 오류 위치 포함)**, 화면 변환 파일 제거
  - J41 #402: 기본 룰의 기본값을 응답이 주지 않아 칸 단위 되돌리기 불가 → `AlertRule`에 기본값 칸(`defaults`)
  - A27 #394: 사용자 알람 룰(`user.*`)이 유형 탭 알람 위젯에 안 나옴 — 알람 목록 API에 장비 유형 인자 없음 → `GET /api/v1/alerts`에 `device_type_code`(룰의 applies_to 기준) 추가, 콘텐츠 생성기 검사 완화
  - J39 #383: T7 뒷부분 "장비는 등록됐는데 로그가 없으면 '로그 없음 — 수신 설정으로' 안내" — 장비 상태(`devices/status`)의 마지막 수신 시각으로 유형별 "로그 없음" 판정 가능 여부 확인 후 탭 안내 구현
  - (시간대 `system/info`는 OP2가 맡는다 — 겹치지 않게)

## 할 일

1. 위 계약 변경을 spec PR 하나로 먼저(머지하지 않음)
2. server 구현(parse 경로는 data-query의 기존 DSL 파서 재사용, 인증·권한 분류 계약대로), 알람 목록 장비 유형 거르기, 기본값 칸
3. web: dsl-ir.ts 제거 → parse API 사용, 칸 단위 기본값 되돌리기, 유형 탭 사용자 룰 알람, T7 안내
4. 테스트·CI

## 담당 디렉터리

`spec/`(별도 PR), `services/server/`, `schema/`(생성기 검사 완화만), `web/`, CI(새 테스트만), 이 작업 문서

## 완료 기준

- [ ] 계약 PR → 구현 PR, `./gradlew build`, web typecheck·lint·test, CI 통과

## 결과 (작업자가 작성)

-
