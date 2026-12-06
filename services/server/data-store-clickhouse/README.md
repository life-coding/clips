# data-store-clickhouse

ClickHouse 저장(`StoreWriter`, 이름 `clickhouse`)과 조회(`QueryEngine`, 이름 `clickhouse`). 작업 문서: [F9](../../../docs/plan/tasks/F9.md).
테이블 정의는 [schema/ddl/clickhouse/README.md](../../../schema/ddl/clickhouse/README.md).

| 패키지 | 내용 |
|---|---|
| `…clickhouse.ddl` | DDL 생성기. 컬럼은 스키마 생성물, 저장 선택은 `storage.properties` |
| `…clickhouse.http` | JDK `HttpClient`로 ClickHouse HTTP 인터페이스에 붙는 얇은 클라이언트, RowBinary 쓰기·읽기 |
| `…clickhouse.writer` | `ClickHouseStoreWriter`, 설정(`ClickHouseStoreSettings`), 지표(`StoreMetrics`) |
| `…clickhouse.query` | `ClickHouseEngine` (IR → 매개변수 SQL) |

## 1. bootstrap이 만드는 방법 (H4)

조립은 bootstrap이 한다. 이 모듈은 생성 지점만 둔다. **data-query는 이 모듈을 모른다**(이 모듈이 data-query의
`QueryEngine`을 구현하므로 거꾸로 의존하면 순환한다).

```java
Map<String, String> props = ...;   // data.store.* 키 (아래 표). 비밀번호는 환경 변수·비밀 저장소에서 넣는다

// 조회: server 프로세스
QueryEngine clickhouse = ClickHouseEngine.create(props);           // name() == "clickhouse"
QueryEngineRegistry registry = new QueryEngineRegistry(List.of(clickhouse, lucene, memory));

// 저장: store 소비자를 돌리는 프로세스(server 또는 ingest-java)
ClickHouseStoreWriter writer = ClickHouseStoreWriter.create(props);
ConsumerRunner runner = new ConsumerRunner(readerConfig, writer, ClickHouseStoreSettings.runnerConfig(props));
// /internal/metrics: writer.metrics(), writer.storageStats(), runner.metrics()를 옮긴다 (§4)
```

테이블은 이 모듈이 만들지 않는다. 배포·시작 스크립트가 `schema/ddl/clickhouse/create.sql`을 대상 DB에 적용한다
(전부 `IF NOT EXISTS`라 시작할 때마다 돌려도 된다). Java에서 하려면 `DdlStatements.split` + `ClickHouseConnection.execute`.

### 설정 키 (W3)

| 키 | 기본값 | 뜻 |
|---|---|---|
| `data.store.clickhouse.url` | `http://127.0.0.1:8123` | HTTP 인터페이스 |
| `data.store.clickhouse.database` | (필수) | DB 이름 |
| `data.store.clickhouse.user` / `.password` | `default` / 빈 값 | 계정. 비밀번호는 로그·`toString`에 나오지 않는다 |
| `data.store.clickhouse.connect-timeout` / `.request-timeout` | 5s / 60s | 연결·요청 상한 |
| `data.store.clickhouse.max-batch-records` | 10000 | 배치 하나의 최대 레코드 |
| `data.store.clickhouse.max-future-skew` | 1d | event_time이 recv_time보다 이만큼 넘게 앞서면 거절 |
| `data.store.clickhouse.retry-after` | 1s | RETRY 때 런너에 알릴 대기 |
| `data.store.runner.max-retries` | 20 | 같은 배치 재시도 상한. 넘으면 런너가 멈춘다 |
| `data.store.runner.retry-backoff-initial` / `-max` | 100ms / 30s | 지수 백오프 (합쳐 약 8분) |
| `data.store.runner.max-batch-wait` / `flush-interval` / `commit-interval` / `retention-interval` | 1s / 1s / 5s / 1m | C3 런너 기본값 |

