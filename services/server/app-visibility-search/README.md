# services/server/app-visibility-search

로그 검색·통계 API (S1, S2). 흐름 H, 작업 [H1](../../docs/plan/tasks/H1.md).

계층 의존은 **한 방향뿐이다**: `app-visibility-search` → `data-query` (ADR-0001).
반대 방향 의존은 없고 `services/server/architecture-test`가 검사한다.

**HTTP 프레임워크를 쓰지 않는다.** 이 모듈은 프레임워크에 묶이지 않은 요청·응답 값
(`ApiRequest`·`ApiResponse`·`ResponseSink`)만 다루고, 실제 서버 바인딩은 조립 모듈(`services/server/bootstrap`)이 한다.
그래서 테스트가 네트워크 없이 전 경로를 돌린다 (AGENTS.md §6).

---

## 1. 엔드포인트

경로와 요청·응답 모양은 `spec/openapi/data-query.yaml` **그대로**다.
`OpenApiContractTest`가 실제 응답을 그 YAML 원본과 대조한다.

| 메서드 | 경로 | 내용 |
|---|---|---|
| POST | `/api/v1/logs/search` | 로그 검색 (S1) |
| POST | `/api/v1/stats/query` | 통계 집계 (S2) |
| POST | `/api/v1/query/compare` | 저장소 비교 — **PoC 전용, 단계 2에서 제거** |
| GET | `/api/v1/logs/fields` | 검색에 쓸 수 있는 필드 목록 |
| GET | `/api/v1/logs/presets` | 범위별 검색 프리셋 (H3, §1.3) |
| GET | `/api/v1/dictionaries`, `/api/v1/dictionaries/{name}` | 코드값 사전 (H3, §1.3) |
| GET | `/api/v1/logs/device-types` | 범위 안에 로그가 있는 장비 유형 (H8, §1.4) |

요청은 **DSL 문자열 또는 IR 직접 전달 중 하나**다. 섞어 보내면 거절한다.
검색은 `ir`/`dsl`로, 통계는 `ir`/`aggregation`으로 가린다 — 통계의 `dsl`은 선택이기 때문이다.

### 1.1 응답의 측정값

PoC는 ClickHouse와 Lucene을 같은 조건으로 비교한다. 비교가 되려면 **응답 자체에 실행 정보**가
있어야 하고, J(콘솔)와 I(bench)가 그 값을 쓴다.

`meta`에 `engine`, `engine_default_used`, `took_ms`, `scanned_rows`, `returned_rows`,
`truncated`, `limit_applied`, `warnings`, `request_id`가 있고, 통계는 `from_rollup`과
`rollup_interval`을 더한다.

**숫자가 `null`이면 엔진이 그 값을 모른다는 뜻이고 0이 아니다** (`spec/openapi/common.yaml` §6).

### 1.2 스트리밍

검색 응답은 행을 힙에 모으지 않는다. 엔진이 행을 넘기는 대로 출력에 밀어 넣는다
(`SearchResponseWriter`, `spec/interfaces/query-engine.md` §4.1, Q6 대비).

그래서 **응답의 멤버 순서가 명세의 선언 순서와 다르다**: `rows`가 먼저 오고 `meta`·`page`가
뒤에 온다. `took_ms`·`returned_rows`·`next_cursor`는 마지막 행이 지나간 뒤에야 정해지는
값이기 때문이다. JSON 객체의 멤버는 순서가 없으므로 스키마를 어기는 것은 아니다.

입구는 둘이다 (H4).

| 입구 | 쓰는 곳 | 본문 |
|---|---|---|
| `handle(ApiRequest, ResponseSink)` | HTTP 바인딩(`services/server/bootstrap`) | `ResponseSink.start(status, contentType, headers)`가 준 출력에 흘려 쓴다 |
| `handle(ApiRequest) → ApiResponse` | 테스트, 결과가 작다고 아는 호출자 | 위 입구에 메모리 버퍼를 얹은 것 |

