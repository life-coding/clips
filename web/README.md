# web — clips-web

웹 UI. 지금 들어 있는 것은 **PoC 콘솔**(작업 J1)이다.
저장소 비교(ClickHouse vs Lucene)와 수집 성능을 사람이 화면에서 직접 돌려보고 눈으로 확인하는 것이 목적이다.

구조는 [docs/target-architecture.md](../docs/target-architecture.md) §3.2를 따른다. 단계 2에서 `shell/`과
`design-system/`이 그대로 출발점이 된다 — **이 콘솔은 버리지 않는다.**

> 성능 **판정**의 주 근거는 bench(흐름 I)다. 콘솔에서 잰 숫자는 브라우저 렌더링 시간이 섞이므로
> 판정 근거로 쓰지 않는다 (J1 메모).

## 1. 디렉터리

| 디렉터리 | 내용 | 의존 |
|---|---|---|
| `api-client/` | API 타입·클라이언트. 타입은 `spec/`에서 **생성**한다 | – |
| `design-system/` | 토큰(라이트·다크), 표, 오류 표시, 단계도, 차트 | `api-client` |
| `shell/` | 레이아웃·내비게이션·테마 토글·해시 라우팅 | `api-client`, `design-system` |
| `apps/poc-console/` | PoC 콘솔 앱. 대메뉴 6개(J10) | 위 셋 |
| `mock-server/` | 명세 기반 목 서버. H·D·E·F·G 없이 개발·시연한다 | `api-client` |

대메뉴 6개(Dashboard·Search·Analysis·Monitor·Report·System)이고 해시 라우팅이다. 전체 메뉴 트리와 경로는
[docs/ui/navigation.md](../docs/ui/navigation.md)에 있다. 기본은 `#/dashboard`. 옛 경로(`#/monitor`·`#/stats`·`#/ingest`·`#/ingest/onboarding`)는 새 경로로 돌린다.
옛 보고서 주소 `#/board/report.daily|weekly|monthly`는 보고서 하나(`report.summary`)의 어제·지난주·지난달로 돌린다(J38).
Dashboard·Monitor › 보안 관제·Analysis › 조사·Report는 같은 장비 유형 탭 줄(`?tab=<유형>`)로 화면을 바꾼다(J39, docs/ui/type-tabs.md) — 탭은 콘텐츠의 탭 보드(`menu.tab`)에서 오고, 탭 보드의 옛 주소(`#/board/<id>`)와 옛 `?view=`는 그 탭으로 돌린다.

## 2. 준비

도구 버전의 단일 출처는 저장소 루트의 [`mise.toml`](../mise.toml)이다 (`node`, `pnpm`).

```bash
mise install            # 저장소 루트에서
corepack enable pnpm    # pnpm이 없을 때만
cd web && pnpm install
```

## 3. 명령

루트(`web/`)에서 돈다.

| 명령 | 하는 일 |
|---|---|
| `pnpm mock` | **목 서버**를 띄운다 (기본 `http://127.0.0.1:8787`) |
| `pnpm dev` | 개발 서버를 띄운다 (`http://localhost:5173`). `/api`는 목 서버로 프록시한다 |
| `pnpm build` | 전체 빌드 (`tsc -b` + `vite build`) |
| `pnpm test` | 단위 테스트. **네트워크에 의존하지 않는다** |
| `pnpm lint` | `web/` 전체를 한 번에 ESLint |
| `pnpm typecheck` | 패키지별 `tsc -b` |
| `pnpm generate` | **API 타입을 `spec/`에서 다시 만든다** (§5) |

CI(`web-lint` 잡)는 `pnpm -r run --if-present lint`와 `... typecheck`를 돌린다. `pnpm -r`은
워크스페이스 루트를 **제외**하므로 패키지 5개에 각각 `lint`가 있다. 루트의 `pnpm lint`는
사람이 한 번에 보는 용도다.

### 화면을 띄우는 가장 짧은 길

터미널 두 개가 필요하다.

```bash
# 터미널 1 — 목 서버
cd web && pnpm mock

# 터미널 2 — 개발 서버
cd web && pnpm dev
# http://localhost:5173 를 연다
```

부하는 콘솔이 아니라 단독 loggen(B3 `loggen serve`)으로 건다. 개발 빌드에서는 System › Tools › Log generator가 그 화면을 새 탭으로 연다.
결과는 System › Ingestion › Status(수신 → 저장 전 구간)와 Monitor › System(어플라이언스)에서 본다. 리스너 하나를 빠르게 시험할 때는
System › Ingestion › Listeners 행의 "테스트 로그"(그 리스너로만, 최대 1,000건·100 EPS)를 쓴다(J10).