`data.store.` 밑의 모르는 키는 거절한다(오타가 조용히 기본값이 되지 않게).

## 2. 저장 (`ClickHouseStoreWriter`)

| 항목 | 동작 |
|---|---|
| 넣기 | 배치를 카테고리(모듈의 카테고리)별로 나눠 테이블마다 **sync insert 한 번**(`module_id` 0 = 카테고리 없는 원문은 `log_raw`, F10), RowBinary. 돌아오면 바로 조회된다(`readAfterWrite = true`), `durableNextOffset = batch.nextOffset` |
| 멱등성 | `idempotent = true`. ① 같은 배치 재전송: 결정적 `insert_deduplication_token`(`스트림:테이블:첫 offset:끝 offset:행 수`) + MV까지 중복 제거. ② 재시작: 첫 write에서 그 배치 첫 offset 이후 이미 들어간 offset을 찾아 건너뛴다(`duplicatesSkipped` 지표) |
| 남는 틈 | insert 도중 프로세스가 죽어 원본 파트만 들어가고 MV(롤업)는 못 들어간 경우, 재시작 뒤 원본은 건너뛰므로 그 행은 롤업에서 빠진다(ClickHouse가 원본·MV를 한 트랜잭션으로 묶지 않는다) |
| 거절(PARTIAL) | 표에 없는 0 아닌 모듈(`no_category_table`), 타입 불일치·모르는 필드·같은 필드 두 번, Int32 넘침, IP 길이, event_time이 recv_time 기준 미래 상한 초과 또는 보관 기간보다 오래됨(`event_time_out_of_range`) |
| RETRY | 연결·서버 오류 전부. 재시도 상한은 런너가 지킨다. 실패마다 **경고 로그** 한 줄(원인 이름, HTTP 상태, ClickHouse 오류 코드·이름, 테이블, 행 수, 테이블·배치 첫 offset)과 **원인별 카운터**(`insertErrorsByCause`: `ch_<오류 이름>`·`http_<상태>`·`timeout`·`connect`, 종류 상한 64 + `other`). 서버 메시지 본문은 찍지 않는다 — 넣은 행의 일부가 섞일 수 있다. 자격 증명은 요청 헤더에만 있다 |
| 목록 필드 | `dev_str_list`·`dev_i64_list`에 넣는다. 값은 `FieldCursor`의 크기·인덱스 접근자(C4)로 읽어 목록 객체를 만들지 않는다 |
| 보관 | `applyRetention`: 마지막 날이 보관 기간보다 오래된 일 파티션을 **한 번에 하나** `DROP PARTITION`하고 남았으면 `more`. TTL은 그 뒤의 안전망 |
| 할당 | 레코드마다 객체를 만들지 않는다: 재사용 RowBinary 버퍼, field_id 배열 색인, `CharSequence`를 바로 UTF-8로 |

## 3. 조회 (`ClickHouseEngine`)

- 강제 사항(query-engine.md §3): 모든 UNION 가지에 `tenant_id`·`site_id` 조건, 시간 범위 필수, `min(limit, maxRows)`+1행으로 잘림 판단,
  `max_rows_to_read`로 스캔 상한 거절, `max_execution_time` + 클라이언트 상한 + `KILL QUERY`로 시간 상한 취소, RowBinary 스트림 한 행씩.
- **SQL은 매개변수 바인딩만**: IR 값은 전부 `{pN:Type}` + `param_pN`. 식별자는 스키마 이름만.
- 커서: (정렬 키…, 카테고리, offset) 이어 읽기 + 지문(time_range·filter·sort, MemoryCursor와 같은 재료) 검사.
- 롤업 선택(Q3): event_time 축, 시간 범위가 간격에 맞음, 시계열 간격이 롤업 간격의 배수, 필터·차원이 롤업 차원, 합계는 `sum_*`, 고유값 개수는 근사 허용일 때만 `distinct_*`.
  한 카테고리 롤업(`threat`)은 필터가 그 카테고리로 좁힐 때만. 큰 간격부터. 결과에 `from_rollup`·`rollup_interval`.
