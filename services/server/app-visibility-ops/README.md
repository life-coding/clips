# app-visibility-ops — 운영 API `/api/v1/ops/*`

PoC 콘솔의 모니터링·수신 설정·부하 생성 화면이 부르는 운영 API. 작업 문서: [H6](../../../docs/plan/tasks/H6.md).
형식은 [`spec/openapi/ops-metrics.yaml`](../../../spec/openapi/ops-metrics.yaml)이 전부다.

| 클래스 | 하는 일 |
|---|---|
| `OpsApi` | 입구·라우팅. `handle(ApiRequest, StreamSink)` |
| `OpsSettings`, `ScrapeTarget` | 검증을 마친 설정(대상, 주기, 상한). 키 읽기는 bootstrap `ServerConfig` |
| `PipelineCollector` | 주기마다 대상의 `GET /internal/metrics`를 동시에 부르고 링버퍼에 쌓는다 |
| `MetricsShape` | 받은 `ProcessMetrics`를 명세 모양으로 거른다(모르는 필드 버림, 틀린 값은 `null`) |
| `SnapshotAssembler` | 대상별 결과 → `PipelineSnapshot` |
| `SnapshotStreams` | SSE 연결들(상한, 최신 것만, keep-alive, 느린 클라이언트 끊기) |
| `ListenerView` | ingest 지표 → `ListenerListResponse`·`Listener` |
| `LoadgenClient` | loggen 제어 API 위임 |
| `BoundedHttp` | 다른 프로세스 호출(응답 1 MiB 상한, 시간 상한, 프록시·리다이렉트 안 씀) |

## 왜 이 모듈인가 (ADR-0001)

- **app 계층:** 이 코드는 콘솔(visibility 제품) 화면이 부르는 HTTP 입구다. 데이터 플랫폼에 기능을 더하지 않고, 다른 프로세스가
  spec으로 내놓은 지표·제어 API를 읽어 화면 모양으로 합칠 뿐이며, 아래 계층에서 쓸 일이 없다. `data-*`에 두면 HTTP 클라이언트·
  화면용 합치기 규칙이 데이터 플랫폼에 들어간다.
- **새 모듈:** `app-visibility-search`는 검색·통계(data-query 실행)다. 운영 API는 질의를 실행하지 않고 수명이 다르다(단계 2에서
  수신 설정 화면과 합쳐지며 경로가 바뀔 `poc` 엔드포인트가 많다). 따로 두면 그때 떼어 내기 쉽다.
- **의존:** `app-visibility-ops → app-visibility-search`(요청·응답 값 `ApiRequest`·`ResponseSink`·`Problem`만) → `data-query`(JSON).
  같은 제품 앱(`app.visibility`) 안의 의존이라 ArchUnit "제품 앱끼리 의존 금지"(`app.<도메인>` 단위)에 걸리지 않는다. bootstrap이
  두 API를 같은 바인딩(`ApiHandler`)으로 묶을 수 있는 것이 이 의존의 이유다.

## 1. 엔드포인트

| 경로 | 처리 |
|---|---|
| `GET /api/v1/ops/pipeline` | 링버퍼의 가장 최근 스냅샷. 첫 수집 전(기동 직후 ~1초)은 `503 common.service-unavailable` |
| `GET /api/v1/ops/pipeline/stream` | SSE. `event: snapshot` / `id: <collected_at epoch ms>` / `data: <PipelineSnapshot 한 줄>`. 연결 수 상한을 넘으면 `503` |
| `GET /api/v1/ops/listeners` | ingest 지표의 `ingest.listeners[]`로 만든 목록. `status`는 ingest 수집 상태 |
| `GET /api/v1/ops/listeners/{id}` | 그 리스너. 없거나 id 규칙에 맞지 않으면 `404` |
| `POST /api/v1/ops/listeners`, `DELETE …/{id}` | **`503 common.service-unavailable`** (아래 §3) |
| `GET /api/v1/ops/loadgen` | loggen `GET` 결과 그대로. 닿지 못하면 `200 {"state":"unavailable","error":…}` |
| `PUT /api/v1/ops/loadgen` | loggen `PUT` 결과 그대로(오류 problem도 상태·본문 그대로). 닿지 못하면 `503 data.ops.loadgen-unavailable`. 본문이 JSON 객체가 아니면 `400` |

