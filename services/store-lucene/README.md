# store-lucene (PoC)

Journal을 읽어 Lucene에 저장하고, **원격 QueryEngine 프로토콜**로 조회를 연다. ClickHouse와의 비교용이다
(docs/architecture.md §5.3, 흐름 G, 작업 [G1](../../docs/plan/tasks/G1.md)). PoC 결과에 따라 유지하거나 제거한다.

```
Journal(received) ─▶ ConsumerRunner(C3) ─▶ LuceneStoreWriter ─▶ Lucene 색인 ◀─ LuceneEngine ◀─ QueryServer
                                                                                  ▲ HTTP /internal/query/*
server(data-query) ─ RemoteQueryEngine(name=lucene) ──────────────────────────────┘  (spec/openapi/remote-query.yaml)
```

server는 Lucene 색인을 직접 열지 않는다(query-engine.md §9). server 쪽 어댑터는
`services/server/data-query`의 `dev.clipsplatform.data.query.engine.remote.RemoteQueryEngine`이다.

## 실행

```bash
./gradlew :services:store-lucene:installDist
services/store-lucene/build/install/store-lucene/bin/store-lucene \
  --data.journal.primary_root=/dev/shm/journal \
  --data.journal.spill_root=/var/lib/journal \
  --data.store.lucene.index_dir=/var/lib/store-lucene/index
```

| 키 | 기본값 | 뜻 |
|---|---|---|
| `data.journal.primary_root` | (필수) | Journal primary 루트 |
| `data.journal.spill_root` | 없음 | Journal spill 루트 |
| `data.store.lucene.index_dir` | (필수) | 색인 디렉터리 |
| `data.store.lucene.bind` | `127.0.0.1` | 조회 API 바인딩 주소. **루프백이 아니면 시작 로그에 경고**한다 — 이 API는 테넌트를 요청 본문으로 받아 믿으므로 외부에 열리면 테넌트 위조가 된다(remote-query.yaml "보안") |
| `data.store.lucene.port` | `9201` | 조회 API와 `GET /internal/metrics` 포트 |
| `data.store.lucene.retention` | `P30D` | 보관 기간(`event_time` 기준) |
| `data.store.lucene.refresh_interval` | `PT1S` | 근실시간 새로 고침 주기(검색 가능 지연의 하한) |
| `data.store.lucene.query_threads` | `16` | 조회 요청 처리 스레드 |

### 운영: 힙·mmap·OOM (3,000만 건 규모, G23)

I4 3,000만 건 측정에서 힙(4 GiB)이 거의 찬 채 OOM이 주기 새로 고침을 조용히 멈춰, 새 문서가 35~40분 검색에 보이지 않았다
(재시작 5.7초로 복구). G23부터는 아래처럼 동작한다.

| 상황 | 동작 |
|---|---|
| 새로 고침이 예외·`Error`로 실패 | 남기고(ERROR, 연속·누적 횟수, 마지막 성공 나이) **다음 주기에 다시 한다**. 원인이 사라지면 저절로 회복 |
| 검색기가 뒤처짐(아직 보이지 않는 가장 오래된 문서의 대기 > 주기 × 30, 최소 1분) | 엔진이 `available=false` → server가 `engine-unavailable`(503). 멈춘 결과를 조용히 내지 않는다. 새로 고침이 성공하면 다시 `true` |
| JVM 오류(`OutOfMemoryError` 등 `VirtualMachineError`) — 새로 고침·소비자 스레드 | **프로세스를 끝낸다**(종료 코드 70, 종료 훅 없이). OOM 뒤 `IndexWriter`는 스스로 닫혀 더 쓰지 못하고, 다시 띄우면 마지막 커밋부터 Journal을 다시 받아 잃는 것이 없다 |

