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
| `UnmatchedStream` | 실시간 원본 SSE(H13): 구독자가 있을 때만 1초마다 최근 1분 안에 줄이 든 후보(32개까지)의 격리분 최신 줄을 읽어 연결 뒤 새 줄만 `UnmatchedBatch`로 보낸다 |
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
| `GET·POST /api/v1/ops/listeners`, `GET·PUT·DELETE …/{id}` | **저장한다**(S5·H9): PostgreSQL `data.listener` + ingest별 실제 상태(아래 §3) |
| `POST /api/v1/ops/listeners/{id}/test-logs` | 그 리스너로만 테스트 로그(1~1,000건, 1~100 EPS, server가 강제, `TestLogSender`) |
| `/api/v1/devices*` | 장비 대장(device-registry.yaml): 등록·수정·삭제됨 표시·토큰 발급·폐기, `unregistered`(ingest 표 합산), `status`(장비별 수신) |
| `/api/v1/device-types*` | 내장 + 사용자 정의(1000+) 장비 유형 |
| `GET /api/v1/ingest/config/revision` | server 리비전과 ingest마다 적용 리비전·실패 이유(ingest-config.yaml) |
| `/api/v1/ingest/candidates*` | 처음 보는 로그 종류 후보(ingest 표 합산), 상태(ignored), 격리 원본 중계·재처리 시키기(log-onboarding.yaml). H13: 형식·서명·송신지는 ingest 후보 카운터에서(가장 많이 받은 ingest의 형식, 송신지는 IP로 더함), 격리 줄의 `listener`는 server가 리스너 표에서 채운다 |
| `GET /api/v1/ingest/unmatched/stream` | 실시간 원본 SSE(H13, `UnmatchedStream`). `candidate_id`로 거른다(모양이 틀리면 400), 연결 8개 상한(넘으면 503), 구독을 감사에 남긴다. 원천이 격리분이라 격리하지 못한 줄은 보이지 않고, 새 후보의 첫 줄은 후보 표 수집(5초) 뒤에 보인다 |
| `GET /api/v1/ops/loadgen` | **개발 전용** — `OpsSettings.loadgenEnabled`가 꺼져 있으면(제품 기본값) 경로가 없다(`404`, IC-R20). 켜져 있으면 loggen `GET` 결과 그대로. 닿지 못하면 `200 {"state":"unavailable","error":…}` |
| `PUT /api/v1/ops/loadgen` | 개발 전용(위와 같다). loggen `PUT` 결과 그대로(오류 problem도 상태·본문 그대로). 닿지 못하면 `503 data.ops.loadgen-unavailable`. 본문이 JSON 객체가 아니면 `400` |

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
  (`recv → parse → journal_append → store_insert`)로 놓는다. 배열의 행마다 비어 있는 `process`·`instance`를 원천 대상의 값으로
  채운다(S4 규칙 4) — ingest Go·Java를 함께 띄우면 같은 이름의 행이 둘이고, 합산하지 않는다. `resources`의 `process`·`instance`는 설정 값이다.
- `by_device_type`·`by_module`은 코드값별로 더한다. 한 원천이라도 값이 없으면 합은 `null`이다.
- 같은 스칼라를 여러 프로세스가 내면(ingest Go·Java를 함께 띄운 경우의 `io`·`latency`): 이름이 `_total`이면 더하고, 그 밖에는
  모두 같을 때만 그 값, 다르면 `null`(어느 쪽인지 모른다).
- `host`는 server가 낸다(같은 호스트라고 본다, 어플라이언스). `mem_available_bytes`는 `null`이다 — JVM은 free만 주고 그것은
  available과 다르다.
- `query`(`QueryMetrics`)는 server 자신의 묶음을 그대로 옮긴다(S4·H7: `stream_aborted_total`·`by_engine[]`). 다른 프로세스가 낸
  `query`는 섞지 않는다 — 합치는 규칙이 명세에 없다. `qps`·분위수·`rejected_total`은 재는 곳이 없어 생략된다(0이 아니다).
- server 자신은 HTTP를 거치지 않고 bootstrap의 `ServerMetrics` JSON을 같은 길(`MetricsShape`)로 읽는다.

## 3. 수신 설정 (S5 → H9)

