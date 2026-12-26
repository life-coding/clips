# services/server/bootstrap

server 프로세스(`clips-server`)의 조립과 실행 진입점. 작업 문서: [H4](../../../docs/plan/tasks/H4.md).

조립은 이 모듈 한 곳에서 한다 (ADR-0001: 맨 위에서 모두를 조립만 한다).

```
설정(파일 + 환경 변수) → 엔진 생성·등록(엔진별 결과 로그) → QueryExecutor·QueryApi
                      → (PostgreSQL 구성 시) 설정 저장소(ConfigStore: 마이그레이션·리비전·씨앗·LISTEN·내부 포트)
                      → 운영 API(OpsApi: 지표 수집 시작) → HTTP 바인딩 → 기동
```

| 클래스 | 하는 일 |
|---|---|
| `ServerMain` | 진입점. `clips-server [--config <파일>]`. 종료 신호에 정상 종료 |
| `ServerConfig` | 설정 읽기·검증. 비밀값은 환경 변수로만 |
| `EngineAssembly` | 엔진 이름 → `QueryEngine`. 붙일 수 없는 엔진은 이유를 남기고 뺀다 |
| `ServerApplication` | 조립 순서 한 곳. 운영 진입점과 통합 테스트가 같은 길을 쓴다 |
| `QueryServer` | JDK `HttpServer` + 가상 스레드. 기동·정상 종료 |
| `ApiHandler`, `ExchangeSink` | HTTP ↔ `QueryApi`·`OpsApi`(`ApiRequest`·`ResponseSink`·`StreamSink`). 프레임워크 타입은 이 패키지 밖으로 나가지 않는다 |
| `ConfigStore` | 설정 저장소(H9) 조립: `BoundedDataSource` → `IngestConfig.start`(device·data 마이그레이션, 리비전 초기화, 첫 기동 씨앗, LISTEN) → `DatabaseHealth` → `InternalServer` |
| `BoundedDataSource` | PostgreSQL 동시 연결 상한(풀 없이 수만 묶는다. 새 의존성 없음) |
| `InternalServer` | 내부 전용 포트(루프백 고정): `GET /internal/config/snapshot`(long-poll), `POST /internal/config/applied` (ingest-config.yaml), `POST /internal/alerting/firings`, `/internal/forwarding/*`(H32) |
| `AlertingAssembly`, `ForwardingAssembly` | 알람(기본 룰 묶음 alert-rules.json 적재, 상태 평가기 시작)·전송 모듈 조립. 상태 평가기 입력 = 운영 수집기(`OpsApi.healthReading`) + 전송 상태(`Forwarding.healthReading`) |
| `DatabaseHealth` | 10초마다 PostgreSQL `SELECT 1`과 ClickHouse 엔진 `available()`(등록하지 않았으면 `not_configured`). `PipelineSnapshot.databases[]`의 두 행 |
| `ServerMetrics`, `MetricsHandler` | server 자신의 지표 JSON과 `GET /internal/metrics` (루프백만). 운영 API 수집기도 같은 JSON을 HTTP 없이 쓴다 |

운영 API(`/api/v1/ops/*`)의 수집·SSE·위임 로직은 [app-visibility-ops](../app-visibility-ops/README.md)에 있다. 이 모듈은 대상 주소
설정과 HTTP 바인딩만 한다(H6).

---

## 1. 실행