| 권장 | 값 | 이유 |
|---|---|---|
| 서비스 관리자 재시작 | systemd `Restart=always` 또는 compose `restart: unless-stopped` | 위의 "끝낸다"가 재시작으로 이어져야 한다 |
| `-XX:+ExitOnOutOfMemoryError` | `JAVA_OPTS`에 | 병합·HTTP 스레드 등 이 코드가 보지 못하는 곳의 OOM도 같은 결정(끝내고 다시 띄움)으로 |
| 힙 | `-Xms`=`-Xmx`, 3,000만 건에서 4 GiB부터(넘으면 6~8 GiB) | 색인 파일은 힙이 아니라 mmap(`FSDirectory.open` → `MMapDirectory`)으로 OS 페이지 캐시에 올라간다. 힙을 크게 잡으면 그만큼 페이지 캐시가 줄어 조회가 느려진다 — 남는 RAM은 페이지 캐시로 둔다 |
| `vm.max_map_count` | 262144 이상 | 세그먼트·파일마다 매핑이 생긴다. 리눅스 기본 65530은 큰 색인에서 모자랄 수 있다(넘으면 `IOException: Map failed`) |
| 열린 파일 수 | `ulimit -n` 65535 이상 | 병합 중 세그먼트 파일이 겹쳐 열린다 |
| 힙을 먹는 것 | 쓰기 버퍼(16 MiB), 조회 중 정렬 키(Q6: limit+1개)·백분위 값(정확 계산, 그룹 수 × 값), 소비자 배치 | 큰 백분위·정렬 질의가 몰리면 힙이 찬다 — 조회 스레드 수(`query_threads`)를 줄이는 것이 먼저다 |

지표(`GET /internal/metrics`, ops-metrics.yaml S18): `io.store_last_refresh_age_seconds`가 주기(1초)보다 계속 크거나
`io.store_refresh_failures_total`이 늘면 검색 결과가 멈춰 있다. `latency.recv_to_searchable_p50/p95_ms`는 검색기가 멈춘 동안
지금 보이지 않는 가장 오래된 문서의 대기보다 작게 내지 않는다(옛 표본이 "1.2초"로 남지 않게).

### server 쪽 조립 (H4가 쓰는 공개 API)

```java
// 패키지 dev.clipsplatform.data.query.engine.remote (services/server/data-query)
RemoteQueryEngine lucene = new RemoteQueryEngine(
        RemoteEngineConfig.of("lucene", URI.create("http://127.0.0.1:9201")));   // 기본값으로 채운 설정
new QueryEngineRegistry(List.of(clickHouseEngine, lucene));
// 종료 때 lucene.close() — HTTP 클라이언트와 마감 감시 스레드를 닫는다
```

| `RemoteEngineConfig` 항목 | 기본값 | 뜻 |
|---|---|---|
| `name` | (필수) | 엔진 이름. 원격이 알리는 이름과 다르면 `available()=false` |
| `baseUri` | (필수) | 저장소 프로세스 주소. v0는 루프백 |
| `connectTimeout` | 2초 | 연결 상한 |
| `timeoutGrace` | 1초 | 어댑터 마감 = `ctx.timeout()` + 이 값 (T.2) |
| `probeTimeout` / `probeInterval` | 2초 / 2초 | `GET /internal/query/engine` 상한·재조회 주기. `available()`은 요청마다 불리므로 결과를 이 주기만큼 캐시한다 |

설정 키 이름(예: `data.query.engines.lucene.url`)은 조립(H4)이 정한다. 원격이 응답하지 않아도 엔진은 등록해 두면
요청 시 `engine-unavailable`(503)로 거절된다 — 시작 순서에 묶이지 않는다.

## 저장 (`LuceneStoreWriter`, 이름 `lucene`)

| 항목 | 정한 것 |
|---|---|
| 필드 매핑 | `FieldCatalog` — field_id → (이름, 타입)을 **스키마 생성물만**으로 만든다(`FieldIds.MODEL_FIELDS`, `Parsers.columnsOf`의 칸과 `raw.<칸>`). 장비 칸은 **질의 이름**(`queryName`)으로 넣는다 — 공통·카테고리·헤더와 겹치는 칸은 `dev.<원래 이름>`(schema/README.md §4, A5). `raw.<원래 이름>`은 그대로. 장비·모듈 이름 분기 없음(ADR-0009) |
| Lucene 필드 이름 | `<타입 접두어>.<이름>` (`s.` string, `c.` country, `p.` ip, `i.` int32·int64, `t.` timestamp, `b.` bool, `d.` double, `sl.`·`il.` 목록) + `lc.<이름>`(부분 일치용 소문자) + `eq.<타입 접두어>.<이름>`(같음용 비교 키, 아래). 이름 하나가 모듈마다 다른 타입이어도 값이 섞이지 않는다 |
| 행 값 | `_src`(저장 필드, 이름·원래 타입·값 묶음)와 `_raw`(원본 바이트) |
| **(stream, offset) — W2** | 문서마다 **`_offset`**(LongPoint + NumericDocValues, 스트림은 `received` 하나), 커밋 사용자 데이터 **`received.next_offset`**(이 커밋까지 지속된 다음 offset) |
| 멱등 | `idempotent=true`. 이미 넣은 offset보다 앞의 레코드는 넣지 않는다(문서마다 삭제-후-추가를 하지 않는다). 강제 종료되면 커밋되지 않은 문서는 사라지고 런너가 커밋 지점부터 다시 준다 |
| `durableNextOffset` | 버퍼형. `write`는 커밋된 위치를, `flush`(Lucene commit)가 올린 위치를 돌려준다. 런너가 이번 실행에서 넘겨준 위치보다 크게 알리지 않는다 |
| `readAfterWrite` | false. 새로 고침(주기 또는 커밋) 뒤에 조회된다 |
| 테넌트 | 문서마다 `_tenant`·`_site`(IntPoint). `tenant_id`는 질의 이름 공간에 두지 않는다 |
| 거절(PARTIAL) | 스키마가 모르는 field_id, 스키마와 다른 값 타입, 한 레코드에 같은 이름 두 번, Lucene 용어 상한(32766바이트) 초과(목록 원소 포함) |
| 보관 | `event_time < now - retention`을 질의로 지운다. 한 번에 끝나므로 `more=false`. `deletedBytes`는 **추정값**(색인 크기 × 지운 비율) |