## 4. 목 서버

`spec/openapi/`의 **제약을 지키는** 상태 있는 목이다. "그럴듯한 값"이 아니라 명세대로 거절하고 응답한다.

- 시간 범위(`time_range`)가 없으면 `urn:problem:data.query.time-range-required`로 거절한다
- 커서 페이징이 실제로 이어진다
- DSL 파싱 오류는 **열 위치와 이유**를 돌려준다 (`urn:problem:data.query.dsl-parse-error`)
- 지표 SSE(`/api/v1/ops/pipeline/stream`)를 **1초 주기**로 내려보낸다
- 리스너 추가·중지, 부하 생성 `start`/`update`/`stop` 상태 전이가 남는다
- 응답을 `spec/openapi`의 스키마로 검증하는 **적합성 테스트**가 `mock-server/src/__tests__/spec-conformance.test.ts`에 있다

목 데이터는 예약 문서용 대역(`192.0.2.0/24`, `198.51.100.0/24`, `203.0.113.0/24`)·벤치마크 대역(`198.18.0.0/15`)·사설 대역(RFC 1918)과 `example.com`만 쓴다.
실제 고객 로그를 넣지 않는다 (AGENTS.md §8).

### 환경변수

| 변수 | 기본값 | 뜻 |
|---|---|---|
| `MOCK_PORT` | `8787` | 포트 |
| `MOCK_HOST` | `127.0.0.1` | 바인드 주소 |
| `MOCK_DOWN` | – | 수집 실패 상황 재현. `<프로세스>[/<instance>][:<상태>]`를 쉼표로 이은 것 |
| `MOCK_INGEST_INSTANCES` | – | ingest를 여럿 띄운 구성 재현(S4 언어 스파이크). 예: `go,java`. 비우면 ingest 하나(`instance` 생략) |
| `MOCK_SESSION` | `superadmin` | 로그인 세션 상황(J31 → J34). `superadmin` 최상위 관리자(기본 — 개발 우회처럼 늘 로그인, 콘솔이 로그인 화면 없이 모든 화면으로 열린다, lead 결정 2026-12-25), `admin` 일반 관리자(Users·보안 정책 메뉴 없음), `readonly` 읽기 관리자(바꾸는 요청 `403`, 화면은 단추를 숨긴다), `first` 최상위 관리자 첫 로그인(비밀번호 변경 화면만), `none` 세션 없음(로그인 화면 — 목은 비밀번호를 검사하지 않는다, 빈 값만 거절) |
| `MOCK_FORWARDING` | `normal` | 전송 상황(J34). `normal` 씨앗 규칙 4개(전송 중·따라잡는 중·다시 연결 중+잃은 구간·꺼 둠), `empty` 규칙 없음, `down` forwarder 응답 없음(미리 보기·테스트 `503`, 상태 지표 `null`) |
| `MOCK_AUDIT_BROKEN` | – | `1`이면 감사 무결성 검사가 끊김을 알린다(J34 화면 상태) |
| `MOCK_CONTENT_UNAVAILABLE` | – | 지금 못 하는 콘텐츠 기능(spec/content/README.md §4.5). 예: `store.category.metrics`(카운터 저장 전 = F11 전 실제 상태), `ir.metric.min,ir.metric.max`. 그 기능을 쓰는 위젯은 `availability: unavailable`로 나가고 화면은 "데이터 없음 — <이유>"를 그린다 |

```bash
# Journal이 안 보이고 ClickHouse 저장이 늦는 상황
MOCK_DOWN=journal,store-clickhouse:stale pnpm mock

# ingest-go·ingest-java를 함께 띄웠고 java 쪽 지표가 끊긴 상황 (S4)
MOCK_INGEST_INSTANCES=go,java MOCK_DOWN=ingest/java pnpm mock
```

**보안 콘텐츠(J14).** `GET /api/v1/content/boards[/{id}]`는 A13의 묶음 생성물 `schema/gen/json/content-pack.json`을 읽어 server(H14)와
같은 규칙으로 **펼친다**(장비 유형 이름 → 코드, 상수 풀기, 화면 `device_types` → 화면 `filter` → 위젯 `scope` → 위젯 조건 순서로 `and`,
`requires`·IR 지표로 사용 가능 여부, 목 장비 대장으로 `enabled`). 위젯 질의는 원래 API(`stats/query`·`logs/search`·`devices/status`)가 답한다.
화면을 server·F11 전에 볼 수 있게 목 데이터에 다음을 더했다.

