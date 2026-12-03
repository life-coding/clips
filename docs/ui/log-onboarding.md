# 로그 유형 등록 화면 설계 (수신 설정 › 로그 유형 등록)

> 상태: 초안 (작업 [J5](../plan/tasks/J5.md))
> 기준: [architecture.md](../architecture.md) R8·§4.2(OCSF 기반 공통 모델), [ADR-0009](../adr/0009-data-engine-device-neutrality.md)(장비 지식은 콘텐츠로),
> [schema/README.md](../../schema/README.md) §11(정규화 매핑 표), [spec/openapi/log-onboarding.yaml](../../spec/openapi/log-onboarding.yaml)(API 초안),
> [J4 디자인 원칙](../plan/tasks/J4.md#디자인-원칙-이후-ux-작업도-이-원칙을-따른다). ADR-0011(OCSF 정합, 작성 중)이 정하는 평탄화 규칙을 따른다.
> 참고: Elastic의 "샘플에서 파이프라인 만들기 / Automatic Import". 그대로 따르지 않고 module_id·field_id 구조와 데이터 경로 성능 규칙에 맞게 바꾼다.

---

## 1. 목표

| 목표 | 설명 |
|---|---|
| 모르는 로그를 놓치지 않는다 | 식별 규칙에 맞지 않는 로그도 후보별로 세고, 화면을 열면 원본을 실시간으로 "로그 유형 후보"에 묶어 보인다(§2.1) |
| 샘플에서 시작한다 | 관리자가 매핑을 백지에서 쓰지 않는다. 후보를 고르면 형식·필드·OCSF class·필드 매핑을 **확신도와 근거**와 함께 제안받는다 |
| 적용 전에 결과를 본다 | 스트림에서 모은 최근 원본과 초안의 샘플에 적용한 결과(매핑률, 실패·부분 파싱, 변환 전후)를 보고 나서 적용한다 |
| 되돌릴 수 있다 | 매핑은 버전이 있는 콘텐츠다. 초안·활성을 나누고 적용 이력과 되돌리기를 둔다 |
| 기본 장비도 같은 길로 고친다 | 이미 아는 장비(기본 콘텐츠의 모듈)는 "등록됨" 목록에 있고, 고칠 때 같은 편집기·미리보기·적용을 쓴다 |

범위 밖: 엔진 구현(§9 결정 필요), 사전(코드값 표) 편집 화면, 파서 정의(구분자 형식의 칸 표) 편집, 다국어.

## 2. 로그 유형과 OCSF 식별

화면과 API에서 **로그 유형 = 출처 식별(제품 + 로그 이름/이벤트 코드) → 매핑 → OCSF class**로 다룬다. `module_id`는 내부 키로 남긴다(사람에게는 보조 정보로만 보인다).

| 개념 | OCSF 이름 | 매핑 문서 자리 |
|---|---|---|
| 이벤트 종류 | `class_uid` + `activity_id`. `type_uid = class_uid × 100 + activity_id` | `event_class` (`type_uid`는 server가 계산) |
| 출처 — 제품 | `metadata.product.vendor_name`, `metadata.product.name` | `source.vendor_name`, `source.product_name` |
| 출처 — 로그 이름 | `metadata.log_name` | `source.log_name` |
| 출처 — 이벤트 코드 | `metadata.event_code` | `source.event_code_from`(원본 필드) |
| 매핑하지 못한 필드 | `unmapped` | `fields[].disposition: unmapped` |
| 원본 | `raw_data` | 원본은 따로 보존한다(아카이브) |

**확인한 근거 (2026-12-03, schema.ocsf.io 1.3.0 페이지):**

| 항목 | 결과 |
|---|---|
| Network Activity `4001`(category 4), Detection Finding `2004`(category 2 Findings), Authentication `3002`(category 3), API Activity `6003`(category 6) | 확인 |
| `type_uid = class_uid * 100 + activity_id` (base_event) | 확인 |
| Network Activity `activity_id`: 0 Unknown, 1 Open, 2 Close, 3 Reset, 4 Fail, 5 Refuse, 6 Traffic, 7 Listen, 99 Other | 확인 |
| Authentication `activity_id`: 1 Logon, 2 Logoff, 3 Authentication Ticket, 4 Service Ticket Request, 5 Service Ticket Renew, 6 Preauth, 99 Other | 확인 |
| API Activity `activity_id`: 1 Create, 2 Read, 3 Update, 4 Delete, 99 Other / Detection Finding: 1 Create, 2 Update, 3 Close, 99 Other | 확인 |
| `metadata`의 `product`(필수)·`log_name`·`event_code`·`version`(필수)·`uid`·`original_time`, `product`의 `vendor_name`(필수)·`name`·`version`·`uid` | 확인 |
| `severity_id` 0~6·99, `status_id` 0 Unknown·1 Success·2 Failure·99, `unmapped`·`raw_data`(선택) | 확인 |
| Network Activity `src_endpoint`·`dst_endpoint`(`ip`·`port`·`hostname`·`mac`), `connection_info.protocol_name`·`direction_id`, `traffic.bytes_in`·`bytes_out`, `action_id` 1 Allowed·2 Denied | 확인 |
| Detection Finding `finding_info.title`·`finding_info.uid`(필수) | 확인 |
| API Activity `api.operation`, `actor`, `src_endpoint.ip`, `cloud`(필수) | 확인 |
| `user.name`, `actor.user.name`, `cloud.region`, `cloud.provider` | **확인 필요** (User·Cloud 객체 페이지를 열지 못했다) |
| 기준 버전 | schema.ocsf.io 기본값은 **1.10.0**이다. 위 확인은 1.3.0 페이지에서 했다. 어느 버전에 맞출지는 ADR-0011이 정한다(결정 필요 D5) |

### 2.1 미등록 로그는 저장하지 않는다 (사용자 결정, 2026-12-03)

| 무엇 | 어디에 | 얼마나 |
|---|---|---|
| 후보별 카운터(건수, 처음·마지막 수신, 송신지) | server 메모리 | server가 켜져 있는 동안. 후보 1000개 상한(오래 안 보인 것부터 잊는다) |
| 원본 | **저장하지 않는다.** `GET /api/v1/ingest/unmatched/stream`(SSE)으로 지금 보고 있는 화면에만 보낸다 | 구독 하나에 초당 200건까지, 넘으면 `suppressed`로 센다 |
| 브라우저 버퍼 | 화면 메모리. 후보별 최근 원본 | 후보당 200건, 화면을 떠나면 사라진다 |
| 샘플 | 관리자가 고른 원본만 **매핑 초안과 함께** 저장(`MappingVersion.samples`) | 20건, 합계 64 KiB. 관리자만 본다 |

- **아무도 화면을 보고 있지 않으면 미등록 로그는 카운터만 남고 원본은 버려진다.** 화면을 열면 그때부터 들어오는 것만 보인다. 화면의 빈 상태가 이것을 알린다.
- 제안과 미리보기는 원본을 요청 본문으로 보낸다(브라우저 버퍼 + 초안 샘플). server는 받은 원본을 남기지 않는다.
- 이 규칙은 개인정보가 들어 있을 수 있는 원본을 오래 남기지 않으려는 것이다(docs/coding-rules.md §3.5). 남는 원본은 초안 샘플뿐이고, 그것도 관리자가 고른 것이다.

## 3. 화면 흐름

```
[수신 설정 › 로그 유형 등록]  #/ingest/onboarding
 ├─ 목록 ── 탭: 미등록 후보 | 등록됨
 │   └─ 후보 선택 → 상세(실시간 원본·카운터) → 샘플 고르기 → [매핑 제안 받기]
 │        └─ 매핑 편집기 (3단: 원본 필드 | 매핑 | 결과 미리보기)
 │             ├─ [미리보기 실행] → 결과 표·요약
 │             ├─ [초안 저장]     → 로그 유형 생성(초안 1) / 초안 갱신
 │             └─ [적용]          → 확인 대화 → 적용 이력(pending → applied/failed)
 └─ 등록된 유형 선택 → 상세(활성·초안·버전·적용 이력) → [편집] → 같은 편집기 / [되돌리기]
```

화면 하나(경로 하나) 안에서 단계가 바뀐다. 화면이 열려 있는 동안 미등록 스트림을 구독하고, 떠나면 닫는다. 상태는 해시 질의(`?c=<후보>`, `?t=<로그 유형>`)에 둔다 — 새로고침·링크 공유가 된다.

### 3.0 화면 문구

설명은 본문에 문단으로 늘어놓지 않는다. 설명이 필요한 요소에만 도움말 아이콘(ⓘ, hover·focus로 여는 툴팁)을 두고, 필요 없는 요소에는 두지 않는다.
문구는 화면 코드의 `help` 상수 한 곳에 모은다. 공용 `HelpTip` 컴포넌트는 J6(셸·내비 개편)이 design-system에 만든다 — 그 전에는 `title` 속성으로 대신한다.

### 3.1 목록

12열 그리드. 위에 KPI 타일 한 줄, 아래 표.

| 패널 | span | 내용 |
|---|---|---|
| KPI: 미등록 후보 | 3 | `new` 후보 수. 0이 아니면 주의 막대 |
| KPI: 미등록 건수 | 3 | 카운터 합계(`counters.since` 이후), 스트림 연결 상태 |
| KPI: 초안 | 3 | 초안이 있는 로그 유형 수 |
| KPI: 등록된 유형 | 3 | 기본 + 사용자 |
| 표: 미등록 후보 | 12 | 형식 · 헤더 패턴 · 리스너(프로토콜:포트) · 송신지(대표 + 수) · 건수 · 처음 · 마지막 · 상태 · [매핑 만들기]/[무시] |
| 표: 등록됨 | 12 | 이름 · 출처(제품/로그 이름) · OCSF class · 형식 · 활성 버전 · 초안 · 기원(기본/사용자) · module_id |

### 3.2 후보 상세

| 패널 | span | 내용 |
|---|---|---|
| 요약 | 4 | 형식(감지 확신도), 헤더 패턴, 리스너, 송신지 목록, 건수, 처음·마지막 수신 |
| 실시간 원본 | 8 | 스트림으로 받은 최근 원본(브라우저 버퍼). 고정폭, 자른 건 표시, 행마다 "샘플로 고르기". 일시정지. **글자로만 보여준다**(HTML 해석 금지) |
| 고른 샘플 | 12 | 초안에 함께 저장될 샘플(최대 20건, 64 KiB). 크기 합계를 보인다 |

### 3.3 매핑 편집기 (3단)

| 단 | span | 내용 |
|---|---|---|
| 머리줄 | 12 | OCSF class 선택(제안 후보 + 확신도), activity(상수/필드), 출처(제품·벤더·로그 이름·이벤트 코드 필드), 식별 규칙(조건 목록), 매핑되지 않은 필드 기본 처리 |
| 원본 필드 | 3 | 필드 이름, 값 모양(IP·포트·시각…), 샘플 값, 있는 비율 |
| 매핑 | 5 | 필드마다 한 줄: 처리(매핑/승격/unmapped/버림) · 대상 OCSF 경로(카탈로그에서 선택) · 평탄화 이름 · 변환(copy/time/dict/const/sum)과 인자 · 확신도 배지 · 근거(펼치기). 상수 필드 줄 추가 |
| 결과 미리보기 | 4 | 고른 샘플 한 건의 변환 전 → 후, 오류 |

- **확신도가 낮은(`low`) 제안은 강조한다**: 줄 왼쪽 주의 막대 + "확인 필요" 배지. 색만으로 알리지 않는다.
- 관리자가 고친 줄은 "수정됨" 표시가 붙고 제안 확신도는 지운다(판단 주체가 바뀌었다).
- 매핑 검증 문제(`issues`)는 그 줄 옆에 보이고, 머리줄에 오류·경고 수를 적는다.

### 3.4 미리보기

대상은 브라우저 버퍼(그 후보의 최근 원본) + 고른 샘플이다. 이미 저장된 로그 유형을 고칠 때는 초안 샘플 + 화면을 연 뒤 들어온 원본(식별되면 미등록이 아니라서 오지 않는다 — 초안 샘플만으로 재검증한다).

| 패널 | span | 내용 |
|---|---|---|
| 요약 | 12 | 평가 건수 · 성공 · 부분 · 실패 · 미식별 · 매핑률. 실패·미식별이 있으면 상태 배지 |
| 결과 표 | 12 | 행마다 상태 · 주요 출력 열(`class_uid`·`type_uid`·시간·출발지·목적지 등) · 오류. 행을 펼치면 변환 전(원본 필드) ↔ 후(평탄화 이름) 비교 |
| 필드별 통계 | (편집기 매핑 줄에 합침) | 적용·실패·빈 값 건수 |

### 3.5 저장·적용

- **초안 저장**: 새 후보면 로그 유형을 만들고(초안 1), 있으면 초안을 덮어쓴다. 다른 관리자가 먼저 고쳤으면(`409`) "다시 불러오기"를 안내한다. 오류가 있어도 초안은 저장된다.
- **적용**: 확인 대화(바뀌는 것: 버전 n → m, 미리보기 요약). `error`가 있으면 버튼이 꺼진다. 적용 결과는 이력 표에 `대기 → 적용됨/실패`로 보인다.
- **되돌리기**: 이력의 예전 버전 행에서 "이 버전으로 되돌리기". 적용과 같은 확인 대화를 거친다.

## 4. 상태 흐름

```
후보:     new ──(매핑 만들기: 로그 유형 생성)──▶ drafting ──(적용 applied)──▶ registered
           │  ▲
           ▼  │ (되살리기)
         ignored

매핑 버전: draft ──(적용 요청)──▶ [activation pending] ──applied──▶ active ──(다른 버전 적용)──▶ inactive
             │                                     └─failed──▶ draft 그대로, 앞 활성 유지
             └─(버리기)──▶ (없음)                                inactive ──(되돌리기)──▶ active
```

- 로그 유형마다 활성 1개, 초안 최대 1개.
- 적용이 `pending`인 동안 같은 유형의 다른 적용은 `409`.

## 5. 권한

- 화면 전체가 **수신 설정 관리자** 전용이다. 권한 이름은 ADR-0003에서 정한다(D6).
- 권한 검사는 server가 한다. 화면은 `403`을 받으면 "권한 없음" 빈 상태를 보여준다(메뉴 숨김은 편의일 뿐 보안이 아니다).
- 미등록 샘플은 원본 로그라 개인정보가 들어 있을 수 있다. 일반 검색 권한으로 열리지 않게 한다.

## 6. 오류·빈 상태

| 상황 | 표시 |
|---|---|
| 후보 없음 | "미등록 로그가 없다 — 들어오는 로그가 모두 등록된 유형으로 식별되고 있다" |
| 스트림에 원본이 아직 없음 | "원본은 저장하지 않는다. 이 화면을 연 뒤 들어오는 것만 보인다" — 제안 버튼 끔 |
| 스트림 끊김 | 연결 상태 배지 + 버퍼는 그대로(새 원본만 멈춤). 재연결해도 놓친 원본은 오지 않는다 |
| 송출 상한(`suppressed`) | "초당 상한을 넘어 일부 원본을 건너뛰었다" (카운터는 정확) |
| 샘플 상한 | 20건·64 KiB를 넘으면 고르기 버튼 끔 |
| 형식 감지 실패(`unknown`) | 제안은 원본 전체를 필드 하나(`raw`)로 둔다. "형식을 직접 고른다" 안내 |
| 제안 확신도 전부 low | 머리줄 주의 배지 "제안 확신도가 낮다 — 각 줄을 확인" |
| 미리보기 전부 미식별 | "식별 규칙이 샘플과 맞지 않는다" + 식별 규칙 칸으로 이동 |
| 저장 충돌 `409` | "다른 관리자가 먼저 고쳤다" + 다시 불러오기 |
| 적용 거절 `422` | 문제 위치(`pointer`)로 이동할 수 있는 목록 |
| 적용 실패(`failed`) | 이력 행에 이유, "앞 활성 버전이 계속 쓰이고 있다" |
| `403` | "이 화면은 수신 설정 관리자만 쓸 수 있다" |
| 그 밖 | 기존 `ProblemView`(request_id 포함) |

## 7. API (초안)

[spec/openapi/log-onboarding.yaml](../../spec/openapi/log-onboarding.yaml). 요약:

| 단계 | 경로 |
|---|---|
| 1 미등록 후보 | `GET /api/v1/ingest/candidates`(카운터), `GET …/candidates/{id}`, `PUT …/candidates/{id}/status`, `GET /api/v1/ingest/unmatched/stream`(SSE, 원본 비저장) |
| 2 제안 | `POST /api/v1/ingest/suggestion`(본문에 샘플), `GET /api/v1/ingest/ocsf/classes` |
| 3 편집·저장 | `GET·POST /api/v1/ingest/log-types`, `GET …/log-types/{id}`, `PUT·DELETE …/log-types/{id}/draft`, `GET …/versions{,/{version}}` |
| 4 미리보기 | `POST /api/v1/ingest/mapping-preview`(본문에 샘플) |
| 5 적용·이력 | `GET·POST /api/v1/ingest/log-types/{id}/activations` |

경로에 제품명을 쓰지 않는다(ADR-0008). 새 오류 유형은 `urn:problem:data.ingest.mapping-invalid`(422) 하나다.

## 8. 제안 규칙 (v0, 규칙 기반)

목 서버와 첫 구현이 같은 규칙을 쓴다. AI 보조(S9)는 D3에서 정한다.

| 단계 | 규칙 |
|---|---|
| 형식 감지 | `CEF:` 접두 → cef, `LEEF:` → leef, `{`로 시작하고 JSON으로 읽힘 → json, `k=v`가 셋 이상 → kv, 같은 구분자 칸 수가 일정 → csv, 아니면 unknown |
| 값 모양 | IPv4/IPv6, 0~65535 정수이고 이름에 port → port, RFC 3339·epoch·syslog 시각 → timestamp, MAC, 정수, 서로 다른 값이 적으면 enum_like |
| 필드 → OCSF | ① 이름이 같은 속성(평탄화 이름 포함) 0.9 ② 별칭 표(`src`·`srcip`·`sourceAddress` → `src_endpoint.ip` 등) 0.8 ③ 값 모양만 맞음(IP 두 개 중 첫째 → src) 0.4~0.6 ④ 없으면 unmapped |
| class | 매핑된 속성이 가장 많이 겹치는 class. 헤더·이름 단서(`login`·`auth` → Authentication, `alert`·`signature` → Detection Finding, `eventName`·`api` → API Activity) 가산 |
| 확신도 단계 | high ≥ 0.8, medium ≥ 0.5, 나머지 low (server가 `level`로 준다) |

## 9. 남은 설계 문제 (결정 필요)

**이 문서는 아래를 결정하지 않는다.** 엔진·저장 쪽 흐름과 사람이 정한다.

| ID | 문제 | 선택지·영향 | 누가 |
|---|---|---|---|
| **D1** | **엔진 영향: 재빌드 없는 매핑 적용.** 지금 매핑은 `schema/model/mappings/*.json`을 빌드 때 생성기가 코드 표(`ModuleMappings`, field_id)로 만들고, ingest는 기동 시 매핑 JSON을 해석하지 않는다(schema/README.md §11). 화면에서 고친 매핑을 재빌드 없이 쓰려면 ingest(Go·Java 모두)가 **매핑 콘텐츠를 실행 중에 읽어 field_id 표로 컴파일**해야 한다 | (a) ingest가 콘텐츠 저장소를 구독해 새 표를 만들고 원자적으로 바꿔 끼운다(이벤트 경로는 지금처럼 정수 인덱스 표만 본다 — 이벤트마다 객체를 만들지 않는 규칙 유지) (b) 적용 = 콘텐츠를 저장소에 커밋 + 재빌드·재배포(화면은 초안·미리보기만) (c) 사용자 매핑만 별도 해석기로(기본 콘텐츠는 생성 코드 유지 — 두 경로가 생겨 결과가 어긋날 위험). 함께 정할 것: 새 `flat_name`의 **field_id 할당**(대장은 지금 생성물이다), `schema_version` 올리는 규칙(Journal 레코드 해석 규칙의 버전), 적용 중 들어온 이벤트의 버전 경계, 미리보기가 같은 컴파일러를 쓰는 방법 | ingest(D·E) + schema(A) + lead |
| D2 | **미등록 원본을 화면까지 보내는 경로** (저장하지 않기로는 결정됨, 2026-12-03 — §2.1) | 남은 것: ingest → server 전달 방식(내부 API·구독자가 있을 때만 보내기), 후보 묶음 키(리스너·형식·헤더 패턴)를 어디서 계산하는지(ingest면 데이터 경로 비용 — 미식별 건에만 계산), 카운터를 ingest·server 중 어디에 두는지(ingest가 여럿이면 합산), 상한 수치 확정(후보 1000개, 초당 200건, 초안 샘플 20건·64 KiB는 초안 값). 지금 지표 `data.ingest.quarantined.events_total`과의 관계 | D·E + H + lead |
| D3 | **자동 제안을 규칙 기반으로 할지 AI 보조로 할지 (S9)** | v0는 규칙 기반(§8). AI 보조를 붙이면 샘플(원본 로그)을 모델에 보내는 문제 — 온프레미스·개인정보, 결과 재현성. API는 `method`·`reason.kind: ai` 자리만 두었다 | 사람(S9) |
| D4 | `unmapped` 필드의 저장 위치 | OCSF `unmapped` 객체를 JSON 컬럼 하나로 / 장비 고유 필드(`raw.*`)처럼 field_id를 주고 컬럼으로 / 원본에만 남김 | A + F + ADR-0011 |
| D5 | OCSF 기준 버전과 평탄화 이름 규칙 | 1.3.0 확인 / 사이트 기본 1.10.0. `src_endpoint.ip` → `src_ip`인지 `src_endpoint_ip`인지. 카탈로그 `flat_name`이 이것을 따른다 | ADR-0011 |
| D6 | 권한 이름과 범위 | 테넌트 관리자 / 사이트 관리자, 기본 콘텐츠 수정 권한을 따로 둘지 | ADR-0003 |
| D7 | 사용자 로그 유형의 `module_id` 할당 범위 | 기본 콘텐츠와 겹치지 않는 구간, 테넌트별인지 전역인지 | A |
| D8 | `ip` 변환을 따로 둘지 | 지금 변환 목록(`transforms.json`)은 copy·const·dict·time·sum 다섯이고 IP는 `copy`가 대상 타입으로 바꾼다. 따로 두면 엔진 변환이 늘어난다(ADR-0009 §1) | A |
| D9 | 식별 규칙이 겹칠 때 | 우선순위 → 조건 수 → 적용 거절(`409`). 기본 콘텐츠(module_id 칸으로 고르는 방식)와 사용자 식별 규칙의 순서 | D·E + A |
| D10 | 기본 콘텐츠를 화면에서 고쳤을 때 다음 제품 업데이트와의 병합 | 사용자 수정 우선 / 업데이트 우선 / 충돌 표시 | lead |
| D11 | 매핑 문서와 `schema/model/mappings/*.json`의 관계 | 같은 형식으로 맞출지(지금 API는 화면 편집에 맞춘 모양), 변환기를 둘지 | A |
| D12 | 새 로그용 시각 형식 | `transforms.json`의 형식은 epoch_s·epoch_ms·yyyymmdd_hhmmss·basic_iso_ms 넷이다. 타사 로그에 흔한 RFC 3339·`YYYY-MM-DD HH:MM:SS`가 없다. 목은 `rfc3339`·`datetime`을 임시로 쓴다 | A |