**목록 필드(`str_list`, `i64_list`):** C4의 `FieldCursor` 목록 접근자로 원소마다 읽어 `sl.<이름>`(문자열 용어)·`il.<이름>`(정수 점)과
`lc.<이름>`(부분 일치)에 넣고, 원소 순서는 `_src`에 그대로 남긴다. 같음·`in`은 "원소 중 하나", 순서 비교는 언제나 거짓, 빈 목록도
값이 있는 것(`exists` 참)이다 — 기준 구현과 같다(`InMemoryParityTest`). 정렬·집계는 미지원(doc values를 두지 않는다).
Journal 전 구간은 `JournalListFieldTest`(C4 Java writer → C3 런너 → 원격 조회)가 본다.

## 조회 (`LuceneEngine` + `QueryServer`)

| §3 | 구현 |
|---|---|
| 3.1·3.2 | 모든 질의에 `_tenant` 정확 일치, `site_ids`가 있으면 `_site` 집합 — `ctx`에서만 온다 |
| 3.3 | `t.<time_range.field>`의 `[from, to)` 범위. 서버는 IR을 다시 읽고 검증한다(`IrReader` + `QueryValidator`) |
| 3.4 | `min(limit, max_rows)`. 실행 상한에 걸리면 `truncated` |
| 3.5 | `scannedRows` = **질의가 방문한 문서 수**(테넌트·시간·필터에 모두 맞은 문서). 넘으면 행을 내보내기 전에 거절(`limit: max_scanned_rows`) |
| 3.6 | 요청마다 검색기에 `QueryTimeout`, 수집 중에도 1024건마다 확인. 서버는 요청 수신 시각부터 잰다(T.1) |
| 3.7 | 정렬 키·문서 번호만 모으고(limit+1개) 행은 한 건씩 읽어 스트림에 쓴다 |
| 3.8 | 목록 필드·타입이 정해지지 않은 이름의 정렬·집계는 `unsupported-capability` |
| 3.9 | `fromRollup`은 언제나 비어 있다(롤업 없음) |

- 커서: 마지막 행의 정렬 값 + 질의 지문(`time_range`·`filter`·`sort`). 마지막 정렬 키는 언제나 `_offset` 오름차순이라 유일하다(§4.6). 테넌트는 커서에 넣지 않는다.
- 스트림: 첫 행이 준비될 때 200을 연다 — 그 전의 거절은 problem 응답(S.2). 1024행마다 버퍼를 비워 연결 끊김을 알아채고 읽기를 멈춘다(S.5).
- 지표(`GET /internal/metrics`, 1초마다 미리 계산): `stages[store_insert]`, `consumers[store]`, `io.store_disk_used_bytes`, `io.store_merges_running`, `io.bytes_per_event`, `io.retention_*`, `latency.recv_to_searchable_p50_ms/_p95_ms`(새로 고침 때 표본), `resources`(JVM). 모르는 값은 `null`.

### 필드별 제약 (`unsupportedFieldUses`, S3 §5.6)