```bash
# 개발 설정(config/server.properties)으로 띄운다. 기본 http://127.0.0.1:8080
services/server/bootstrap/run-dev.sh
# 또는
DATA_STORE_CLICKHOUSE_PASSWORD=... ./gradlew :services:server:bootstrap:run

# 배포용 실행 스크립트(bin/clips-server)와 라이브러리 묶음
./gradlew :services:server:bootstrap:installDist     # build/install/clips-server/

# 최상위 관리자 복구(AC-R13): 새 1회용 비밀번호를 platform.iam.initial_password_file에 쓰고(0600), 잠금을 풀고, 세션을 끊는다.
# 비밀번호는 화면에 찍지 않는다. 감사에 남는다(주체 system, 사유 "로컬 복구"). 서버가 떠 있어도 된다(30초 안에 반영).
build/install/clips-server/bin/clips-server reset-admin-password --config /etc/<패키지>/server.properties

# 설정 백업(OP2, operations.md §4.6). 백업 암호는 표준 입력 첫 줄로만 받는다(명령 인자·환경 변수로 받지 않는다). 장비에서는 clips-backup이 감싼다.
build/install/clips-server/bin/clips-server backup create --out <파일> --config <설정>
# 업그레이드 전 내부 백업(장비 키 DATA_ALERTING_SECRET_KEY에서 유도한 키로 잠근다 — clips-upgrade가 부른다).
build/install/clips-server/bin/clips-server backup internal --out <파일> --config <설정>
# 업그레이드·되돌림 결과를 감사에 남긴다(OP-R8, 주체 system "clips-upgrade", 동작 platform:system:upgrade).
build/install/clips-server/bin/clips-server record-upgrade --from <판> --to <판> --outcome succeeded|rolled_back|failed [--reason <한 줄>] --config <설정>
```

