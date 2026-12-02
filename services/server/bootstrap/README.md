# services/server/bootstrap

server 프로세스(`clips-server`)의 조립과 실행 진입점. 작업 문서: [H4](../../../docs/plan/tasks/H4.md).

조립은 이 모듈 한 곳에서 한다 (ADR-0001: 맨 위에서 모두를 조립만 한다).

```
설정(파일 + 환경 변수) → 엔진 생성·등록(엔진별 결과 로그) → QueryExecutor·QueryApi → HTTP 바인딩 → 기동
```

| 클래스 | 하는 일 |
|---|---|
| `ServerMain` | 진입점. `clips-server [--config <파일>]`. 종료 신호에 정상 종료 |
| `ServerConfig` | 설정 읽기·검증. 비밀값은 환경 변수로만 |
| `EngineAssembly` | 엔진 이름 → `QueryEngine`. 붙일 수 없는 엔진은 이유를 남기고 뺀다 |
| `ServerApplication` | 조립 순서 한 곳. 운영 진입점과 통합 테스트가 같은 길을 쓴다 |
| `QueryServer` | JDK `HttpServer` + 가상 스레드. 기동·정상 종료 |
| `ApiHandler`, `ExchangeSink` | HTTP ↔ `QueryApi`(`ApiRequest`·`ResponseSink`). 프레임워크 타입은 이 패키지 밖으로 나가지 않는다 |
| `MetricsHandler` | `GET /internal/metrics` (루프백만) |

---

## 1. 실행

```bash
# 개발 설정(config/server.properties)으로 띄운다. 기본 http://127.0.0.1:8080
services/server/bootstrap/run-dev.sh
# 또는
DATA_STORE_CLICKHOUSE_PASSWORD=... ./gradlew :services:server:bootstrap:run

# 배포용 실행 스크립트(bin/clips-server)와 라이브러리 묶음
./gradlew :services:server:bootstrap:installDist     # build/install/clips-server/
```

`run-dev.sh`는 `DATA_STORE_CLICKHOUSE_PASSWORD`가 비어 있으면 `deploy/compose/.env`의 `CLICKHOUSE_PASSWORD`를 읽어 넘긴다.

**ClickHouse 테이블은 이 프로세스가 만들지 않는다.** 대상 DB에 `schema/ddl/clickhouse/create.sql`을 먼저 적용한다
(전부 `IF NOT EXISTS`, [data-store-clickhouse README §1](../data-store-clickhouse/README.md)). 테이블이 없으면 검색은
`500 internal-error`(ClickHouse가 질의를 실행하지 못했다)다.

시작 로그에 엔진마다 한 줄이 남는다.

```
정보: 설정: http=127.0.0.1:8080, max-request-bytes=1048576, engines=[clickhouse, lucene], limits=[...]
정보: 엔진 clickhouse: 등록함, 응답함
정보: 엔진 lucene: 등록함, 지금 응답하지 않음(요청은 engine-unavailable로 거절된다. 저장소가 뜨면 그대로 쓰인다)
경고: 엔진 no-such: 등록하지 않음 — 모르는 엔진 이름이다. 붙일 수 있는 엔진: [clickhouse, lucene, memory]
정보: 요청을 받는다: 127.0.0.1:8080, 기본 엔진 clickhouse, 등록 엔진 [clickhouse, lucene]
```

| 엔진 상태 | 처리 |
|---|---|
| 만들 수 없다(설정이 틀렸다, 모르는 이름) | **등록하지 않고** 이유를 경고로 남긴다. 요청하면 `503 engine-unavailable`(등록되지 않은 엔진) |
| 만들었지만 지금 응답하지 않는다 | **등록한다.** 요청은 `503 engine-unavailable`, 저장소가 뜨면 그대로 쓰인다 — 시작 순서에 묶이지 않는다 |
| 등록된 엔진이 하나도 없다 | 기동하지 않는다 |

기본 엔진은 `data.query.engines`의 **첫 번째**다. 그 엔진이 등록되지 못하면 남은 것 중 첫 번째가 기본이 된다
(시작 로그의 마지막 줄에 나온다).

## 2. 설정

파일은 `java.util.Properties` 형식(UTF-8)이다. 우선순위는 **환경 변수 > 파일 > 기본값**이다.
환경 변수 이름은 키를 대문자로 바꾸고 `.`·`-`를 `_`로 바꾼 것이다(`platform.http.port` → `PLATFORM_HTTP_PORT`).
덮어쓸 수 있는 키는 아래 표의 키, 파일에 있는 키, 비밀값 키다.