`FieldCatalog.unsupportedFieldUses()`가 필드 표에서 만든다: 타입이 하나로 정해지지 않는 이름(다중 타입 칸)과 목록 칸은
`sort`·`dimension`·`metric` 모두 불가. 지금 스키마로 16개(다중 타입 13 + 목록 3)이고 숫자를 코드에 적지 않는다
(`FieldUseCapabilityTest`가 field-index.json과 대조). 원격 `GET /internal/query/engine`의 `unsupported_field_uses`로 나가고,
data-query 검증기가 실행 **전에** 422로 거절한다. 실행 시점 거절(§5.7)도 그대로 둔다.

필드 표는 `mapped` 장비 칸(정규화 매핑이 공통·카테고리 필드로 옮겨 장비 칸으로 저장하지 않는 칸)을 넣지 않는다 — 넣으면 오지 않는
값의 타입이 섞여 `dev.action`·`protocol` 같은 이름이 다중 타입으로 잘못 보인다. 그 번호로 값이 오면 모르는 field_id로 거절된다.

### capability

| 항목 | 값 |
|---|---|
| filter_ops | 14개 전부 |
| aggregation_kinds | 5개 전부 |
| metric_ops | count, sum, distinct_count, percentile(G21 — 정확 계산만: 값을 모두 들고 선형 보간. 근사 질의도 정확으로 답한다 — spec/ir 3.33 안. 값 32개 = 메모리 항목 하나로 세어 상한을 넘으면 `limit-exceeded`/`max_bytes`) |
| having (S13) | `group_by` 표를 만든 뒤 정렬·limit 앞에서 거른다(별도 capability 없음, query-engine.md §5.11) |
| sources | records만(attacks·entities, attacks 시계열은 4.14로 거절) |
| intervals | 기준 구현과 같은 14개 |
| exact_distinct_count | **true** (HashSet. 메모리 상한을 넘으면 근사로 바꾸지 않고 `limit-exceeded`/`max_bytes`) |
| case_sensitive_match | true |
| reports_scanned_rows | true (뜻은 위 3.5) |
| has_rollups | false |
| stores_raw / cursor_paging | true / true |

### Q1~Q12 (Lucene)

`InMemoryParityTest`가 `spec/ir/examples/` 16개를 기준 구현과 **직접·원격 두 경로로** 대조한다.

| ID | Lucene | 비고 |
|---|---|---|
| Q1 | ✅ | 커서 이어 읽기 포함 |
| Q2 | ✅ | |
| Q3 | ✅ | IP는 17바이트 키(주소군 + 주소). IPv4와 IPv4-mapped IPv6는 다르다 |
| Q4 | ✅ | `contains`는 용어 사전 전체를 훑는다(와일드카드 `*x*`) — `warnings`에 적는다(§5.2) |
| Q5 | ✅ | |
| Q6 | ✅ | 정렬 키만 limit+1개 모으고 행은 스트리밍. 10만 건이면 정렬 키 10만 개가 힙에 있다 |
| Q7·Q9·Q10 | ✅ | |
| Q8 | ✅ | |
| Q11 | ✅ | 부하 측정은 I1 |
| Q12 | ✅ | JOIN 없음(IR 한계) |

**문자열 같음과 collation (H5):** `eq`·`ne`·`in`(목록은 원소마다)은 필드의 `collation`·`normalize`
(field-index.json, schema/README.md §8)를 따른다. 규칙은 data-query의 `StringEquality` 하나를 기준 구현과 **같이** 쓴다.

- **색인 쪽에 비교 키를 둔다.** 문자열·국가·문자열 목록 원소마다 `eq.<타입 접두어>.<이름>`에 `StringEquality.key`
  (정규화 뒤 `ci`면 `Locale.ROOT` 소문자)를 넣고, 질의는 리터럴의 키를 같은 함수로 만들어 용어로 찾는다.
  키가 원래 값과 같은 규칙(`cs`, 정규화 없음 — `session_id`·`attack_id`)이면 키를 넣지 않고 원래 값 필드를 본다.
- **왜 색인 쪽인가:** `upper_ascii` 정규화(저장된 `cn`을 `CN`으로 찾기)는 질의 쪽에서 용어 하나로 표현할 수 없다
  (대소문자 조합을 전부 나열하거나 doc values를 훑어야 한다). 키를 색인하면 `eq`·`in`이 원래 값과 같은 비용(용어 조회)이다.
  대가는 ci·정규화 필드의 문자열마다 용어 하나가 더 붙는 색인 크기다.