**첫 기동**: PostgreSQL이 있고 최상위 관리자가 없으면 `admin` 계정과 무작위 1회용 비밀번호(20자)를 만들어
`platform.iam.initial_password_file`에 쓴다. 이 비밀번호로 로그인하면 비밀번호 변경만 할 수 있고, 바꾸면 파일을 지운다(access.md §4.3.5).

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
| `platform.http.max-request-bytes` | `1048576` (1 MiB) | 요청 본문 상한. **1 MiB~64 MiB** — 1 MiB 미만은 기동 때 거절한다(data-query.yaml). 테스트만 `withMaxRequestBytesForTesting`로 낮춘다 |
| `platform.http.shutdown-grace` | `10s` | 정상 종료 때 진행 중인 요청을 기다리는 시간 |
| `data.query.engines` | `clickhouse,lucene` | 등록할 엔진(순서 있음, 첫 번째가 기본). `memory`는 대조·개발용(빈 기준 구현)이라 필요할 때 더한다 |
| `data.query.engines.lucene.url` | `http://127.0.0.1:9201` | 원격 Lucene 어댑터 주소 ([store-lucene README](../../store-lucene/README.md) "server 쪽 조립") |
| `data.query.limits.max-rows` / `max-scanned-rows` / `max-bytes` | 100000 / 50000000 / 268435456 | 실행 상한 (`QueryLimits`). 0 이하는 거절(상한을 끌 수 없다) |
| `data.query.limits.timeout` | `60s` | 실행 시간 상한 |
| `data.query.limits.max-filter-depth` / `max-filter-nodes` / `max-dsl-length` | 32 / 1024 / 8192 | 질의 복잡도 상한 |
| `data.store.clickhouse.*` | | [data-store-clickhouse README §1 설정 키](../data-store-clickhouse/README.md). 그 모듈이 검증한다 |
| `data.store.clickhouse.password` | | **환경 변수 `DATA_STORE_CLICKHOUSE_PASSWORD`로만.** 파일에 있으면 기동을 거절한다 |
| `app.visibility.ops.targets` | `ingest=http://127.0.0.1:9101,store-lucene=http://127.0.0.1:9201` | 지표 수집 대상. 쉼표로 가른 `process[/instance]=http://host:port`. 주소를 비우면 `not_configured`(그 구성에서 쓰지 않는다). 빈 값이면 server 자신만. `server`는 적지 않는다(언제나 들어간다). http, 경로·사용자 정보 없는 주소만 받는다 |
| `app.visibility.ops.interval` | `1s` | 수집 주기(100ms~60s). 스냅샷의 `window_seconds` |
| `app.visibility.ops.scrape-timeout` | `800ms` | 한 번의 수집에서 대상을 기다리는 시간. 주기 이하 |
| `app.visibility.ops.stale-after` | `5s` | 대상이 낸 `collected_at`이 이보다 오래되면 `stale` |
| `app.visibility.ops.history` | `300` | 링버퍼에 남기는 스냅샷 수(1초 주기로 5분) |
| `app.visibility.ops.stream.max-clients` | `16` | SSE 동시 연결 상한(1~1024). 넘으면 `503` |
| `app.visibility.ops.stream.write-timeout` | `10s` | SSE 쓰기 하나가 이보다 막히면(읽지 않는 클라이언트) 연결을 끊는다 |
| `app.visibility.ops.loadgen.enabled` | `false` | **개발 전용.** `true`일 때만 `/api/v1/ops/loadgen`을 등록한다(켜면 기동 로그에 경고). 꺼져 있으면 경로가 없다(`404`) — 제품 배포는 끈 채로 둔다(IC-R20). 값은 `true`·`false`만 |
| `app.visibility.ops.loadgen.url` | `http://127.0.0.1:9900` | loggen 제어 API(`--control-addr`). `enabled=true`일 때만 쓴다. 비우면 상태 `unavailable` |
| `app.visibility.ops.loadgen.timeout` | `5s` | loggen 요청 하나의 시간 상한 |
| `platform.db.postgresql.url` | (없음) | 설정 저장소(ADR-0010) JDBC URL(`jdbc:postgresql://…`). **없으면 수신 설정 API(리스너·장비·장비 유형·리비전·후보)가 `503`**이고 내부 포트를 열지 않는다. 있는데 닿지 못하면 기동을 멈춘다 |
| `platform.db.postgresql.user` | | 사용자 |
| `platform.db.postgresql.password` | | **환경 변수 `PLATFORM_DB_POSTGRESQL_PASSWORD`로만.** 파일에 있으면 기동을 거절한다 |
| `platform.db.postgresql.max_connections` | `8` | 동시 연결 상한(2~64). LISTEN 연결 하나와 상태 검사가 여기서 쓴다 |
| `platform.http.internal_port` | `8081` | `/internal/config/*`·`/internal/alerting/*`·`/internal/forwarding/*`를 여는 **루프백 전용** 포트(ingest의 `data.ingest.config.server_url`). 0이면 빈 포트. 모든 경로가 내부 토큰을 요구한다(아래) |
| (환경 변수) `PLATFORM_INTERNAL_TOKEN` | 개발 기본값 | **내부 API 공유 토큰(FX10, common.yaml `internalToken`).** 환경 변수로만 받는다(`platform.internal.*` 키가 파일에 있으면 기동 거절). 내부 포트가 요구하고, server가 ingest(`/internal/quarantine*`)·forwarder(미리 보기·테스트)를 부를 때 보낸다. 없으면 개발 기본값으로 뜨고 경고한다. 32~256자 보이는 ASCII |
| (환경 변수) `PLATFORM_INTERNAL_TOKEN_REQUIRED` | | `true`면 토큰이 없거나 개발 기본값일 때 기동을 거절한다. 설치물의 systemd 단위가 켠다 |
| `device.registry.max_devices` | `10000` | 장비 수 상한(1~10000, spec 상한을 넘지 못한다) |
| `data.ingest.listeners.max` | `32` | 리스너 수 상한(1~32, 모든 ingest 합계 — 스냅샷 `listeners[]` 상한이 32다) |
| `data.ingest.config.seed_file` | (없음) | 첫 기동 씨앗: ingest 설정 파일(`listeners`·`devices`). **DB가 처음일 때 한 번만** 넣는다(IC-D10) |
| `data.ingest.device_status.stale_after` | `300s` | 장비 수신 상태의 "수신 중"과 "끊김" 경계 |
| `data.alerting.secret_key` | (없음 → 임시 키) | 알람 채널 비밀 값(SMTP 비밀번호·Webhook 서명 키) 암호화 키, Base64 32바이트(H30, AL-N9). **환경 변수 `DATA_ALERTING_SECRET_KEY`로만.** 없으면 프로세스 동안만 쓰는 임시 키라 재기동 뒤 비밀 값을 다시 넣어야 한다(시작 경고) |
| `data.forwarding.max_enabled_rules` | `8` | 켜진 전송 규칙 상한(1~64, FW-D4 — 모든 테넌트 합계). 넘으면 만들기·켜기가 `422 data.forwarding.rule-limit`(H32) |
| `data.forwarding.forwarder_url` | `http://127.0.0.1:9401` | forwarder 내부 포트(`http://host:port`). 지표 1초 수집·미리 보기·테스트 전송 중계에 쓴다. 비우면 forwarder를 쓰지 않는 구성 — 미리 보기·테스트 503, 상태 `not_configured`, forwarder 멈춤 알람 없음. 전송 TLS 클라이언트 키는 `data.alerting.secret_key`로 암호화한다(FW-D9) |
| `platform.http.static_dir` | (없음) | 콘솔 정적 파일(web `vite build` 결과) 디렉터리. 주면 `/api`·`/internal` 밖의 `GET`·`HEAD`를 이 파일로 답한다(같은 출처라 CSRF `Origin` 검사를 그대로 지난다, OP1 T9). 인증 필터보다 앞이다 — 로그인 화면 파일이라. 확장자 없는 경로는 `index.html`(화면 주소), `..`·숨김 파일·루트 밖 링크는 404. `index.html`이 없으면 기동을 거절한다. 설치물은 `/opt/clips/current/console` |
| `platform.http.public_url` | (없음) | 콘솔 주소. 알람 통지 본문의 `console_url`(`<주소>/alerts/<id>`). 없으면 `null` — 인증 필터의 CSRF 검사도 이 출처를 받는다 |
| `platform.iam.development_bypass` | `false` | **개발 전용** 인증 우회(작업 P3). 켜면 로그인 없이 모든 경로가 개발용 사용자로 열린다. 루프백이 아닌 `platform.http.host`와 함께 켜면 기동을 거절한다 |
| `platform.iam.initial_password_file` | `./data/initial-admin-password` | 최상위 관리자 1회용 비밀번호 파일(access.md §4.3.5). 첫 기동(최상위 관리자가 없을 때)과 복구 명령이 0600으로 쓰고, 비밀번호를 바꾸면 지운다. 설치는 root 전용 경로로 바꾼다(D-a) |
| `platform.backup.dir` | `./data/backup` | 설정 백업 보관 디렉터리(OP2). `<ID>.cbk`(백업 암호로 잠긴 파일) + `<ID>.json`(목록 칸). 설치물은 `/var/lib/clips/backup`(clips 0700) |
| `platform.backup.keep` | `10` | 장비에 남기는 백업 수(1~100, operations.md §4.6 "최근 N개" — N은 추정 값). 만들기·올리기 뒤 넘으면 오래된 것부터 지운다 |
| `platform.backup.reference_files` | (없음) | 참고 사본으로 넣을 설정 파일(쉼표). 복원하지 않는다(OP-Q7). `/secrets/` 안의 파일은 기동을 거절한다 |
| `platform.system.version_file` · `profile_file` · `journal_file` · `upgrade_result_file` | (없음) | 시스템 정보(`GET /api/v1/system/info`)가 읽는 설치 파일 — 판(`/opt/clips/current/VERSION`)·프로파일·공유 Journal 설정·마지막 업그레이드 결과. 없거나 깨졌으면 그 칸이 `null`이다 |
| `platform.iam.allowed_origins` | (없음) | 상태를 바꾸는 요청(`POST`·`PUT`·`PATCH`·`DELETE`)에 더 받아 줄 `Origin`(쉼표, `scheme://host[:port]`). 요청 `Host`와 같은 출처는 늘 받는다(CSRF, AC-N4) |
| `platform.audit.clickhouse.database` | (저장소 DB) | 감사 본체 `audit_event_v2`가 있는 ClickHouse DB(작업 P4). 영문·숫자·밑줄 64자 |
| `platform.audit.clickhouse.user` · `PLATFORM_AUDIT_CLICKHOUSE_PASSWORD` | (저장소 계정) | 감사 전용 계정. **`audit_event_v2`의 `INSERT`·`SELECT`만** 준다(AC-N9 — 지우기·고치기는 계정 권한이 막는다). 주면 기동 때 `CHECK GRANT`로 확인하고 `ALTER UPDATE/DELETE/COLUMN/TTL`·`TRUNCATE`·`DROP`·`OPTIMIZE` 중 하나라도 있으면 **기동을 멈춘다**. 안 주면 저장소 계정을 쓰고 경고를 남긴다(그 계정은 표를 지울 수 있다) |
| ~~`platform.audit.clickhouse.admin_user`~~ · ~~`PLATFORM_AUDIT_CLICKHOUSE_ADMIN_PASSWORD`~~ | — | **받지 않는다(FX5)** — 있으면 기동을 거절한다. 전용 계정을 쓰는 구성에서는 표 만들기(`schema/ddl/clickhouse/audit/audit_event_v2.sql`)·보관 기간 TTL은 root의 `clips-ctl audit upkeep`(타이머 `clips-audit-upkeep`)이 한다. 전용 계정이 없는 개발 구성에서만 server가 저장소 계정으로 표를 만들고 TTL을 맞춘다 |

