# FC1: 마무리 정리 묶음 — 미뤄 둔 계약·서버 보강

- 흐름: S → H → J (작은 항목 여럿)
- 브랜치: 계약 `spec/final-cleanup`, 구현 `feat/final-cleanup`
- 상태: 검토 대기 (계약 PR #407 → 구현 PR)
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

- [x] 계약 PR → 구현 PR, `./gradlew build`, web typecheck·lint·test, CI 통과

## 결과 (작업자가 작성)

| 항목 | 한 일 |
|---|---|
| 계약 (#407) | `POST /api/v1/query/parse`(x-permission `logs:event:read` — 권한 분류 표에 생성), `GET /api/v1/alerts?device_type_code`(룰 `applies_to` 기준, `"*"` 룰 제외), `AlertRule.defaults`·`AlertRuleDefaults`, content README §4.2·§4.35·V35(유형 탭 `rule_ids` 선택), `spec/verify/fc1_contract_test.go` |
| server | `app-visibility-search` `DslParse` — 검색과 같은 `DslParser` 인스턴스(필드·상한 같음), `IrWriter` 정규형. `data-alerting` `Rules.idsAppliedTo`(실시간·주기 평가와 같은 `AppliesTo.resolve`) → `AlertQueries` `rule_id IN (…)`(걸린 룰 없으면 질의 없이 빈 쪽), `RuleDefinition.defaults`(콘텐츠 값, 덮어쓰기 뒤에도 유지) |
| schema | 생성기 V35: 유형 탭 알람 위젯의 `rule_ids` 필수 → 선택(있으면 겹침 검사 그대로). **콘텐츠 3개(`fw`·`ips`·`ddos.open_alerts`)에서 `rule_ids`를 뺐다** — 빼지 않으면 사용자 룰 알람이 여전히 안 나온다(담당 범위 "생성기 완화만"을 넘는 최소 변경, PR에 적음) |
| web | `alerting/dsl-ir.ts` 삭제 → 룰 편집기가 parse API로 조건 해석(300ms 멈춘 뒤, 기다리는 동안 저장 막음). 덮어쓰기 패널 칸마다 "기본값: … · 기본값으로", 기본값과 다른 칸만 PUT(다 되돌리면 DELETE). 유형 탭 알람 위젯이 탭 유형 코드를 `device_type_code`로. T7: 장비가 있고 모두 `never`면 탭 줄 아래 "로그 없음 — 수신 설정으로"(`devices/status` 마지막 수신으로 판정 가능 — 계약 변경 없음). 목 서버 parse·장비 유형 거르기·`defaults` |
| 테스트 | `DslParseApiTest`, `AlertingIT`(유형 거르기·기본값, clips_h30), `ContentPackAlertsTest`, `ContentComputeTest`, web `fc1.test.ts`(api-client·mock), `fc1-cleanup.test.tsx`, j41·a27 갱신 |

- 남은 문제: ① 목의 알람 씨앗에는 사용자 룰 알람이 없어 목 화면에서는 유형 탭에 사용자 룰 알람이 보이지 않는다(server는 `AlertingIT`로 확인) ② 룰 편집기는 이제 조건 확인에 server가 필요하다 — 닿지 않으면 "확인할 수 없다"로 저장을 막는다 ③ 알람 목록 `device_type_code`는 요청마다 테넌트 룰 전체를 읽어 `applies_to`를 푼다(룰 수가 수백이면 문제없음, 수천이 되면 캐시 검토)