- IR 지표 `min`·`max`·`avg`(S7): 값 없는 레코드는 빼고, 하나도 없으면 `null`, 시각의 `min`·`max`는 RFC 3339 문자열.
- DDoS 공격 일정: 공격 단위로 시작 알림(10분마다 다시)과 끝난 공격의 종료 알림. 최근 1시간에 진행 중 공격 둘이 늘 있다.
- 카운터(`metrics`) 레코드 최근 2일(A11 모듈: bridgePort 합계·존 행, 장비 자원, IPS 인터페이스). 조건이 `category = metrics`를 맨 위에서
  고정할 때만 읽는다 — 다른 질의(대시보드 추이 등)에 섞이지 않는다.
- IR 원천 `attacks`(S8): ddos 레코드를 공격 단위 행으로 묶는다(spec/ir/sources.json 필드, 기간과 겹치는 공격, S9 연결된 탐지 레코드 최고 속도).
- 콘텐츠 펼치기는 S8·S10까지: `param_fields`(자리마다 인자 적용 필드), `routes`, `derive.where` 상수 풀기.
- 로그는 **5분마다 지금 시각으로 다시 만든다**(같은 씨앗). 목을 오래 띄워도 "최근 1시간"이 비지 않는다. 그때 그전 검색 커서는 이어지지 않는다.
- 장비 고르개가 결과를 내도록 방화벽·IPS·DDoS 로그의 `device_id`를 목 장비 대장의 씨앗 장비(1~4)에 맞췄다.

운영 스냅샷의 장비 종류·모듈 분포는 검색 쪽과 같은 **스키마 사전**(`schema/gen/json/dictionaries.json`)에서
고른다. ingest가 둘 이상이면 ingest의 행(프로세스 상태, 단계, 자원, 리스너)을 `instance`마다 따로 내고,
리스너 추가·조회·중지는 `?instance=`를 요구한다(없으면 `400`) — 실제 server와 같다.

상태 값은 명세의 `CollectStatus`다: `ok`, `stale`, `unreachable`, `error`, `not_configured`.
**지표가 끊기면 화면은 "데이터 없음"을 보여주고 마지막 값을 계속 그리지 않는다** (J1 화면 1).

## 5. API 타입은 생성물이다

손으로 쓰지 않는다 (ADR-0008 명세 우선, docs/coding-rules.md §4 TypeScript).

```bash
cd web && pnpm generate
```

| 생성물 | 원본 |
|---|---|
| `api-client/src/generated/data-query.ts` | `spec/openapi/data-query.yaml` |
| `api-client/src/generated/ops-metrics.ts` | `spec/openapi/ops-metrics.yaml` |
| `api-client/src/generated/ir-examples.ts` | `spec/ir/examples/*` (예제 질의 Q1~Q12) |
| `api-client/src/generated/content.ts` | `spec/openapi/content.yaml` (보안 콘텐츠 화면 API) |
| `api-client/src/generated/alerting.ts` | `spec/openapi/alerting.yaml` (알람 목록·처리, J31) |
| `api-client/src/generated/access.ts` | `spec/openapi/access.yaml` (내 세션·권한 집합 J31, 로그인·계정·보안 정책 J34) |
| `api-client/src/generated/audit.ts` | `spec/openapi/audit.yaml` (감사 조회·CSV·무결성 검사, J34) |
| `api-client/src/generated/forwarding.ts` | `spec/openapi/forwarding.yaml` (전송 규칙·미리 보기·테스트·상태, J34) |
| `api-client/src/generated/content-viz.ts` | `spec/content/widget.schema.json#/$defs/Viz`(+ common) — content.yaml이 `viz`를 `x-json-schema`로 맡겨 OpenAPI 생성물에서는 열린 객체라, 같은 JSON Schema에서 부품 타입을 만든다 |

- 생성물은 **커밋한다.** 그래야 `spec/` 변경이 web 쪽 diff로 드러난다.
- 생성은 `additionalProperties: false`로 한다. **명세에 없는 필드는 타입이 받지 않는다.**
- `spec/`이 바뀌면 `pnpm generate`를 돌리고 diff를 확인한다. 화면이 명세에 없는 필드를
  필요로 하면 **구현을 멈추고 `spec/` 변경(F4)을 먼저 제안한다** (AGENTS.md §5.4).