PostgreSQL이 구성된 server에서만 열린다(`ConfigApis`). 없으면 이 경로들은 `503`이다(있는 것을 없다고 `404`로 말하지 않는다).
값의 검사(키·이름 중복, 상한, 참조)는 device-registry·data-ingest-config가 하고, 여기서는 JSON 모양(`400`, `errors[].pointer`),
응답 모양, 감사 이벤트(`AuditLog`, 로거 `audit`에 한 줄 JSON — 토큰 원문·격리 원본은 넣지 않는다)를 맡는다.

| 부분 | 원천 |
|---|---|
| 리스너 목록·하나 | 저장된 리스너 + 1초 수집의 `ingest.listeners[]`(연 리스너) + 적용 보고의 `listener_errors`. ingest마다 `listening`·`stopped`·`error`·`pending`, 합은 spec `Listener` 규칙 |
| 테스트 로그 | 보낼 곳은 요청으로 받지 않는다: 리스너 포트 + 그 리스너를 연 첫 ingest의 주소(`bind`가 특정 IP면 그것). 본문은 닫힌 객체라 주소·포트를 적으면 `400` |
| 미등록 출발지·장비별 수신·후보 | `IngestTables`: ingest마다 `GET /internal/metrics?include=…`(장비 5초, 미등록·후보 10초, 응답 32 MiB 상한). 메모리에만 |
| 장비별 마지막 수신 날짜 | `DeviceHistory`: 질의 경로(QueryExecutor)로 UTC 하루 범위 `group_by(device_id)`를 오늘부터 31일 거슬러 묻는다(ClickHouse 일 요약). 5분 캐시 |
| 격리 원본 | ingest마다 `GET /internal/quarantine`. 쪽은 ingest 차례로 넘긴다(커서 = ingest 순번 + 그 ingest 커서). 조회마다 감사 |
| 재처리 | ingest마다 `POST /internal/quarantine/reprocess`. `reprocess-not-ready`면 5초마다 10분까지 다시 시킨다 |
| 리비전 상태 | 적용 보고(`POST /internal/config/applied`)와 지표의 `config` 중 늦은 것(`ApplyReports`). `PipelineSnapshot.config`·`databases`도 더한다 |
| 로그 유형 등록(H11) | `LogTypeEndpoints`: log-types·draft·versions·activations·mapping-preview·suggestion·ocsf/classes. 본문 상한 1 MiB, 초안 샘플 20건·64 KiB 넘으면 413. 후보·로그 유형 경로를 부를 때와 5초마다 적용 결과를 반영(settle)한다 |
| S5 ingest 지표 칸(H11) | `MetricsShape`가 모듈별 실패·부분 파싱·출처, 미등록·후보 표의 개수, 격리 사용량을 옮긴다(표의 행은 빼고). ingest 둘이면 개수는 더한다 |

S4까지의 리스너 위임(`ListenerControl`, ingest `POST·DELETE /internal/listeners`)은 지웠다 — spec이 그 경로를 없앴다.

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
| `OpsApiTest` | `PipelineSnapshot`·`LoadgenState`·`Problem`을 명세 원본과 대조. loggen 위임·오류 그대로·닿지 못함. PostgreSQL 없는 server의 수신 설정 경로 `503` |
| `OpsLogTypeApiIT` (`integrationTest`, clips_h9) | 제안 → 미리보기 → 만들기(후보) → 초안 충돌 409 → 적용 422·202 → 적용 보고로 applied → 재처리가 ingest의 `/internal/quarantine/reprocess`로 간다. 샘플 413, 모양 400, 내장 읽기 전용 — spec 원본 스키마와 대조 |
| `OpsConfigApiIT` (`integrationTest`, clips_h9) | 리스너 저장·상태 합치기, 테스트 로그 상한 `400`·다른 곳 지정 불가·`tls`·`http` `422`·실제 UDP 수신, 장비 `400`(IP·CIDR·시간대 위치)·`409`·`422`·토큰 원문이 조회에 없음, 장비 수신 상태·미등록·후보·리비전·장비 유형 — 모두 spec 원본 스키마와 대조 |
| `SnapshotStreamsTest` | SSE 형식, 최신 것만, keep-alive, 연결 수 상한(503)과 자리 반환, 정상 종료, 쓰기가 막힌 클라이언트 끊기 |

실제 HTTP 위의 SSE·종료는 bootstrap `OpsHttpTest`가 본다. `OpenApiSchema`는 app-visibility-search 테스트의 것을 옮겨
`ops-metrics.yaml`용으로 고쳤다(`unevaluatedProperties`, `minimum`·`maximum`, `pattern`, `maxLength`, `minItems`를 더 본다).