- 결과는 `wait_end_of_query=1`로 서버가 끝까지 계산한 뒤 보낸다: 오류가 결과 중간에 섞이지 않고, 요약 헤더의 `read_rows`로 `scannedRows`를 채운다.
- **검색은 페이지로 나눠 묻는다**(`DEFAULT_SEARCH_PAGE_ROWS` = 5000, 상한 9999). 결과가 페이지보다 크면 (정렬 키…, 카테고리, offset)
  이어 읽기 조건으로 다음 페이지를 차례로 묻는다. 아래 "큰 결과의 메모리" 참고.

### 큰 결과의 메모리 (I1 Q6)

`ORDER BY … LIMIT n` 한 번으로 물으면 정렬이 끝나야 첫 행이 나오므로 ClickHouse가 n행의 **모든 컬럼**(원문 `raw`·Map 포함)을
메모리에 쥔다. I1 WSL 측정에서 Q6(10만 행)이 질의 상한 `data.query.limits.max-bytes`(기본 256 MiB)를 넘어
`limit-exceeded`로 실패했다. `wait_end_of_query`의 응답 버퍼는 원인이 아니다(끄고도 같은 오류). 외부 정렬
(`max_bytes_before_external_sort`)은 디스크로 내려도 최고 메모리가 줄지 않았다(재현 기록은 이 변경의 PR 본문).

ClickHouse의 지연 읽기(lazy materialization)는 LIMIT이 `query_plan_max_limit_for_lazy_materialization`(기본 10000) 이하일 때
정렬 키만 읽어 정렬하고, 나머지 컬럼은 고른 행만 읽는다. 그래서 검색을 페이지(기본 5000행)로 나눈다.

| 항목 | 동작 |
|---|---|
| 메모리 | 페이지 크기에 비례(넓은 행 5000행 페이지 최고 약 77 MiB). 결과 전체 크기와 무관 |
| 시간 | 페이지마다 남은 구간의 정렬 키를 다시 훑는다(좁은 컬럼). 12만 행·1.9초(통합 테스트, 개발 ClickHouse) |
| 순서 | (정렬 키…, 카테고리, offset)은 전순서라 경계에서 빠지거나 겹치지 않는다(`ExportMemoryTest`) |
| 일관성 | 페이지들은 한 스냅샷이 아니다. 읽는 동안 이미 지나간 위치에 들어온 행은 보이지 않는다 — 커서 이어 읽기와 같은 의미 |
| 오류 | 첫 페이지 오류는 지금처럼 응답 전에 난다. 뒤 페이지 오류는 앞 행이 이미 나간 뒤라 data-query.yaml "스트리밍 중 오류"(연결 끊기)를 따른다 |
| 상한 | 시간 상한은 검색 전체에 하나(페이지마다 남은 시간을 넘긴다). `max_rows_to_read`·`max_memory_usage`는 페이지 질의마다 건다(첫 페이지가 구간 전체를 훑으므로 스캔 상한 판정은 전과 같다). `scannedRows`·`storeTookMillis`는 페이지 합 |

### capability

기준 구현과 같다(모든 필터 op·집계 kind·지표 op, 간격 14종, 정확한 distinct, 대소문자 구분 부분 일치, `hasRollups = true`, `storesRaw = true`, 커서 페이징).
필드별 제약은 `unsupportedFieldUses`(S3)로 **미리 신고**한다(스키마에서 만든다, `FieldLocator.unsupportedFieldUses`):

- 모듈마다 타입이 다른 장비 칸(H2의 15개 — `reason` 등)과 목록 칸(`mitre_attack`·`cwe`·`capec`): `sort`·`dimension`·`metric`.
  한 컬럼으로 정렬·묶기·집계할 수 없어서다. 필터(`eq`·`exists`·…)에는 쓸 수 있다(타입별 Map을 모두 본다)