## 6. 실제 서버에 붙이기

**목 ↔ 실제 전환에 코드 수정이 없다.** 바꾸는 곳은 환경변수 한 곳뿐이다.

`apps/poc-console/.env.example`을 `.env.local`로 복사해서 쓴다 (`.env*`는 커밋하지 않는다).

| 변수 | 뜻 |
|---|---|
| `VITE_PROXY_TARGET` | 개발 서버가 `/api`를 넘길 곳. 목이면 `http://127.0.0.1:8787`, 실제면 clips-server 주소 |
| `VITE_API_BASE_URL` | 브라우저가 직접 부를 기준 주소. 비우면 같은 오리진으로 보내고 위 프록시를 탄다 |
| `VITE_API_CREDENTIALS` | 교차 오리진에 세션 쿠키를 보내야 할 때만 `include` |
| `VITE_LOGGEN_URL` | System › Tools › Log generator가 열 loggen 화면 주소(`http(s)`). 제품 빌드에서 비우면 메뉴가 없다. 개발 빌드 기본은 `http://127.0.0.1:8090/` |
| `VITE_AUTH_BYPASS` | 개발 우회(J34). 세션 API가 없거나 답하지 않으면 로그인 화면 없이 들어간다. **개발 빌드에서만** 읽는다: `1`·`0`, 비우면 켬. 출시 빌드(`vite build`)는 값과 상관없이 끈다. server가 `401`이면 상관없이 로그인 화면 |

```bash
# 개발 중 실제 서버 보기
VITE_PROXY_TARGET=http://<clips-server>:8080 pnpm dev

# 배포본을 서버와 다른 오리진에 올릴 때
VITE_API_BASE_URL=https://<clips-server> pnpm build
```

해석은 `api-client/src/config.ts` 한 곳에서 한다. 비밀정보를 이 파일들에 넣지 않는다 —
프런트 번들에 그대로 들어간다 (docs/coding-rules.md §3.4).

### 실제 server에 붙이는 순서 (J3에서 확인)

필요한 프로세스는 **ClickHouse(공유 compose) + server** 둘이다. ingest·store-lucene·loggen은 없어도 화면이
뜬다 — 없는 프로세스는 `unreachable`, 그 값은 "데이터 없음"으로 보인다.

```bash
# 1. 공유 ClickHouse (deploy/compose). 흐름별 DB를 쓴다 — 콘솔 확인은 clips_j
#    빈 DB에 schema/ddl/clickhouse/create.sql 을 적용하고 표본 몇백 행을 넣는다(부하 금지, AGENTS.md §6)

# 2. server — 기본 127.0.0.1:8080. 설정 키는 환경 변수로 덮어쓴다 (services/server/bootstrap/README.md)
DATA_STORE_CLICKHOUSE_DATABASE=clips_j services/server/bootstrap/run-dev.sh

# 3. 콘솔 — /api를 server로 넘긴다. 목 서버는 띄우지 않는다
cd web && VITE_PROXY_TARGET=http://127.0.0.1:8080 pnpm dev
```

**대조 테스트.** 콘솔이 보내는 요청(검색·건수·히스토그램·범위 트리·Top-N, 예제 Q1~Q12, 비교, 사전·필드·프리셋,
운영 API, SSE 첫 프레임)을 실제 server에 보내고 응답을 `spec/openapi`로 검증한다. `REAL_SERVER_URL`이
없으면 건너뛰므로 `pnpm test`는 네트워크에 의존하지 않는다.

```bash
cd web/mock-server && REAL_SERVER_URL=http://127.0.0.1:8080 npx vitest run real-server
```

**ingest가 둘일 때(S4).** server가 `ingest/go`·`ingest/java`를 함께 모으면 모니터링 화면에 instance 선택이
나온다. 단계도·표·추이는 고른 instance의 값이고 합산하지 않는다(ops-metrics.yaml 규칙 4). 수신 설정의
리스너 추가·중지는 `?instance=`를 붙여 보낸다.

### 아직 명세에 없어서 콘솔이 메꾼 것

| 미결정 | 무엇이 없나 | 콘솔이 지금 하는 일 | 정해지면 고칠 곳 |
|---|---|---|---|
| **O1** | 엔진 목록 조회(`GET /query/engines`)가 없고 `EngineName`이 닫힌 열거가 아니다 | PoC의 두 이름(`clickhouse`, `lucene`)을 안다고 가정한다 | `api-client/src/engines.ts` **한 곳** |
| **O2** | 지표 **이력** 조회가 없다 | SSE 스냅샷을 메모리에 누적해 "최근 5분"을 그린다. **새로고침하면 사라지고, 화면이 그 사실을 알린다** | `api-client/src/history.ts` |