기간은 `100ms`·`30s`·`5m`·`1h`·`1d` 꼴이다. `platform.http.*`·`platform.db.*`·`platform.iam.*`·`data.query.*`·`data.ingest.*`·`data.alerting.*`·`data.forwarding.*`·`device.registry.*`·
`app.visibility.ops.*` 밑의 모르는 키와 모르는 접두어는
거절한다(오타가 조용히 기본값이 되지 않게). 설정 요약 로그에는 비밀값과 저장소 접속 정보가 나오지 않는다.

## 3. HTTP

| 경로 | 처리 |
|---|---|
| (모든 경로, 먼저) | **인증·권한 필터**(작업 P3, access.md §4.5.3): 쿠키 `session` → 세션 → 주체(없으면 `401 common.unauthorized`) → 경로 틀 → 판정 분류(빌드 때 계약에서 생성한 표, `platform-authz`) → 권한 집합에 있나(없으면 `403 common.forbidden`). 표에 없는 경로는 거부(AC-N5). 비밀번호를 바꿔야 하면 변경·내 정보·로그아웃 말고 `403 common.password-change-required`. 상태를 바꾸는 요청은 `Origin`(없으면 `Referer`)이 콘솔 출처여야 한다. 인증 없이 열리는 경로는 `POST /api/v1/session` 하나. 본문을 읽기 전에 판정한다. PostgreSQL이 없으면(계정 저장소 없음) 개발 우회를 켜지 않은 한 `/api` 요청은 `503` |
| `/api/v1/session…`·`/api/v1/users…`·`/api/v1/settings/security` | `AccessApi` → `platform-iam`(spec/openapi/access.yaml). 벽걸이 세션 발급(`kiosk-sessions`)은 계약 O12 결정 전이라 `503` |
| `/api/...` 전부 | `QueryApi`에 넘긴다. 엔드포인트·오류 형식은 [app-visibility-search README §1·§3](../app-visibility-search/README.md) |
| `/api/v1/ops/...` 전부 | `OpsApi`에 넘긴다(H6). 엔드포인트·결정은 [app-visibility-ops README](../app-visibility-ops/README.md) |
| `/api/v1/alerts…`·`/api/v1/alert-rules…`·`/api/v1/notification-channels…` | `AlertingApi`에 넘긴다(H30). PostgreSQL이 없으면 503. 로그인한 주체로 부른다(개발 우회면 개발용 사용자). [data-alerting README](../data-alerting/README.md) |
| `POST /internal/alerting/firings` (내부 포트) | realtime 발동 → 알람 저장소(H30). 설정 저장소 내부 포트(루프백)에 함께 연다 |
| `GET /internal/forwarding/snapshot`, `POST /internal/forwarding/applied` (내부 포트) | forwarder의 전송 설정 스냅샷 long-poll·적용 보고(H32, forwarding.yaml). 같은 내부 포트(루프백)에 연다 |
| `/api/v1/forwarding/*` | 전송 규칙·미리 보기·테스트 전송·상태(H32). 로그인한 주체로 부른다 — 바꾸기·테스트는 `change`, 조회는 `view`(계약 x-permission) |
| `GET /internal/metrics` | 프로세스 지표 (`ops-metrics.yaml` `ProcessMetrics`). **루프백에서 온 요청만**. 그 밖은 404 |