- 신고를 건너뛴 호출이 와도 실행 시점에 `unsupported-capability`로 거절한다

### 문자열 같음 (H5 collation)

`eq`·`ne`·`in`(목록 원소 포함)은 `fields.StringEquality`를 따른다. writer가 저장한 비교 키(값과 다를 때만,
schema/ddl/clickhouse/README.md "비교 키")와 같은 함수로 접은 리터럴을 비교한다: `ifNull(<필드>__key, <필드>) = ?`,
장비 칸은 `if(mapContains(dev_str_key, 이름), dev_str_key[이름], dev_str[이름]) = ?`. 롤업도 차원의 `<차원>__key`를
담아 같은 규칙으로 거른다. `category` 리터럴은 같은 규칙으로 접어 테이블을 고른다.

인덱스: 키가 필요 없는 필드(`cs` 식별자 `session_id`·`attack_id`)는 값 그대로 비교하므로 bloom 인덱스가 그대로 쓰인다.
`ci` 문자열에는 원래 같음용 인덱스가 없었다(ngram·token은 부분 일치용). 필요해지면 `ifNull(<필드>__key, <필드>)`에 bloom을
걸 수 있다 — 측정(I1) 뒤에 정한다.

### 순서 비교·집계의 collation (S4, spec/ir §3.15~3.19)

같은 비교 키(writer가 Java `StringEquality`로 만들어 저장한 것, 값과 같으면 값)를 모든 문자열 의미에 쓴다.
spec 영향 표가 제안한 `lowerUTF8(col)` 대신 저장된 키를 쓰므로 ASCII 밖 글자도 기준 구현과 같다(미결정 I10이 이 엔진에는 생기지 않는다).

| 의미 | ClickHouse 식 |
|---|---|
| 순서 비교·`range`(§3.15) | `ifNull(<필드>__key, <필드>) < k(리터럴)` — String 비교는 바이트 순서 = 코드 포인트 순서 |
| 집계 묶음(§3.16) | 원천 질의가 차원마다 `g_i`(비교 키)와 `d_i`(표기 값)를 내고, 바깥이 `GROUP BY g_i` |
| 대표값(§3.17) | `min(d_i)`. `d_i`는 정규화 필드(country)면 정규화된 값(= 키), 그 밖은 원래 값. 차원 정렬·`top_n` 동률도 이 값. `group_by`·`top_n`은 **행 단위** |
| `time_series` 계열 대표값 | **계열 단위로 하나**(결과 전체에서 그 계열의 최소 철자, 버킷마다 바뀌지 않는다): 1단계 `GROUP BY 버킷, g…`로 `r_i = min(d_i)`, 2단계 `min(r_i) OVER (PARTITION BY g…)` |
| `distinct_count`(§3.18) | `uniq`/`uniqExact`의 입력이 비교 키 |
| 검색 정렬(§3.19) | 바꾸지 않았다. 원래 값 순서, 커서도 원래 값 |
| 결과 행의 Java 쪽 정렬 | 문자열은 코드 포인트 순서(`compareCodePoints`, `String.compareTo` 아님) |

**계열 대표값의 비용.** 윈도 함수는 이미 묶인 결과 행(버킷 × 계열, 상한 `maxRows`) 위에서만 돈다 — 원천(원본·롤업)을 다시
훑지 않는다. 대안인 2단계 질의(계열별 최소 철자를 먼저 구하고 JOIN)는 원천을 두 번 읽어 원본 경로에서 스캔이 두 배가 된다.
윈도의 추가 비용은 결과 행 수에 비례하는 정렬 한 번이다(시계열 결과는 수천 행 이하).