## 6a. 보안 콘텐츠 화면 (J14)

Dashboard·Monitor·Analysis의 장비별 화면은 **코드가 아니라 콘텐츠**에서 온다(ADR-0009, SC-D1). 콘솔은 server가 펼친 화면 정의
(`GET /api/v1/content/boards/{id}`)를 그리기만 한다. 장비 유형 이름으로 분기하는 코드가 없다.

| 무엇 | 어디 |
|---|---|
| 경로 | `#/board/<화면 id>?range=<상대 기간>` 또는 `from`·`to`, `device=<device_id>`, `p.<인자>=<값>`(spec/content/README.md §4.4) |
| 메뉴 섞기 | `apps/poc-console/src/content/menu.ts` — 내장 화면 order 고정(Devices 10·System 90·Statistics 90), 콘텐츠는 `menu.order`. 장비가 없는 화면은 흐리게(SC-D4) |
| 질의 조립·주소·간격·row_filter | `content/model.ts`(순수 함수, 테스트 `content-model.test.ts`) |
| 드릴다운 | `content/drilldown.ts` — 화면(`p.<인자>`), Search(`?s=` 칩 + DSL), 로그 상세, Monitor › Devices |
| 질의 줄 | `content/queue.ts` — 화면당 동시 8개, 같은 요청은 한 번(SC-N4) |
| 위젯 데이터 | `content/useWidgetData.ts` — 실행 API 직접 호출(SC-D6), 자동 간격 사다리, 이전 기간 비교, 탭 숨김이면 멈춤(SC-N3) |
| 부품 9종 | `design-system/src/viz/` — `StatCompare`·`TimeSeriesChart`(line·stacked·mirror)·`GanttChart`·`RankTable`(top_table·list)·`HeatMatrix`·`CategoryBarChart`. SVG·HTML로 직접 그린다(마크마다 누를 수 있고 키보드·화면 낭독기가 닿게). 차트는 "표" 단추로 같은 값을 표로 본다 |

## 6b. Monitor › 알람 (J31)

침해 확인 흐름(docs/ui/core-flow.md 확정 v1, 시안 `docs/ui/mockups/core-flow/`). 알람 행 → IP 값 → 로그 행 **3번**에 원본·앞뒤 로그까지 가고,
화면은 바뀌지 않고 오른쪽 옆 패널 안에서만 바뀐다. 전역 종도 이 화면으로 온다(`#/monitor/alerts`, `?alert=<id>`면 그 알람의 패널).

| 무엇 | 어디 |
|---|---|
| 규칙(정렬·타일·거르기·패널 쌓기·IR 조립) | `apps/poc-console/src/alerts/model.ts`(순수 함수, 테스트 `j31-alerts.test.tsx`) |
| 목록 폴링(5초, `X-Background: 1`)·세션·장비 대장·칸 하나 | `alerts/data.ts` — 실시간은 **폴링**이다(콘솔 WebSocket 계약 없음, lead 결정 2026-12-22) |
| 화면 | `AlertsPage.tsx`(목록·처리 줄), `AlertPanel.tsx`(요약·근거 로그·처리 기록), `EntityPanel.tsx`(개체 — IP), `LogPanel.tsx`(원본·앞뒤) |
| 전역 종 | `monitor/useBellAlerts.ts` — 열린 알람. 알람 API를 못 쓰면 예전 파이프라인 신호로 |
| 목 | `mock-server/src/alerts.ts`(전이 표·세션 상황), `incident.ts`(사건 하나: 방화벽 대량 차단 + 허용 + IPS 탐지 + WAS→DB, 원본 줄 포함) |

- **`fire_count`(묶인 건수, CF-D12)는 아직 명세에 없다.** H33 spec PR이 `AlertFields`에 더한다(lead 결정). 그 전까지 임시 확장 타입은
  `api-client/src/alerting.ts` 한 곳(`TODO(H33)`), 목 적합성 검사는 `mock-server/src/spec-schemas.ts` `PENDING_PROPERTIES`에서만 그 칸을 받는다.
- 읽기 관리자(권한 집합에 `change` 없음)는 처리 단추·메모·일괄 처리를 **숨긴다**(access.md AC-R11). 막는 것은 server다.
- 주의 상자(CF-D13)는 계약(S30) 전이라 자리만 두고 숨겼다(`data-slot="cf-d13-callout"`).