| 키 | 기본값 | 뜻 |
|---|---|---|
| `platform.http.host` | `127.0.0.1` | 바인딩 주소. **v0에는 인증이 없다.** 루프백이 아니면 시작 경고를 남긴다 |
| `platform.http.port` | `8080` | 포트. 0이면 빈 포트 |
| `platform.http.max-request-bytes` | `1048576` (1 MiB) | 요청 본문 상한. 1 KiB~64 MiB |
| `platform.http.shutdown-grace` | `10s` | 정상 종료 때 진행 중인 요청을 기다리는 시간 |
| `data.query.engines` | `clickhouse,lucene` | 등록할 엔진(순서 있음, 첫 번째가 기본). `memory`는 대조·개발용(빈 기준 구현)이라 필요할 때 더한다 |
| `data.query.engines.lucene.url` | `http://127.0.0.1:9201` | 원격 Lucene 어댑터 주소 ([store-lucene README](../../store-lucene/README.md) "server 쪽 조립") |
| `data.query.limits.max-rows` / `max-scanned-rows` / `max-bytes` | 100000 / 50000000 / 268435456 | 실행 상한 (`QueryLimits`). 0 이하는 거절(상한을 끌 수 없다) |
| `data.query.limits.timeout` | `60s` | 실행 시간 상한 |
| `data.query.limits.max-filter-depth` / `max-filter-nodes` / `max-dsl-length` | 32 / 1024 / 8192 | 질의 복잡도 상한 |
| `data.store.clickhouse.*` | | [data-store-clickhouse README §1 설정 키](../data-store-clickhouse/README.md). 그 모듈이 검증한다 |
| `data.store.clickhouse.password` | | **환경 변수 `DATA_STORE_CLICKHOUSE_PASSWORD`로만.** 파일에 있으면 기동을 거절한다 |

기간은 `100ms`·`30s`·`5m`·`1h`·`1d` 꼴이다. `platform.http.*`·`data.query.*` 밑의 모르는 키와 모르는 접두어는
거절한다(오타가 조용히 기본값이 되지 않게). 설정 요약 로그에는 비밀값과 저장소 접속 정보가 나오지 않는다.

## 3. HTTP

| 경로 | 처리 |
|---|---|
| `/api/...` 전부 | `QueryApi`에 넘긴다. 엔드포인트·오류 형식은 [app-visibility-search README §1·§3](../app-visibility-search/README.md) |
| `GET /internal/metrics` | 프로세스 지표 (`ops-metrics.yaml` `ProcessMetrics`). **루프백에서 온 요청만**. 그 밖은 404 |

- **경로로 엔드포인트를 가르지 않는다.** 모든 경로를 `QueryApi`에 넘기고 모르는 경로는 거기서 404다. 그래서 H3(사전·프리셋)처럼
  `QueryApi`에 엔드포인트가 늘어도 이 모듈은 고치지 않는다. H3이 별도 API 클래스로 오면 `ServerApplication.serve`에서 묶는다.
- **요청 본문 상한**: `Content-Length`가 상한을 넘으면 읽지 않고, 선언 없이(chunked) 오면 상한 + 1바이트까지만 읽는다.
  넘으면 `400 common.bad-request`다 — 질의 API 쪽 문제 유형 등록부에 413이 없다(남은 문제 §5).
  깨진 UTF-8, 퍼센트 인코딩이 깨졌거나 4096자·64개를 넘는 질의 문자열도 400이다.
- 응답에는 `X-Content-Type-Options: nosniff`를 붙인다(로그 내용이 본문에 그대로 들어 있다).
- 요청 처리는 요청마다 가상 스레드 하나다. 엔진 응답을 기다리며 블록해도 플랫폼 스레드를 잡지 않는다.

### 3.1 스트리밍과 스트리밍 중 실패 (H4 결정 2)

검색 응답은 **chunked로 흘려보내고 행을 모으지 않는다.** `QueryApi.handle(ApiRequest, ResponseSink)`가 첫 행을 쓰기
직전에 상태 200과 헤더를 확정하고, 그 뒤 행은 엔진이 넘기는 대로 쓰기 버퍼(16K자)를 거쳐 나간다. 서버에 머무는 양은
그 버퍼뿐이다. 통계·비교·필드 목록은 상한 안의 표 하나라 다 만든 뒤 보낸다(이것도 chunked다).