**인덱스 영향.** 키가 필요 없는 `cs` 식별자(`session_id`·`attack_id`)는 순서 비교도 값 그대로라 지금과 같다. `ci` 문자열과
country에는 원래 순서·같음용 skip 인덱스가 없었고(ngram·token은 부분 일치용, bloom은 IP·식별자) 정렬 키에도 없으므로 잃는 것은
없다. 범위 조건을 인덱스로 거르고 싶어지면 `ifNull(<필드>__key, <필드>)`에 minmax를 걸 수 있다 — 측정(I1) 뒤에 정한다.

**롤업 영향.** 롤업은 원래 값을 차원으로 묶어 두므로 `Allow`·`allow`가 다른 행이다. 롤업에는 차원마다 `<차원>__key`가
이미 있다(F9 후속 2). 질의 때 그 키로 **다시 묶어 합친다**(`GROUP BY ifNull(<차원>__key, <차원>)`, 대표값 `min`). 키는 원래 값의 함수라
사후 합치기가 정확하고, 키 열은 함수 종속이라 롤업 행 수를 늘리지 않았다. 지표: `event_count`·`sum_*`은 합으로 그대로 합쳐진다.
`distinct_*`(uniqState)는 원래 값으로 만든 상태라 비교 키가 있는 문자열 필드의 고유값 개수에는 쓸 수 없다 — 롤업 선택에서 빼고
원본에서 센다(지금 롤업 고유값은 IP뿐이라 실제로 걸리는 질의는 없다).

### Q1~Q12

| 질의 | 예제 | ClickHouseEngine | 경로 |
|---|---|---|---|
| Q1 최근 목록·페이지 | q01 | 지원 (커서) | 원본 |
| Q2 필드 일치 / 건수 | q02 | 지원 | 원본 (`dst_port`가 롤업 차원이 아니다) |
| Q3 IP 장기 이력 | q03 | 지원 | 원본, IP bloom |
| Q4 부분 일치 | q04 | 지원 | 원본, `url` ngram (ASCII 바늘) |
| Q5 복합 조건 | q05 | 지원 | 원본 |
| Q6 대량 내보내기 | q06 | 지원 (스트림, 페이지로 나눠 묻는다) | 원본 |
| Q7 Top-N | q07 | 지원 | 출발지 IP: 원본 / 공격명: `rollup_threat` |
| Q8 시계열 | q08 | 지원 | `rollup_stats` (1d·1m) |
| Q9 다차원 | q09 | 지원 | `rollup_threat`, 고유값은 근사(uniq) |
| Q10 고유값 개수 | q10 | 지원 | 근사면 `rollup_stats`, 정확이면 원본 `uniqExact` |
| Q11 대시보드 위젯 | q11 | 지원 | 원본 (recv_time 축) |
| Q12 세션 추적 | q12 | 지원 | 원본, `session_id` bloom |

### 기준 구현과 다른 점 (알고 있는 것)

- **IPv4-mapped IPv6**: IPv4를 `::ffff:a.b.c.d`로 저장하므로, 장비가 그 꼴의 IPv6를 16바이트로 보내면 IPv4와 구분되지 않는다(IR §3.7).
- **정렬 동률**: 정렬 키가 같은 행의 순서는 (카테고리, offset)이다. 기준 구현은 목록 순서다. 동률이 없으면 같다.
- **문자열 순서**: ClickHouse는 UTF-8 바이트 순, Java는 UTF-16 코드 단위 순. 보조 평면 문자와 U+E000~U+FFFF가 섞일 때만 다르다.
- **IP 정렬(검색 정렬 키)**: IPv6 값끼리·IPv4끼리는 같지만, `::1` 같은 작은 IPv6와 IPv4의 순서는 기준 구현(IPv4 먼저)과 다를 수 있다. 필터의 순서 비교는 같다.
- **근사 고유값**: `approximate: true`면 uniq(롤업 포함)를 쓰고 컬럼에 `approximate = true`를 적는다. 기준 구현은 정확한 값을 센다.
- **별칭**: 이름을 원 필드로 풀어 찾는다. 기준 구현은 레코드에 그 이름이 있어야 한다.
- **문자열 같음**: 같다(저장한 키와 Java 규칙). 부분 일치(`contains`·`starts_with`)는 collation이 아니라 노드의 `case_sensitive`를 따르고, ASCII 밖 바늘은 `lowerUTF8`로 훑는다 — Java와 특수 대소문자 글자에서 다를 수 있다(H5 범위 밖, 남은 문제).
- 결과 행에 `tenant_id`와 `dev_raw`(변환 실패 원문)는 내지 않는다.