- **경로로 엔드포인트를 가르지 않는다.** 모든 경로를 `QueryApi`에 넘기고 모르는 경로는 거기서 404다. 그래서 H3(사전·프리셋)처럼
  `QueryApi`에 엔드포인트가 늘어도 이 모듈은 고치지 않는다. H3이 별도 API 클래스로 오면 `ServerApplication.serve`에서 묶는다.
- **요청 본문 상한**: `Content-Length`가 상한을 넘으면 읽지 않고, 선언 없이(chunked) 오면 상한 + 1바이트까지만 읽는다.
  넘으면 `413 common.payload-too-large`이고 `detail`에 상한을 적는다(common.yaml §7, S4·H7). 넘었을 때 요청 스트림을 **닫지 않는다** —
  JDK `HttpServer`는 닫을 때 남은 본문을 비우느라(최대 64 KiB) 클라이언트를 기다리므로 413을 보내기도 전에 막힌다. 응답 뒤 exchange를
  닫을 때 비우고, 다 비우지 못하면 연결을 닫는다.
  깨진 UTF-8, 퍼센트 인코딩이 깨졌거나 4096자·64개를 넘는 질의 문자열은 400이다.
- **끊긴 스트림 수**: 첫 바이트 뒤 실패로 연결을 끊으면(`ResponseAbortedException`) 서버 쪽 실패만 `StreamAbortCounter`에 센다.
  `/internal/metrics`의 `query.stream_aborted_total`·`by_engine[]`(S4)이다. 클라이언트가 먼저 끊은 것(출력 실패)은 세지 않는다.
