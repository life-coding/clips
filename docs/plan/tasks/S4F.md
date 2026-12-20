# S4F: S4(#78) 계약의 구현 반영 — 흐름별 후속

- 상태: 완료(F10 PR 검토 대기)
- 선행: S4(#78)
- 기준: `spec/ir/README.md` §3.1(순서 비교·집계 collation, 묶음 표기 = 그룹 안 원래 철자 중 문자 코드 최소), `common.yaml`(413 `common.payload-too-large`), `ops-metrics.yaml`(`query.stream_aborted_total`, `process`·`instance` 칸, `/internal/listeners`, 리스너 단건 503)

흐름마다 작은 PR 하나. 각 PR은 자기 담당 디렉터리만 고친다.

| ID | 흐름 | 담당 | 할 일 | 완료 기준 |
|---|---|---|---|---|
| **H7** | H | `services/server/data-query`, `app-visibility-search`, `app-visibility-ops`, `bootstrap` | ① InMemory 순서 비교·`range`와 집계(`top_n`·`group_by`·`distinct_count`)가 collation을 따름 + 묶음 표기 규칙 ② 요청 본문 상한 초과 413(끝까지 읽지 않음) ③ `query.stream_aborted_total` 지표(엔진별) ④ 운영 API 리스너 POST·DELETE를 ingest `/internal/listeners`로 위임, `instance` 인자, 스냅샷 행에 `process`·`instance` 채움 | `./gradlew build`, 경우별 테스트, OpenAPI 대조 |
| **F10** | F | `services/server/data-store-clickhouse` | 순서 비교·집계 collation(ClickHouse 식으로; 인덱스 영향 결과 절에), 묶음 표기 규칙. InMemory 대조 | `./gradlew build`, `clips_f` 통합 테스트 |
| **G2** | G | `services/store-lucene` | 순서 비교·집계 collation, 묶음 표기. InMemory 대조 | `./gradlew build` |
| **D2** | D | `services/ingest/go` | `/internal/listeners`(GET·POST·GET/{id}·DELETE): 실제로 연 뒤 성공, 409·422(`data.ingest.listener-rejected`), 상한. 지표에 `instance: go`, 기본 지표 포트 9101 | `go build/test/vet`, 루프백 테스트 |
| **E2** | E | `services/ingest/java` | D2와 같은 것, `instance: java`, **기본 지표 포트 9102**. E1 통합 테스트 힙 1g 설정(C6 이후 불필요) 정리 | `./gradlew build` |

순서: H7은 InMemory(기준 엔진)를 바꾸므로 **F10·G2보다 먼저 병합**하거나 같은 시점에 맞춘다(H5 때처럼 대조 테스트가 모듈을 가로질러 묶여 있다 — G2는 store-lucene 대조 테스트 때문에 H7과 함께 병합해야 할 수 있다). D2·E2는 독립.

## 결과 (작업자가 작성)

### H7 (server)

- **한 일**
  - ① InMemory(기준 엔진, spec/ir §3.13~3.19): 순서 비교·`range`를 비교 키(`StringEquality.key`) + **코드 포인트 순서**로
    (`StringEquality.compare`·`codePointCompare`, `String.compareTo` 금지). 집계 차원(`top_n`·`group_by`·`time_series.group_by`)을 키로
    묶고 묶은 뒤 정렬·`limit`, 대표값 = 정규화 값의 코드 포인트 최소(`normalized`) — 범위는 표(`top_n`·`group_by`)는 행,
    `time_series`는 **계열**(모든 버킷에 같은 철자, lead 결정 → spec PR #88). 차원 정렬은 대표값 순서. `distinct_count`(집계·지표)는
    키 수. 검색 `sort`는 원래 값의 코드 포인트 순서. data-query README §5.1 갱신.
  - G2(store-lucene)를 이 PR에 함께 넣었다(lead 결정, 아래 G2 결과).
  - ② 본문 상한 초과는 `413 common.payload-too-large`, `detail`에 상한(바이트). `Content-Length`가 크면 읽기 전, chunked는 상한 + 1바이트에서.
    넘었을 때 요청 스트림을 닫지 않는다 — JDK `HttpServer`가 닫을 때 남은 본문을 비우느라 클라이언트를 기다려 413이 나가지 않았다(테스트가 잡음).
    `JsonRequests`의 두 번째 선도 413.
  - ③ `query.stream_aborted_total`·`by_engine[].stream_aborted_total`: 바인딩(`ApiHandler`)이 연결을 끊을 때 **서버 쪽 실패만** 센다
    (`StreamAbortCounter`). 출력이 한 번이라도 실패했으면(클라이언트가 끊었다) 엔진이 그 실패를 `QueryException`으로 감싸 올려도 세지 않는다.
    server `/internal/metrics`의 `query` 묶음(등록 엔진마다 0부터) → `PipelineSnapshot.query`. 재지 않는 `qps`·분위수·`rejected_total`은 생략.
  - ④ `POST`·`DELETE /api/v1/ops/listeners`를 ingest `/internal/listeners`로 위임(`ListenerControl`): 본문·`X-Request-Id` 그대로, 201(+`process`·
    `instance` 채움, `Location`)·204, ingest의 400·409·413·422 그대로, 404·405·연결 실패·시간 상한(10초) → 503, 5xx·해석 못 하는 201 → 500.
    `instance` 인자로 대상 선택(설정 이름, 없으면 ingest가 지표에 적은 값), 생략·모르는 이름은 400. 규칙 밖 id는 넘기지 않고 400.
    GET `/{id}`도 `instance` 규칙(같은 id가 둘이면 400). 스냅샷 행(`ingest.listeners`·`stages`·`journal.streams`·`consumers`)과 리스너 목록에
    `process`·`instance`를 채운다(규칙 4, 합산하지 않음).
  - 선행 긴급: `PipelineCollectorTest` flaky 수정 #84(병합됨) — 요청 timeout과 기다림 상한이 같은 길이라 순서에 따라 "연결하지 못했다"로 분류되던 경쟁.
- **검증**: `./gradlew build` 전체 통과(G2 포함, store-lucene `InMemoryParityTest`·`CollationParityTest` 초록).
  경우별 테스트: `CollationTest` +10(계열 단위 대표값 포함, ci·cs·country 순서 비교, `v>=x AND v<=x` = `eq`,
  U+E000~U+FFFF 대 보조 평면, 검색 정렬, top_n·group_by·time_series 묶기·대표값·limit, distinct_count), `HttpRoundTripTest`(413 + detail, 1 GB
  `Content-Length` 선언만 보내고 본문 없이 413, chunked 상한 초과·끝 조각 없이 413, 끊긴 스트림 지표 1), `MetricsTest`(`QueryMetrics`·
  `QueryEngineMetrics` 명세 대조), `StreamingApiTest`(서버 실패만 셈, 클라이언트 끊김 2경로 0), `ListenerDelegationTest` 7개(가짜 ingest
  루프백), `PipelineCollectorTest`(행 `process`·`instance`, `query` 옮김), `OpenApiContractTest`(413 Problem).
- **남은 문제·결정 필요**
  - (해결) store-lucene 대조 실패 3건은 G2를 함께 넣어 해소. 대표값 범위는 lead 결정(표=행, 시계열=계열)으로 정했고 spec PR #88에 적었다.
    group_by 다차원에서 같은 키가 행마다 다른 철자일 수 있는 것은 그 결정대로다(행마다 그룹이 다르다).
  - (해결, lead 결정) `platform.http.max-request-bytes`는 1 MiB 미만이면 기동 때 거절한다. 테스트만 패키지 전용
    `ServerConfig.withMaxRequestBytesForTesting`으로 낮춘다. 위임 시간 상한은 설정 `app.visibility.ops.listeners.timeout`(기본 10초).
  - 리스너 목록(GET)은 지금도 지표에서 만든다. 추가·중지 결과는 다음 수집(≤1초)부터 보인다(ops README에 적음). 지표에 없는
    `device_type`·`format_version`은 목록에 없다.
  - ops 쪽 `/api/v1/ops/listeners` POST의 64 KiB 상한은 ingest가 판단한다(server는 1 MiB까지 받아 넘기고 ingest의 413을 그대로 준다).

### G2 (store-lucene) — H7 PR(#87)에 함께 (lead 결정)

- **한 일**
  - 순서 비교·`range`(문자열·국가): H5의 `eq.` 키 필드에 `TermRangeQuery`, 경계는 리터럴의 `StringEquality.key`. 키 = 원래 값 규칙(`cs`,
    정규화 없음)이면 원래 값 필드. `BytesRef` 순서 = 코드 포인트 순서라 기준 구현과 같다. 다시 색인할 필요 없음(`FilterTranslator`).
  - 집계(`Aggregator`): 원래 값 doc values를 읽어 비교 키로 접어 묶음(`TextKey`), 대표값 = 정규화 값의 코드 포인트 최소(표는 행,
    `time_series`는 계열), `distinct_count`(집계·지표)는 키 수, 표 정렬은 `codePointCompare`. 규칙은 data-query `StringEquality`를 같이 쓴다.
  - README "순서 비교·집계와 collation", 알려진 한계 1(UTF-16 순서) 해소.
- **검증**: `./gradlew :services:store-lucene:build` 통과. `InMemoryParityTest` 3건(group_by `user`, `lt action`, q11) 초록.
  `CollationParityTest` +2: 순서 비교·range 11경우(ci·cs·country·`dev.*`, `v>=x AND v<=x`=`eq`), 집계 표 7종(top_n limit 1, group_by
  ci·country+distinct·cs, distinct_count, time_series 계열 대표·limit)을 기준 구현과 표 전체 비교(기준 표를 먼저 못 박음), 코드 포인트 순서
  (U+E000 대 U+FF21·U+1F600의 range·정렬).
- **남은 문제**: 집계 차원 값을 문서마다 키로 접는다(문자열 하나 더 만든다). PoC 규모에서는 문제없고, 필요하면 ordinal 단위로 먼저 모은 뒤
  ordinal마다 한 번만 접는 방식으로 바꾼다(spec §3.1이 제안한 방식).

### F10 (store-clickhouse)

- **한 일** (`services/server/data-store-clickhouse`만)
  - 순서 비교·`range`(§3.15): 문자열·country는 저장된 비교 키(`ifNull(<필드>__key, <필드>)`, 장비 칸은 `dev_str_key`)와 같은 함수로
    접은 리터럴을 ClickHouse String 비교(바이트 = 코드 포인트 순서)로 비교한다. `cs` 식별자는 값 그대로.
  - 집계(§3.16~3.18): 원천이 차원마다 묶음 키 `g_i`와 표기 값 `d_i`를 내고 `GROUP BY g_i`, 행 값은 `min(d_i)`(정규화 필드는
    정규화된 값 중 최소). `distinct_count`의 입력은 비교 키. 롤업도 `<차원>__key`로 다시 묶어 합친다. 결과 행의 Java 쪽 정렬은 코드 포인트 순서.
  - 검색 정렬(§3.19)은 바꾸지 않았다(원래 값, 커서도).
  - spec 영향 표의 `lowerUTF8(col)` 대신 F9 후속 2의 저장된 키(Java `StringEquality`)를 써서 ASCII 밖 글자도 기준 구현과 같다(I10이 생기지 않음).
- **계열 대표값(S4 명확화)**: `group_by`·`top_n`은 행 단위 `min`, `time_series`의 `group_by` 계열은 계열 단위로 하나 —
  1단계 `GROUP BY 버킷, 계열 키`로 `r_i = min(d_i)`, 2단계 `min(r_i) OVER (PARTITION BY 계열 키)`. 윈도는 이미 묶인 결과 행(버킷 × 계열,
  상한 `maxRows`) 위에서만 돌아 원천을 다시 훑지 않는다(2단계 질의 + JOIN은 원본 경로에서 스캔이 두 배라 고르지 않았다).
  추가 비용은 결과 행 수에 비례하는 정렬 한 번. 테스트: 계열 allow가 날마다 `allow`·`ALLOW`로 와도 두 버킷 모두 `ALLOW`(롤업 경로·
  원본 경로 모두, 기준 구현과 같다).
- **인덱스·롤업 영향** — 모듈 README "순서 비교·집계의 collation". 요약: `ci` 문자열·country에는 원래 순서·같음용 skip 인덱스가 없어 잃는 것이 없다.
  롤업은 원래 값으로 묶여 있어 질의 때 키로 다시 묶는다(정확, 행 수 영향 없음). 롤업의 `distinct_*` 상태는 원래 값 기준이라
  비교 키가 있는 문자열 필드의 고유값 개수는 롤업에서 답하지 않는다(지금은 IP뿐이라 해당 없음).
- **검증**: `./gradlew :services:server:data-store-clickhouse:build` 통과(SQL 골든 추가: 순서 비교가 키를 쓴다, `cs`는 값). `clips_f` 통합 테스트에
  S4 경우를 더했다(`CollationParityTest`: 순서 비교·range 6가지 — Kelvin 기호·대문자·country 정규화 포함, 집계 4가지 — 묶음·대표값 `ALLOW`/`Allow`·
  `distinct_count`, 롤업 경로 3가지, 시계열 계열 대표값 1가지 — 롤업 경로·원본 경로). H7(#87) 병합 뒤 develop 위에서 **`clips_f` 통합 테스트
  44개 전부 통과**(spec 예제 16개 대조 포함 — q11은 H7 전에는 `Deny`·`deny`가 갈려 달랐다). CI 7개 통과.
  2026-12-02 재확인(develop `4193b67` = #87·#88 포함): 모듈 build 통과, `clips_f` integrationTest 44/44(Ddl 3·RoundTrip 31·Collation 6·Journal 1·Runner 3),
  `./gradlew build` 전체 통과. 앞선 4건 실패는 기준 InMemory가 H7 전이라 생긴 차이였고 F10 코드 변경 없이 해소됐다.

### E2 (ingest-java)

- **한 일**
  - `/internal/listeners`(GET·POST·GET/{id}·DELETE) — `app/Listeners`(여닫기, 잠금 하나로 한 번에 하나씩), `app/ListenerApi`(HTTP).
    설정 파일 리스너와 API 리스너를 같은 표로 다룬다. 바인드가 끝난 뒤 `201`·`Location`, 실패는 흔적 없음, DELETE 멱등(이미 읽은
    메시지는 파이프라인에 넘긴 뒤 204), 닫은 리스너는 `/internal/metrics`에서도 빠진다.
  - 응답 규칙(lead가 정한 D2 공통 규칙 + spec #80): 400(모양·모르는 칸·`enabled: false`, `device_type`이 null·pattern 밖,
    `format_version` 32자 초과), 413(64 KiB, `Content-Length`로 먼저, 아니면 상한 + 1바이트에서
    멈춤), 409 `data.ops.listener-port-in-use`(같은 protocol·port — bind가 달라도, OS 주소 사용 중), 422 `data.ingest.listener-rejected`
    (1024 미만, IP 리터럴이 아닌 bind·이 호스트에 없는 주소, `tls`, `tls_profile`, `device_type` 없음·모름·없는 `format_version`,
    `recv_buffer_bytes` > 1 GiB, 상한 `data.ingest.listeners.max` 기본 32 — 설정 + API 합산, 설정 파일이 넘으면 기동 오류).
    `detail`에 받은 값을 되돌려 쓰지 않는다. `X-Request-Id`는 검증 후 되돌려 주고 로그에 남긴다.
  - 지표 주소가 루프백일 때만 리스너 API를 연다(아니면 404, 지표는 그대로). 지표 서버를 가상 스레드 executor로 바꿔 HTTP 리스너 DELETE가
    진행 중 요청을 기다리는 동안에도 지표 pull이 막히지 않게 했다.
  - `/internal/metrics`에 `instance: "java"`. `data.ingest.metrics_addr` 기본값 `127.0.0.1:9102`(ingest.example.json도).
  - 리스너 카운터 JSON을 `ListenerCounters.render` 한 곳에서 쓴다(`/internal/metrics`와 `Listener.counters`가 같은 모양).
  - `integrationTest`의 `maxHeapSize = "1g"`와 그 주석 삭제(C6 커서 모드 이후 불필요).
- **검증**: `./gradlew build` 통과. `ListenerApiTest` 8개(루프백): 목록 → UDP 추가 → 수신 → GET/{id} 카운터 → 지표 → DELETE(멱등) → 같은 포트
  다시 열기 → 설정 리스너 닫기 → Journal 1건, TCP·HTTP 추가 후 수신, 409(중복·다른 bind·OS 사용 중), 422 11가지 + 상한, 400 22가지, `format_version: null` 허용 + 413 + 405·404,
  같은 포트 동시 추가 8개 중 201 하나·409 일곱, `instance: java`, 지표 주소 `0.0.0.0`이면 404. `IngestConfigTest`에 9102·상한 검사.
- **남은 문제**
  - `device_type`·`format_version`은 spec #80(병합됨)대로 요청에서 읽고 응답 `Listener`에 담는다(`device_type`은 항상).
  - `integrationTest`(heap 1g 제거 후)는 리눅스 + ClickHouse가 필요해 이 PR에서 돌리지 않았다(README "테스트").
  - D2와 맞춰 볼 세부: 검사 순서(422 값 검사 → 409 중복 → 422 상한), `enabled: false`는 400, id가 설정 파일 리스너 id와 겹치면 409.
- **후속(남은 문제 6 해결)**: `Listeners.add`가 장비 종류 사전·파서 선택(`device_type`·`format_version`)을 값 검사 단계에서 보도록 앞당겨 순서를 D2와 같게 했다(모양 400 → 종료 중 503 → 값 422 → 중복 409 → 상한 422 → 소켓). `ListenerApiTest`에 이미 있는 포트 + `NO_SUCH`·없는 `format_version` → 422, 상한에서 중복 409·모르는 장비 종류 422 확인 추가. `./gradlew build` 통과.

### D2 (ingest-go) — PR 검토 대기

선행 spec 보완 **#80**(병합됨): `ListenerSpec`·`Listener`에 선택 칸 `device_type`·`format_version`을 더했다. 없거나 모르면 `422 data.ingest.listener-rejected`다. 이 칸이 없으면 API로 연 리스너가 쓸 파서를 정할 수 없었다(ADR-0009).

**한 일** (`services/ingest/go`만 고쳤다. `internal/clickhouse/writer.go`는 건드리지 않았다)

| 자리 | 내용 |
|---|---|
| `internal/app/listenapi.go` | `GET·POST /internal/listeners`, `GET·DELETE /internal/listeners/{id}`. 바인드가 끝난 뒤 `201`과 `Location`을 낸다. `X-Request-Id`를 그대로 돌려주고 로그에 남긴다 |
| `internal/app/listeners.go` | 실행 중에 늘고 주는 리스너 집합. 추가·중지·종료를 잠금 하나로 줄 세우고, 목록 조회는 따로 잠가 기다리지 않는다. 열기에 실패하면 아무것도 남기지 않는다. 중지는 Serve 고루틴이 읽은 줄을 넘길 때까지 기다린다(상한 30초) |
| `internal/app/sockerr_*.go` | 바인드 오류 분류. Windows는 Winsock 번호(10048·10049·10013)로 본다. Go의 `syscall.EADDRINUSE`는 Windows에서 맞지 않는다 |
| `internal/metrics` | 리스너 등록·해제를 실행 중에 할 수 있게 했다. `instance: "go"`를 늘 낸다. 리스너가 없을 때 `listeners`는 null이 아니라 `[]`다 |
| `internal/config` | `data.ingest.listeners.max`(기본 32, 범위 1~1024). 설정 파일의 켜진 리스너 수가 상한을 넘으면 기동 오류다. 리스너에 선택 칸 `name`을 더했다 |
| 지표 서버 | `ReadTimeout` 30초와 `MaxHeaderBytes` 64 KiB를 더했다(본문을 받는 경로가 생겨서다) |
| `README.md`(새 파일) | 내부 포트와 관리 API 규칙. **루프백이 아니면 관리 API를 달지 않는다(404)**와 그 이유를 적었다 |

**승인된 결정 반영:** `instance=go`, 기본 지표 포트 9101(이미 그 값이었다).
- 포트 1024 미만은 API에서만 422다. 설정 파일은 막지 않는다(syslog 514).
- `bind`는 IP 리터럴만 받는다. 이 호스트에 없는 주소는 422다.
- 409: 이 프로세스에 같은 protocol·port가 있거나, OS가 "주소 사용 중"을 돌려줄 때다. tcp와 http가 같은 포트를 쓰려 해도 409다.
- 리스너 수 상한 32는 설정 파일 리스너와 API 리스너를 합쳐 센다.
- 관리 API는 루프백에서만 연다.
- 본문이 64 KiB를 넘으면 413이다. `Content-Length`가 있으면 읽기 전에, chunked면 상한 + 1바이트에서 거절한다.
- `tls`와 `tls_profile`은 422다.
- DELETE는 멱등이고, 추가·중지는 순서대로 하나씩 처리한다.

**E2(#81)와 맞춘 규칙** (lead 승인, 두 구현이 같은 요청에 같은 코드를 낸다):
1. `device_type`이 null이거나 문자열이 아니거나 패턴에 맞지 않으면 400이다. 칸이 없거나, 사전에 없거나, 파서를 하나로 못 고르면 422다. `format_version`은 null을 허용하고 32자를 넘으면 400이다. 응답에는 `device_type`을 항상 담는다.
2. 검사 순서는 값(422) → 중복(409) → 상한(422)이다.
3. `enabled: false`로 추가하면 400이다(처음 구현의 422에서 바꿨다).
4. API 리스너 id `<protocol>-<port>`가 설정 파일 리스너 id와 겹치면 409다(처음 구현의 `-2` 접미어를 없앴다).

**검증 (Windows 11, WSL Ubuntu)**

```
$ go build ./journal/go/... ./schema/gen/go/... ./services/ingest/go/... ./spec/verify/... ./tools/...   # 통과
$ go vet   ./journal/go/... ./schema/gen/go/... ./services/ingest/go/... ./spec/verify/... ./tools/...   # 출력 없음
$ go vet -tags integration ./services/ingest/go/...                                                    # 출력 없음
$ go test -count=1 ./services/ingest/go/...        # Windows·WSL 모두 ok (app, clickhouse, config, metrics, parse, pipeline)
$ go test -count=3 -run ListenerAPI ./services/ingest/go/internal/app/   # Windows ok
$ gofmt -l services/ingest/go                      # 출력 없음
```

루프백 테스트(`listenapi_test.go`):
- **수명 주기:** 목록, 추가, 201 직후 연결, 받은 20줄이 Journal에 들어감, 단건 조회, 지표의 `instance: go`와 새 행, 중지 두 번(204, 204), 404, 포트가 닫힘, 같은 요청으로 다시 열림, 설정 파일 리스너 중지.
- **422:** E2와 같은 11종, 리스너 수 상한, 검사 순서 두 건(상한에 닿아도 중복이면 409, 값이 틀리면 중복이어도 422).
- **400:** E2와 같은 22종과 Go에서 더 본 3종(빈 본문, JSON 값 둘, 긴 bind), Content-Type, `format_version: null` 허용.
- **409:** 이 프로세스 안 중복(bind가 달라도), 설정 파일 리스너와 같은 포트, tcp와 http의 같은 포트, 설정 파일 id와 겹침, OS가 잡은 포트. `request_id`를 돌려준다.
- **경로:** 405, 패턴 밖 id는 GET 404·DELETE 204, `/internal/listenersX`는 404.
- **루프백이 아닐 때 404:** 지표 주소를 `0.0.0.0`으로 띄워 확인한다. Windows에서는 방화벽 확인 창 때문에 건너뛰고 WSL에서 통과했다.
- 모든 거절 뒤에 흔적이 남지 않는지 본다.
- **413:** `Content-Length`가 있는 본문과 끝없는 chunked 본문.
- **동시성·상한:** 같은 포트로 동시에 8번 보내면 201 하나와 409 일곱. 상한(설정 파일 + API 합산)에 닿으면 422이고, 하나 닫으면 다시 열린다.
- **루프백 판정:** 루프백 주소만 관리 API를 단다.

**남은 문제·확인 필요**

| # | 내용 |
|---|---|
| 1 | `enabled: false`는 E2와 맞춰 400으로 정했다(lead 승인). 계약 문서에는 아직 적혀 있지 않다. 다음 spec 보완 때 함께 적으면 좋다 |
| 2 | 종료 중 POST는 E2와 맞춰 `503 common.service-unavailable`이다. 순서는 모양(400) 다음, 값 검사(422) 앞이다. 분류하지 못한 소켓 오류도 E2처럼 `500`으로 바꿨다(처음에는 422). **계약의 내부 POST 응답 목록에는 503이 없다** — 다음 spec 보완 때 더할 것 |
| 6 | **E2와 아직 다른 점:** 사전에 없는 `device_type`·파서를 못 고르는 `format_version`을 Java는 소켓을 열 때(`Endpoint` 생성) 알아챈다. 그래서 중복(409)·상한(422) 검사 **뒤**에 422를 낸다. 예: 이미 있는 포트에 `device_type: "NO_SUCH"`를 보내면 Java는 409, Go는 합의된 순서(값 → 중복 → 상한)대로 422다. Java 쪽 수정이 필요하다(E 후속) |
| 3 | 요청 본문의 모르는 칸은 400으로 거절한다. `ListenerSpec`은 조합 때문에 열린 스키마지만, 위임된 본문의 오타를 조용히 버리지 않으려는 것이다. H7이 본문에 `process`·`instance`를 넣지 않아야 한다 |
| 4 | 경쟁 탐지기(`-race`)는 돌리지 못했다. Windows와 WSL 모두 gcc가 없다. 동시성 테스트는 일반 모드로만 통과했다 |
| 5 | `services/ingest/README.md`(공용)는 담당 밖이라 고치지 않았다. 내용은 `services/ingest/go/README.md`에 있다 |