| 실패 시점 | 클라이언트가 받는 것 |
|---|---|
| 첫 행을 쓰기 전(요청 검증, 엔진 선택, 엔진이 행을 내기 전 실패) | RFC 9457 오류 본문 (`application/problem+json`) |
| 첫 행을 쓴 뒤(엔진이 도중에 실패, 시간 초과) | 상태 200과 행 일부를 받은 뒤 **연결이 끊긴다**. chunked의 마지막 조각이 오지 않으므로 클라이언트는 전송 오류를 본다 |

**왜 끊는가:** 200과 헤더는 이미 나갔으므로 오류 본문으로 바꿀 수 없다. 이때 응답을 정상 종료하면 클라이언트는 잘린 JSON을
완결된 응답으로 받는다(파싱 오류가 나거나, 더 나쁘게는 앞부분만 보고 결과가 그것뿐이라고 믿는다). 연결을 끊으면 HTTP
수준에서 "응답이 완결되지 않았다"가 분명해진다. 서버 로그에는 `request_id`와 문제 유형만 남긴다.

구현: `ApiHandler`가 `ResponseAbortedException`을 받으면 마지막 조각을 보내지 않고 예외를 `HttpServer`로 올린다.
`HttpServer`는 핸들러 예외에 연결을 닫는다. 이때 `HttpServer`의 진행 중 교환 수가 줄지 않으므로(JDK `ServerImpl`)
정상 종료는 `HttpServer.stop`의 기다림 대신 요청 처리 executor로 기다린다(`QueryServer.close` 주석).

### 3.2 정상 종료

종료 신호(SIGTERM, Ctrl+C)를 받으면: 새 요청을 받지 않고(연결을 닫는다) → 진행 중인 요청을 `shutdown-grace`까지
기다리고 → 리스너를 닫고 → 끝나지 않은 처리는 인터럽트하고 → 엔진 자원(원격 Lucene 클라이언트)을 닫는다.

## 4. web 콘솔을 이 server에 붙이기

web 코드는 고치지 않는다. 콘솔의 개발 서버가 `/api`를 넘길 곳만 바꾼다([web/README.md §6](../../../web/README.md)).

```bash
# 터미널 1 — server (기본 127.0.0.1:8080)
services/server/bootstrap/run-dev.sh

# 터미널 2 — 콘솔 개발 서버. /api를 목 서버(8787) 대신 server로 넘긴다
cd web && VITE_PROXY_TARGET=http://127.0.0.1:8080 pnpm dev
# 또는 web/apps/poc-console/.env.local 에 VITE_PROXY_TARGET=http://127.0.0.1:8080
```

브라우저는 같은 오리진(5173)으로 부르고 Vite 프록시가 넘기므로 CORS 설정이 필요 없다. server는 CORS 헤더를 내지 않는다.

**지금 이 server에 없는 것:** 콘솔의 모니터링·수신 설정 화면이 부르는 `/api/v1/ops/*`(pipeline, stream, listeners, loadgen)는
이 server에 아직 없다. 그 화면은 404를 받는다. 검색·통계 화면은 붙는다. 섞어 쓰려면 지금은 목 서버를 따로 띄워야 한다.

## 5. 테스트

| 명령 | 무엇 | 외부 의존 |
|---|---|---|
| `./gradlew :services:server:bootstrap:test` | 설정, 엔진 조립·등록 결과, **루프백 HTTP 왕복**(검색·통계·fields·compare, problem 응답, 본문 상한, 큰 결과 스트리밍, 스트리밍 중 실패의 연결 끊기, 정상 종료), `/internal/metrics`를 명세와 대조 | 없음 (루프백만) |
| `./gradlew :services:server:bootstrap:integrationTest` | 설정 → 조립 → HTTP → `engine=clickhouse` 검색·통계 왕복 | 공유 ClickHouse, DB `clips_h`만 |

```bash
export CLICKHOUSE_USER=clips_dev          # deploy/compose/.env 의 값
export CLICKHOUSE_PASSWORD=...            # deploy/compose/.env 의 값
./gradlew :services:server:bootstrap:integrationTest
```

통합 테스트는 `clips_h`의 테이블을 지우고 새로 만든 뒤 표본 4행을 넣고, 끝나면 테이블을 지운다.

큰 결과 스트리밍 테스트는 "모으지 않는다"를 이렇게 증명한다: 엔진이 행의 1/3을 넘긴 뒤 **클라이언트가 행을 받을 때까지**
멈춰 있게 한다. 응답을 모으는 구현이면 클라이언트는 아무것도 못 받고 엔진은 시간이 다 가서 테스트가 실패한다.