- 응답에는 `X-Content-Type-Options: nosniff`를 붙인다(로그 내용이 본문에 그대로 들어 있다).
- `204`·`304`(그리고 1xx)는 본문 길이 `-1`(본문 없음)로 보낸다. 다른 응답은 chunked다. chunked(0)로 304를 보내면 JDK `HttpServer`가
  요청마다 `sendResponseHeaders: rCode = 304: forcing contentLen = -1` 경고를 남긴다(H3 남은 문제, H6에서 고침).
- SSE(`/api/v1/ops/pipeline/stream`)는 이벤트마다 쓰기 버퍼를 비운다(`StreamSink.flush`). 정상 종료 때는 SSE를 먼저 닫는다 —
  SSE는 스스로 끝나지 않으므로, 먼저 닫지 않으면 종료가 언제나 유예(10초)를 꽉 채운다.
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

**목 서버 없이 모든 화면을 쓴다(H6).** 모니터링·수신 설정 화면이 부르는 `/api/v1/ops/*`도 이 server가 낸다. 실제 값을 보려면
수집 대상과 loggen을 함께 띄운다. 안 띄운 프로세스는 화면에 `unreachable`(설정에서 주소를 비우면 `not_configured`)로 나오고
그 값은 "데이터 없음"이다 — 0이 아니다.

```bash
# 터미널 1 — ingest(Go). 지표 127.0.0.1:9101 (services/ingest/go/README.md)
# 터미널 2 — store-lucene. 조회·지표 127.0.0.1:9201 (services/store-lucene/README.md)
# 터미널 3 — loggen 제어 API만 열고 기다린다(콘솔에서 시작). ingest의 UDP 리스너로 보낸다
loggen --control-addr 127.0.0.1:9900 --proto udp --addr 127.0.0.1:5514
# 터미널 4 — server, 터미널 5 — 콘솔(위와 같다)
```

| 화면 | 부르는 것 | server가 하는 일 |
|---|---|---|
| 모니터링 | `GET /api/v1/ops/pipeline`, `/stream`(SSE) | 대상들의 `/internal/metrics`를 1초마다 모아 합친다 |
| 수신 설정 — 목록 | `GET /api/v1/ops/listeners` | ingest 지표의 리스너. 행마다 `process`·`instance` |
| 수신 설정 — 추가·중지 | `POST`·`DELETE /api/v1/ops/listeners` | ingest의 `/internal/listeners`로 넘긴다(S4·H7). ingest가 둘이면 `?instance=go\|java` |
| (개발 전용) 부하 생성 | `GET`·`PUT /api/v1/ops/loadgen` | `app.visibility.ops.loadgen.enabled=true`일 때만 있다(기본 `404`). loggen 제어 API로 넘긴다. loggen이 없으면 상태 `unavailable`. 콘솔은 더 부르지 않는다(J10) — 부하는 loggen 단독 화면(B3)에서 준다 |

부하 생성 경로를 개발 PC에서 켜려면 `config/server.properties`의 `#app.visibility.ops.loadgen.enabled=true` 주석을 풀거나
환경 변수 `APP_VISIBILITY_OPS_LOADGEN_ENABLED=true`로 띄운다. bench·I1 측정(`tools/bench`, `run-bench.sh`)은 이 경로를 쓰지 않는다 —
loggen을 직접 띄우거나 loadgen 라이브러리를 프로세스 안에서 부른다. 그래서 측정에는 켤 필요가 없다.