## 4. 지표 (`/internal/metrics`로 옮길 값)

`/internal/metrics` HTTP 노출은 이 writer를 돌리는 프로세스(server 또는 ingest-java)의 몫이다.

| ops-metrics.yaml | 출처 |
|---|---|
| `stages[store_insert]` | `writer.metrics()`: `insertsTotal`, `insertErrors`, `insertErrorsByCause`, `rowsWritten`, `bytesSent`, `rejected`, `duplicatesSkipped` |
| `stages[store_insert]` 지연 p50·p95·p99 | `writer.metrics()`: `insertLatencyP50Millis`·`P95`·`P99` — 테이블 하나의 insert 요청 왕복(성공만), 최근 표본 4096개. 표본이 없으면 -1 |
| `consumers[store]` lag | `runner.metrics()`: `lagRecords`, `lagSeconds` |
| `io.store_disk_used_bytes`, `io.store_merges_running`, `io.bytes_per_event` | `writer.storageStats()` (system.parts·system.merges) |
| `io.retention_delete_active` | `writer.metrics().retentionDeleteActive()` |
| `latency.recv_to_searchable_p50_ms` / `_p95_ms` | `writer.metrics()` — insert 확인 시각 − recv_time, 최근 표본 4096개. 표본이 없으면 -1 |

## 5. 테스트

| 명령 | 무엇 | ClickHouse |
|---|---|---|
| `./gradlew :services:server:data-store-clickhouse:test` | 단위: DDL 최신성·컬럼 대조·힌트, **SQL 생성 골든**(`FilterCompilerTest`), RowBinary, 설정 | 필요 없다 |
| `./gradlew :services:server:data-store-clickhouse:integrationTest` | 통합: DDL, writer → insert → 조회 왕복, 중복·재시작, 거절, `spec/ir/examples` 전부를 `InMemoryQueryEngine`과 대조, 커서, 테넌트·사이트 격리, 스캔 상한, 시간 상한 취소, C3 런너, 보관 삭제, **Java Journal writer(C4) → 런너 → insert → 조회 전 구간 왕복**(목록 필드 포함) | 공유 ClickHouse (deploy/compose) |

통합 테스트는 JUnit 태그 `clickhouse`로 가른다. `test`(그리고 `./gradlew build`, CI)는 이 태그를 **빼므로**
ClickHouse 없이 돈다. `integrationTest`만 이 태그를 넣는다.

접속 정보는 환경 변수로만 받는다(빌드 파일·시스템 속성에 비밀번호를 적지 않는다).

```bash
export CLICKHOUSE_URL=http://127.0.0.1:18123     # 생략하면 이 값
export CLICKHOUSE_USER=clips_dev                 # deploy/compose/.env 의 값
export CLICKHOUSE_PASSWORD=...                   # deploy/compose/.env 의 값
./gradlew :services:server:data-store-clickhouse:integrationTest
```

DB는 `clips_f`로 고정이다(deploy/compose/README.md §3). 테스트는 시작할 때 `drop.sql`, 끝날 때 다시
`drop.sql`을 돌리므로 `clips_f`의 이 테이블들을 지운다 — 다른 흐름의 DB는 건드리지 않는다.
시간 상한 테스트는 `clips_f.log_traffic`에 100만 행(테넌트 99)을 잠시 넣었다가 지운다.