- **원래 값은 바꾸지 않는다.** `_src`(반환 값)와 `s.`·`c.`·`sl.`(정렬·집계·범위)는 원래 값 그대로다. 부분 일치는 전처럼 `lc.`를 쓴다.
- **다시 색인해야 한다.** 이 변경 전에 만든 색인에는 `eq.` 필드가 없어 ci·정규화 필드의 같음이 맞지 않는다. 스키마의
  collation이 바뀌어도 마찬가지다(키를 색인 시점의 규칙으로 만들었다). PoC 색인은 다시 만든다.
- 대조: `CollationParityTest`(ci·cs·country 정규화·목록 원소·`dev.*`, 기준 구현과 행 전체 비교).

**순서 비교·집계와 collation (S4·G2, spec/ir §3.15~3.18, §3.1):**

- **순서 비교·`range`(문자열·국가)** 는 같음과 같은 `eq.` 키 필드에 `TermRangeQuery`를 건다. 경계는 리터럴의 키
  (`StringEquality.key`)다. 키 = 원래 값인 규칙(`cs`, 정규화 없음)이면 원래 값 필드(`s.`·`c.`)를 본다. `BytesRef`(UTF-8 바이트)
  순서가 곧 코드 포인트 순서라 기준 구현(`StringEquality.codePointCompare`)과 같다. 다시 색인할 필요는 없다(H5의 `eq.` 키 그대로).
- **집계 차원(`top_n`·`group_by`·`time_series.group_by`)** 은 원래 값 doc values(`s.`·`c.`)를 읽어 비교 키로 접은 뒤 묶는다(`Aggregator`).
  키는 원래 값의 함수라 사후에 접어도 정확하다. 묶은 뒤에 정렬·`limit`을 적용한다.
- **대표값**은 그룹에 속한 값을 정규화한 것 중 코드 포인트 최소다. 범위는 표(`top_n`·`group_by`)는 **행**, `time_series`는 **계열**
  (그 계열의 모든 버킷 행에 같은 값). 차원 정렬·시계열 행 정렬은 대표값의 코드 포인트 순서다.
- **`distinct_count`**(집계·지표)는 서로 다른 비교 키의 수다.
- 대조: `CollationParityTest`(순서 비교·range, 집계 표 7종을 기준 구현과 표 전체 비교 — 기준 구현의 표를 먼저 못 박는다, 보조 평면·
  U+E000~U+FFFF 순서), `InMemoryParityTest`.

## 기준 구현과 일부러 다른 점 · 알려진 한계

| # | 내용 |
|---|---|
| 1 | (해소, S4·G2) 문자열 순서: 기준 구현도 코드 포인트 순서(= UTF-8 바이트 순서)로 바뀌어 Lucene과 같다 |
| 2 | 정렬에서 "값 없음"은 `Long.MIN_VALUE`·`-Infinity`로 둔다. 실제로 그 값을 가진 문서와는 offset 순서로 섞인다 |
| 3 | **같은 이름이 모듈마다 다른 타입**(field-index.json의 `types`가 둘 이상인 이름, 예: `dev.direction`, `duration`): 필터는 모든 타입을 본다. 정렬·차원·지표는 못 하고 `unsupportedFieldUses`로 미리 신고한다(목록 칸 `cwe`·`capec`·`mitre_attack`도 같다, 아래 "필드별 제약"). **원격 스트림(S3):** 어댑터가 `X-Query-Stream-Features: retype`을 보내면 타입이 바뀌는 행 앞에 `types`를 다시 선언해 값을 그대로 보낸다. 헤더가 없으면(옛 어댑터) 0.0처럼 그 값을 빼고 `end.warnings`에 필드 이름과 뺀 행 수를 적는다(R.5) |
| 4 | (해소, H5) AIPS `Aips_Event`의 장비 칸 `device_id`는 이제 질의 이름 `dev.device_id`로 들어가 헤더 `device_id`와 겹치지 않는다 |

## 명령

```bash
./gradlew :services:store-lucene:test
./gradlew :services:store-lucene:build      # SpotBugs 포함
```

## 의존성

| 라이브러리 | 라이선스 | 이유 |
|---|---|---|
| `org.apache.lucene:lucene-core:10.6.0` | Apache-2.0 | 비교 대상 저장소 자체. core만 쓴다(Java 21 바이트코드라 release 21과 맞다) |
| `com.github.spotbugs:spotbugs-annotations:4.10.5` (compileOnly) | LGPL-2.1 | journal:java가 단 애너테이션을 javac가 읽게(-Werror), 의도적 공유에 이유를 적는 데. 런타임에 들어가지 않는다 |

HTTP 서버·클라이언트는 JDK 내장(`com.sun.net.httpserver`, `java.net.http`)이다.