Vite 개발 서버의 프록시는 SSE를 그대로 흘려보낸다(server가 `Cache-Control: no-cache`를 붙인다).

## 5. 테스트

| 명령 | 무엇 | 외부 의존 |
|---|---|---|
| `./gradlew :services:server:bootstrap:test` | 설정, 엔진 조립·등록 결과, **루프백 HTTP 왕복**(검색·통계·fields·compare, problem 응답, 본문 상한, 큰 결과 스트리밍, 스트리밍 중 실패의 연결 끊기, 정상 종료), `/internal/metrics`를 명세와 대조 | 없음 (루프백만) |
| (위와 같은 명령) `OpsHttpTest` | 운영 API 조립과 루프백 HTTP: `/api/v1/ops/pipeline`, SSE 프레임(`event`·`id`·`data`, `id` = `collected_at` epoch ms), 종료가 열린 SSE에 붙잡히지 않음, 304에 JDK 경고 없음 | 없음 |
| `./gradlew :services:server:bootstrap:integrationTest` | 설정 → 조립 → HTTP → `engine=clickhouse` 검색·통계 왕복 | 공유 ClickHouse, DB `clips_h`만 |
| `./gradlew :services:server:bootstrap:postgresIntegrationTest` | `ConfigStoreIT`: 공개 포트로 리스너 등록 → 내부 포트 long-poll이 깨어남 → 스냅샷, 적용 보고 → 리비전 상태 `in_sync`, 재기동 뒤 유지, 공개 포트에 `/internal/` 없음 | 공유 PostgreSQL, DB `clips_h9`만(`POSTGRES_USER`·`POSTGRES_PASSWORD`) |
| `./gradlew :services:server:bootstrap:postgresIntegrationTest --tests "*BackupRoundTripIT"` | 설정 백업 → 새 장비 복원 왕복(OP2): 장비 A(키 K1)에서 넣은 설정 → HTTP 백업·받기 → 스키마를 지우고 장비 B(키 K2) → 올리기 → 틀린 암호 422 → 미리 보기 → 실행 → 장비 ID·시퀀스·계정 그대로, 채널·전송 비밀 값이 K2로만 풀림, 세션 비움, 리비전 증가, 감사, 파일·로그에 비밀 없음 | 공유 PostgreSQL, DB `clips_op2`만 |
| `./gradlew :services:server:bootstrap:postgresIntegrationTest --tests "*AccessHttpIT"` | 첫 기동 → 1회용 비밀번호 로그인 → 변경 강제 → 계정 추가 → 읽기 관리자 거부 → 로그아웃, 비밀값이 로그에 없음(작업 P3) | 공유 PostgreSQL, DB `clips_p3`만 |
| `./gradlew :services:server:bootstrap:auditIntegrationTest` | 감사 본체(작업 P4·FX5): 계정 추가 → 아웃박스 → ClickHouse `audit_event_v2` → `GET /api/v1/audit-events`(거르기·쪽), CSV(읽기 관리자 403), 무결성 검사 정상 → 칸 고치기 `broken` → 행 지우기 `missing`, 감사 전용 계정의 `ALTER DELETE`·`TRUNCATE`·`DROP` 거부, 넓은 권한 보고 | 공유 ClickHouse·PostgreSQL, DB `clips_p4`만. 전용 계정 `p4_audit_writer`를 만들고 지운다 |

```bash
export CLICKHOUSE_USER=clips_dev          # deploy/compose/.env 의 값
export CLICKHOUSE_PASSWORD=...            # deploy/compose/.env 의 값
./gradlew :services:server:bootstrap:integrationTest
```

통합 테스트는 `clips_h`의 테이블을 지우고 새로 만든 뒤 표본 4행을 넣고, 끝나면 테이블을 지운다.

큰 결과 스트리밍 테스트는 "모으지 않는다"를 이렇게 증명한다: 엔진이 행의 1/3을 넘긴 뒤 **클라이언트가 행을 받을 때까지**
멈춰 있게 한다. 응답을 모으는 구현이면 클라이언트는 아무것도 못 받고 엔진은 시간이 다 가서 테스트가 실패한다.