그 밖의 경로·메서드는 `404 common.not-found`다(405가 문제 유형 등록부에 없다 — 검색 API와 같다). 모든 응답에 `X-Request-Id`가 있다.

## 2. 수집과 스냅샷 조립

```
대상마다 GET http://<host:port>/internal/metrics  (동시에, 비동기)
    │ scrape-timeout(800ms)까지 기다림. 못 받으면 요청 취소 → unreachable
    ▼
MetricsShape: 명세 필드만, 틀린 값은 null, 필수(process·collected_at·window_seconds)가 틀리면 error
    ▼
상태 판정 → SnapshotAssembler → 링버퍼(history개) → SSE 구독자 깨우기
```

| 상태 | 언제 | 그 대상의 지표 |
|---|---|---|
| `ok` | 받았고 `collected_at`이 `stale-after`(5초) 안 | 합친다 |
| `stale` | 받았지만 `collected_at`이 오래되었다(프로세스의 계산 루프가 멈췄다). `collected_at`·`age_ms`를 낸다 | **쓰지 않는다** |
| `unreachable` | 연결 거절, 끊김, 시간 상한 | 쓰지 않는다 |
| `error` | HTTP 200이 아님, JSON 아님, 모양이 다름, 응답 1 MiB 초과, **응답의 `process`가 설정과 다름**(포트를 잘못 적었다) | 쓰지 않는다 |
| `not_configured` | 설정에서 주소를 비웠다 | – |

합치는 규칙 (명세 규칙 1 "ok가 아니면 그 프로세스가 원천인 값은 null"을 지키는 방식):

- `ok`가 아닌 대상은 **값에 아무것도 보태지 않는다.** 그 대상의 단계·자원 행은 빠지고, 그 대상만이 원천인 묶음(예: ingest가 죽으면
  `ingest`, `journal`)은 나오지 않는다. 0으로 채우지 않는다. 화면은 `processes[]`를 먼저 보고 "데이터 없음"을 판단한다.
- 배열(`stages`, `consumers`, `resources`, `journal.streams`, `ingest.listeners`)은 이어 붙인다. `stages`는 단계도 순서
  (`recv → parse → journal_append → store_insert`)로 놓고 비어 있는 `process`를 채운다. `resources`의 `process`·`instance`는 설정 값이다.
- `by_device_type`·`by_module`은 코드값별로 더한다. 한 원천이라도 값이 없으면 합은 `null`이다.
- 같은 스칼라를 여러 프로세스가 내면(ingest Go·Java를 함께 띄운 경우의 `io`·`latency`): 이름이 `_total`이면 더하고, 그 밖에는
  모두 같을 때만 그 값, 다르면 `null`(어느 쪽인지 모른다).
- `host`는 server가 낸다(같은 호스트라고 본다, 어플라이언스). `mem_available_bytes`는 `null`이다 — JVM은 free만 주고 그것은
  available과 다르다.
- `query`(`QueryMetrics`)는 내지 않는다. server의 질의 지표를 재는 곳이 아직 없다(H6 남은 문제).
- server 자신은 HTTP를 거치지 않고 bootstrap의 `ServerMetrics` JSON을 같은 길(`MetricsShape`)로 읽는다.

## 3. 리스너: 읽기 전용 (H6 결정)

ingest(D1 Go·E1 Java)에는 리스너를 추가·중지하는 API가 없다. 리스너는 ingest 설정 파일의 `listeners`로 정하고, 열지 못하면
ingest가 기동하지 않는다. 그래서:

- **목록·하나(GET)는 ingest 지표에서 만든다.** 지표에는 ingest가 **연** 리스너만 있으므로 `status`는 `listening`이다. 추가 요청 없이
  스냅샷과 같은 시점을 가리킨다. `Listener`는 `protocol`·`port`가 필수라 그 둘이 없는 항목, `Listener.id` 규칙에 맞지 않는 id는 뺀다.