## 6c. 로그인·계정·감사·로그 전송 (J34)

docs/ui/access-forwarding.md 확정 v1(AF-D1~D10), 시안 `docs/ui/mockups/access-forwarding/`.

| 무엇 | 어디 |
|---|---|
| 로그인 문(세션 확인 → 메인·비밀번호 변경·로그인, 개발 우회, 세션 만료 창 AF-D7, 내 권한) | `apps/poc-console/src/access/AuthGate.tsx`, 규칙 `access/model.ts`. 401 알림은 `api-client/src/auth-events.ts` 한 곳 |
| 내 계정 메뉴(AF-D10) | `shell/src/AccountMenu.tsx` — 앱이 이름·종류·동작을 넘긴다 |
| System › Access › Users·보안 정책·Audit | `access/UsersPage.tsx`·`SecurityPolicyPage.tsx`·`AuditPage.tsx`. Users·보안 정책은 최상위 관리자(`account`)에게만 메뉴가 있다(`buildNavSections({ accountAdmin })`) |
| System › Forwarding | `forwarding/ForwardingPage.tsx`(목록·상세), `RuleEditor.tsx`(넓은 옆 패널 720px — 새 전송·고치기), 규칙 `forwarding/model.ts`. `?new=1`·`?peek=rule:<id>` |
| 목 | `mock-server/src/access.ts`·`audit.ts`·`forwarding.ts`, 경로 `access-routes.ts` |

**개발 중에는 로그인 입력 없이 바로 들어간다**(사용자 요청 2026-12-23): 목 기본 세션(`superadmin`)·server 개발 우회는 세션을 돌려주므로 바로 메인이고,
세션 API가 없으면 개발 우회(`VITE_AUTH_BYPASS`, 개발 빌드 기본 켬)로 들어간다. 로그인 화면을 보려면 `MOCK_SESSION=none`(또는 `first`)으로 목을 띄운다.

## 7. 로그 값은 적대적 입력이다

보안 장비 로그의 URL·사용자명·공격명·파일명은 공격자가 넣은 문자열일 수 있다
(docs/coding-rules.md §3.2 "웹 출력"). 그래서:

- **`dangerouslySetInnerHTML`을 쓰지 않는다.** React의 기본 이스케이프만 쓴다
- **로그 값으로 링크를 만들지 않는다.** `design-system/src/sanitize.ts`의 `safeHttpUrl`을
  통과한 `http`·`https`만 링크가 된다 (`javascript:`, `data:`는 글자로만 보여준다)
- 제어문자·ANSI 이스케이프는 보이는 기호로 바꾸고, 한 칸 길이에 상한을 둔다(`sanitizeCell`)
- 권한 검사를 화면에 의존하지 않는다. **서버에서 한다** (docs/coding-rules.md §3.3)

## 8. 의존성

PoC에 필요한 최소만 둔다. 새로 더하면 PR에 이유와 라이선스를 적는다 (AGENTS.md §8).

| 패키지 | 왜 | 라이선스 |
|---|---|---|
| `react`, `react-dom` 19 | J1 기술 스택 | MIT |
| `vite` 7 | 같음 | MIT |
| `uplot` 1.6 | 차트. 지표 화면이 1초마다 갱신되므로 가벼운 것이 필요하다. 의존성 0개, 최소화 51KB(gzip 22KB) | MIT |
| `openapi-typescript` | `spec/openapi/` → 타입 생성 (개발 전용) | MIT |
| `ajv`, `ajv-formats`, `yaml` | 목 서버의 명세 적합성 테스트 (개발 전용) | MIT |
| `vitest`, `@testing-library/*`, `jsdom` | 단위 테스트 (개발 전용) | MIT |

차트는 **uPlot 하나만** 쓴다. Chart.js·Recharts는 번들이 크고(수백 KB) 1초 주기 갱신에
불리하다. uPlot은 캔버스에 직접 그려 갱신이 싸다.

## 9. 범위 밖 (PoC에서 하지 않는 것)

사용자가 고르는 대시보드 위젯(콘텐츠 화면은 J14에 있다), 저장 검색, 보고서, 알람 룰 편집·통지 채널 설정(알람 목록·처리는 J31), 장비별 분석 팩, Live Tail,
자동완성·필드 설명 툴팁, 기존 web 프로젝트 이관. 디자인 완성도는 **읽기 쉬운 수준**까지다 (J1 범위 밖).