검색은 **첫 행을 쓰기 직전**에 상태 200과 헤더를 확정한다. 그 전의 실패(검증, 엔진 선택, 엔진이 행을 내기 전 실패)는
RFC 9457 오류 본문으로 `sink`에 나간다. 그 뒤의 실패는 오류 본문으로 바꿀 수 없으므로 `ResponseAbortedException`이고,
바인딩은 응답을 정상 종료하지 않고 연결을 끊는다 — 클라이언트가 잘린 JSON을 완결된 응답으로 받지 않게
(H4 결정 2, [bootstrap README §3.1](../bootstrap/README.md)). 버퍼 입구는 같은 실패를 원래의 오류 본문으로 돌려준다.
통계·비교·필드 목록·사전·프리셋은 상한 안의 표 하나라 다 만든 뒤 한 번에 보낸다. `StreamingApiTest`가 확정 시점과 실패 처리를 검사한다.

CSV·Excel 내보내기 포맷은 H1 범위 밖이다.

### 1.3 사전·프리셋 (H3)

내용은 A3 생성물(`:schema:model`의 `gen/json/dictionaries.json`·`gen/json/search-presets.json`)을 **그대로** 낸다.
읽기·고르기는 `data-query`의 `catalog` 패키지(`DisplayDictionaries`, `SearchPresets`)가 기동 때 한 번 하고,
이 모듈의 `CatalogEndpoints`는 파라미터 검증·ETag·JSON만 맡는다 (ADR-0001). 고르는 규칙은
[data-query README §6](../data-query/README.md#6-사전검색-프리셋-h3)에 있다.

| 항목 | 규칙 |
|---|---|
| `ETag` | 버전에서 만든 강한 태그. 사전: 사전 `version` + 생성물 `version` + `schema_version`. 목록: 사전 이름·버전 전체의 SHA-256 앞 16자 + `schema_version`. 프리셋: 프리셋 파일 `version` + `schema_version` + 실제로 쓴 범위 |
| `If-None-Match` | RFC 9110 약한 비교(`W/` 무시), 목록, `*`. 같으면 `304`(본문 없음, `ETag`·`X-Request-Id`는 있음). 256자를 넘는 값은 무시한다(조건부 헤더는 최적화라 무시해도 틀리지 않고, 목록 엔드포인트에는 400이 없다) |
| `/dictionaries/{name}` | `DictionaryName` 규칙(`^[a-z][a-z0-9_]*$`, 64자)과 다르면 400, 없는 사전이면 404 |
| `/logs/presets` 파라미터 | 형식이 틀리면(패턴·정수·`minimum: 1`) 400, 사전에 없는 값도 400(`bad-request`) |

`schema_version`을 섞는 이유: module_id 사전의 `version`은 대장의 값이라 사람이 올리지 않는다(A3 남은 문제).
스키마가 바뀌면 태그가 달라져야 화면이 낡은 사전을 들고 있지 않는다.

비교 엔드포인트만 예외로 행을 쌓는다. 결과 일치를 보려면 쌓을 수밖에 없고, 행 내용 대신
**필드 이름 순으로 정규화한 지문만** 들고 있는다(엔진별 필드 순서 차이가 오탐이 되지 않게).

### 1.4 로그가 있는 장비 유형 (H8)

`DeviceTypesEndpoint`는 파라미터 검증과 JSON만 맡고, 세기·라벨 붙이기는 `data-query`의 `presence.DeviceTypePresence`가 한다.

| 항목 | 규칙 |
|---|---|
| 실행 | 엔진 인터페이스를 늘리지 않고 **집계 IR**로 묻는다: 범위를 UTC 날짜 경계로 넓힌 `group_by [device_type, device_id]` + `count`, 기본 엔진. ClickHouse는 이 모양을 일 단위 요약 `rollup_device_types_1d`로 답하고(롤업 선택 규칙: 같은 간격·원천 수면 키 열이 적은 롤업), InMemory·Lucene은 원본에서 같은 IR을 실행한다 |
| 장비 수 | (유형, 장비) 쌍이 행 상한(`min(100000, max_rows)`)에 닿으면 유형으로만 다시 묻고 `device_count: null` |
| 라벨 | 표시용 `device_type` 사전. 0은 `OTHER`(표시 이름 `null` — 콘텐츠에 없다), 사전에 없는 코드(폐기 코드 포함)는 `name`·`display_name`·`origin`이 `null`. 사전 항목은 `origin: builtin` |
| 순서 | 사전 `sort_order`, 사전에 없는 코드는 그 뒤 코드 오름차순(0이 맨 앞) |
| 파라미터 | `from`·`to` 없으면 `time-range-required`, RFC 3339가 아니면(오프셋 필수, 64자) `bad-request`, `from >= to`면 `invalid-time-range`, 요청 범위 366일 초과는 `bad-request`. `registered_only`는 `true`/`false`만 받고 무시한다 |
| 장비 관리 | 아직 없다: `registry: none`, `registered: null`(spec O10). ETag 없음 |

---

## 2. 테넌트와 권한

**테넌트를 요청에 담을 길이 없다** (ADR-0002).

- `spec/ir`의 루트가 `additionalProperties: false`이므로 IR에 `tenant_id`를 넣을 수 없다.
- 요청 본문의 허용 멤버 목록에도 자리가 없다.
- 유일한 출처는 `RequestIdentity`이고, 그 값으로 `QueryExecutor`가 `ExecutionContext`를 만든다.
  엔진은 그 객체에서만 테넌트를 읽는다.

`SearchApiTest`의 `tenantIsolation`·`tenantCannotBeRequested`가 이를 증명한다.

인증은 **자리만** 있다. v0에는 세션·토큰 구현이 없고(`spec/openapi/common.yaml` §5는 스킴만
선언한다) `RequestIdentity.development()`가 온프레미스 기본값 `tenant_id = 0`을 쓴다.
**하드코딩된 개발용 값은 그 한 곳에만 있다.** 단계 2 platform 흐름이 교체한다.

---

## 3. 오류

모든 오류는 `application/problem+json`으로 RFC 9457 `Problem`을 돌려준다.
유형 → 상태코드·제목 대응은 `Problems`에 한 곳으로 모여 있고 출처는
`spec/openapi/common.yaml` §1의 등록부다.

- DSL 파싱 오류는 `errors[].line`·`column`에 위치를 담는다 (화면이 입력창의 그 자리를 가리킨다).
- IR 검증 오류는 `errors[].pointer`에 JSON Pointer를 담는다.
- **스택 트레이스·내부 경로·예외 이름을 담지 않는다.** 입력 발췌는 제어문자를 지우고 256자로
  자른다 (docs/coding-rules.md §3.4).
- 클라이언트가 보낸 `X-Request-Id`는 응답 헤더로 되돌아가므로 안전한 문자만 남긴다
  (헤더 주입·감사로그 위조 방지). 없으면 서버가 만든다.

---

## 4. 알려진 제한

| 항목 | 지금 | 왜 |
|---|---|---|
| `GET /api/v1/logs/fields`의 `category`·`device_type`·`module_id` | 사전에 **없는** 코드는 **400**(`bad-request`). 사전에는 **있지만** 필드 매핑이 없는 코드(PoC 밖 모듈, 그런 모듈만 내는 장비 유형)는 **422**(`unsupported-capability`, 상세에 "매핑되지 않은 모듈") | 공통 필드만 돌려주면 클라이언트가 걸러졌다고 믿는다 — 조용히 좁히지 않는다. 매핑이 늘면 422가 200으로 바뀐다 |
| `description`·`label_dictionary` | 스키마 생성물(field-index.json) 값 그대로. 없으면 `null` | 별칭에는 원 필드의 값이 쓰인다(H3) |
| 필드 목록의 내용 | 스키마 레지스트리 생성물(`SchemaFieldRegistry`) | `tenant_id`는 내놓지 않는다(실행 계층이 주입, ADR-0002) |
| 메서드 불일치 | 404 | 405는 문제 유형 등록부에 없다 |

---

## 5. Q1~Q12 v0 지원 여부

표는 [`services/server/data-query/README.md` §4](../data-query/README.md#4-q1q12-v0-지원-여부)에 있다.
DSL과 IR의 표현력이 정하는 것이라 그 모듈에 둔다. 엔진별 지원 여부는 F·G 흐름이 적는다.

---

## 6. 명령

```bash
./gradlew :services:server:app-visibility-search:test
./gradlew :services:server:app-visibility-search:build   # SpotBugs + -Werror 포함
```