- **추가·중지(POST·DELETE)는 명세의 `503 common.service-unavailable`("하위 구성요소를 쓸 수 없다")로 거절한다.** `detail`이 이유와
  대안(설정 파일 + 재시작)을 말한다. 명세에 그 두 엔드포인트의 `503`이 있다. 404(경로가 없다)나 501(등록부에 없다)보다 콘솔이
  이미 다루는 응답이다.
- ingest가 리스너 관리 API를 갖게 되면(spec `ingest.yaml`에 내부 API 추가 → D·E 구현) 이 모듈의 POST·DELETE만 위임으로 바꾸면 된다.

## 4. SSE

- 연결마다 요청 스레드(가상 스레드) 하나가 "새 스냅샷을 기다렸다 쓴다"를 되풀이한다. 수집기는 최신 스냅샷을 놓고 깨우기만 한다 —
  연결에 직접 쓰지 않으므로 느린 클라이언트가 수집을 붙잡지 못한다.
- **최신 것만:** 연결하면 최신 스냅샷부터. 쓰는 사이 여러 개가 나왔으면 마지막 것만. `Last-Event-ID`는 참고만 한다(명세).
- **keep-alive:** 새 스냅샷 없이 15초면 `: keep-alive`.
- **느린 클라이언트:** 쓰기 하나가 `stream.write-timeout`(10초)보다 막히면 감시 스레드가 그 연결의 스레드를 인터럽트한다. 소켓 채널은
  인터럽트로 닫히므로 막힌 쓰기가 풀리고 연결 자리와 스레드가 돌아온다.
- **상한:** `stream.max-clients`(16). 넘으면 `503`.
- **종료:** `OpsApi.close()`가 모든 연결을 정상 종료시킨다(bootstrap이 HTTP 종료보다 먼저 부른다).

## 5. loggen 위임

loggen 제어 API(B1·B2 `--control-addr`, [tools/README.md](../../../tools/README.md) "제어 API")는 같은 명세의 같은 경로를 구현한다.
server는 모양을 바꾸지 않고 전달하되 JSON 객체인지, 크기(1 MiB)·시간(`loadgen.timeout`) 상한을 본다. 명령 검증(모르는 필드,
`action`)은 loggen이 한다 — 두 곳에서 검증하면 규칙이 갈라진다. `X-Request-Id`는 server가 정한 값을 loggen에 넘기고 응답에도
그 값을 쓴다(loggen이 돌려준 헤더를 옮기지 않는다).

## 6. 테스트

```bash
./gradlew :services:server:app-visibility-ops:test
```

| 테스트 | 무엇 |
|---|---|
| `PipelineCollectorTest` | 가짜 `/internal/metrics` 서버들(루프백)로: 조립과 명세 대조, 모르는 필드·틀린 값(→ `null`)·0 보존, 대상 다운(`unreachable`, 값이 빠짐), `not_configured`, `error` 다섯 경우, `stale`, 늦은 대상의 시간 상한, ingest 둘 합치기, 링버퍼 |
| `OpsApiTest` | `PipelineSnapshot`·`ListenerListResponse`·`Listener`·`LoadgenState`·`Problem`을 명세 원본과 대조. 리스너 읽기·거절, loggen 위임·오류 그대로·닿지 못함 |
| `SnapshotStreamsTest` | SSE 형식, 최신 것만, keep-alive, 연결 수 상한(503)과 자리 반환, 정상 종료, 쓰기가 막힌 클라이언트 끊기 |

실제 HTTP 위의 SSE·종료는 bootstrap `OpsHttpTest`가 본다. `OpenApiSchema`는 app-visibility-search 테스트의 것을 옮겨
`ops-metrics.yaml`용으로 고쳤다(`unevaluatedProperties`, `minimum`·`maximum`, `pattern`, `maxLength`, `minItems`를 더 본다).
