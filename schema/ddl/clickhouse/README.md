# schema/ddl/clickhouse — ClickHouse 테이블 정의

작업 문서: [docs/plan/tasks/F9.md](../../../docs/plan/tasks/F9.md). 담당: F 흐름.
D1(Go)·E1(Java)·F9(Java)의 writer가 **같은 테이블**에 넣는다.

| 파일 | 내용 | 손으로 고치는가 |
|---|---|---|
| `storage.properties` | 저장소 쪽 선택: LowCardinality, 보조 인덱스, 롤업 차원·지표, 보관 기간 | 예 |
| `create.sql` | 만들기. 원본 테이블 → 롤업 테이블 → MV 순서 | **아니다 — 생성물** |
| `drop.sql` | 지우기. MV → 롤업 → 원본 순서 | **아니다 — 생성물** |
| `entity-backfill.sql` | 개체 상태 표 채우기(기존 DB에 한 번, §8) | **아니다 — 생성물** |
| `columns.json` | 컬럼 대장: 컬럼마다 Journal 레코드의 어디에서 오는지, 장비 칸의 질의 이름·비교 키 방식 | **아니다 — 생성물** |
| `equality-keys.json` | 비교 키 시험 벡터(Java `StringEquality`가 만든 [입력, 키]). 다른 언어 writer가 같은 키를 만드는지 대조한다 | **아니다 — 생성물** |
| `audit/audit_event_v2.sql` | **감사 본체**(작업 P4·FX5, docs/spec/access.md §4.4.4). MergeTree(같은 키로 다시 넣어도 원래 행이 남는다). 설치된 장비에서는 root(clips-install·clips-upgrade·clips-audit-upkeep)가 감사 관리 계정으로 만든다 — server는 관리 계정이 없다. 앞 판 `audit_event`(ReplacingMergeTree)는 clips-upgrade가 옮기고 남겨 둔다. 로그 표가 아니라 `drop.sql`·디스크 정리에 섞이지 않는다. 일반 계정에는 `INSERT`·`SELECT`만 | 예 (생성물 아님) |

## 1. 만드는 방법

컬럼 목록은 손으로 적지 않는다. `:schema:model`(스키마 생성물의 `FieldIds`·`Modules`·`Parsers`)에서 만든다.

```bash
./gradlew :services:server:data-store-clickhouse:generateDdl   # 생성물 3개를 다시 쓴다
./gradlew :services:server:data-store-clickhouse:test          # 최신성·컬럼 대조·힌트 검사
```

- 스키마나 `storage.properties`가 바뀌었는데 다시 만들지 않으면 `DdlUpToDateTest`가 실패한다(바이트 비교).
- 공통·카테고리 필드가 더해지면 컬럼이 따라 생긴다. 새 표준 타입이 생기면 타입 대응 `switch`가 컴파일되지 않는다.
- 힌트에 스키마에 없는 이름, 맞지 않는 타입, 모르는 키를 적으면 생성이 실패한다(`StorageHintsTest`).

## 2. 적용하는 방법 — DB 이름은 매개변수

**문에 DB 이름이 없다.** 접속의 기본 DB를 자기 흐름의 DB(`clips_d`·`clips_e`·`clips_f`)로 정하고 돌린다.
MV 안의 테이블 이름은 만들 때의 기본 DB로 고정된다. 모든 문이 `IF NOT EXISTS`라 시작할 때마다 돌려도 된다.

```bash
# clickhouse-client (여러 문을 한 번에)
clickhouse-client --host 127.0.0.1 --port 19000 --user clips_dev --password ... \
  --database clips_d --multiquery < schema/ddl/clickhouse/create.sql
```

HTTP 인터페이스는 **요청 하나에 문 하나**만 받는다. 생성물은 "문 안에 세미콜론이 없고, 문은 `;` + 줄바꿈으로
끝난다"를 지키므로 SQL을 해석하지 않고 가를 수 있다: `--`로 시작하는 줄을 버리고 `";\n"`으로 가른 뒤 빈 것을
버린다. Java는 `DdlStatements.split`, Go는 같은 규칙으로 `strings.Split` 하면 된다.
`POST http://127.0.0.1:18123/?database=clips_d` 본문에 문 하나씩 보낸다. 자격 증명은 URL이 아니라
`X-ClickHouse-User`·`X-ClickHouse-Key` 헤더로 보낸다.

**다른 흐름의 DB에 `drop.sql`을 돌리지 않는다**(AGENTS.md §6).

### DDL이 바뀌었을 때 — 기존 데이터는 다시 만든다

생성물이 바뀌면(컬럼 추가·Map 키 규칙 변경) 이미 만든 테이블은 따라가지 않는다(`IF NOT EXISTS`). PoC에서는
**`drop.sql` → `create.sql`로 다시 만들고 데이터를 다시 넣는다**(Journal을 처음부터 다시 소비: `consumers/store.offset`을
되돌린다). 마이그레이션(`ALTER TABLE … ADD COLUMN`)은 두지 않았다.

F9 후속 2(collation·`dev.*`)에서 바뀐 것: `<필드>__key`·`dev_str_key`·`dev_str_list_key` 컬럼 추가, 롤업의 `<차원>__key`
열 추가(정렬 키가 바뀐다), 장비 Map 키가 원래 칸 이름에서 **질의 이름**(`dev.*`)으로. 이전 DDL로 넣은 데이터는
`dev.*` 이름으로 찾히지 않고 대소문자 비교도 값으로만 하므로 다시 만들어야 한다.
흐름별 DB(`clips_d`·`clips_e`·`clips_f`·`clips_h`)도 같다. 통합 테스트는 시작할 때 자기 DB에서 `drop.sql` → `create.sql`을
돌리므로 따라온다(D1 Go `resetTestDatabase`, E1 `LoggenRoundTripTest`, F9 `ClickHouseIt.recreate`). 운영 중인 프로세스
(`data.store.clickhouse.create_ddl`)는 `IF NOT EXISTS`만 하므로 직접 다시 만들어야 한다.

## 3. 테이블

| 테이블 | 엔진 | 내용 |
|---|---|---|
| `log_traffic`, `log_threat`, `log_ddos`, `log_metrics` | MergeTree | 카테고리별 원본. 모듈의 카테고리(`Modules.Module.category`)가 테이블을 정한다. `log_metrics`는 카운터·상태 로그(A11, 펼친 레코드 — §4 `expand_index`) |
| `log_raw` | MergeTree | **원문 테이블(F10)**: 카테고리가 없는 레코드(`module_id` 0 — 미등록 장비, 로그 유형 없는 장비, 파싱 실패). 아래 "원문 테이블" |
| `rollup_stats_{1m,1h,1d}` | AggregatingMergeTree | 세 카테고리와 원문 테이블을 가로지르는 공통 통계 |
| `rollup_threat_{1m,1h,1d}` | AggregatingMergeTree | 공격명 통계 (Q7·Q9) |
| `rollup_device_types_1d` | AggregatingMergeTree | 장비 유형 일 단위 요약 (A8). 아래 "장비 유형 요약" |
| `rollup_counter_{1m,1h,1d}` | AggregatingMergeTree | 카운터·자원 통계 — 원천은 `log_metrics`만 (F11, §6) |
| `ddos_attack_state` · `ddos_attacks` | AggregatingMergeTree · View | DDoS 공격 단위 행과 진행 상태 (F11, §7). 최고 속도는 연결된 탐지 레코드까지 (F12) |
| `entity_seen_daily` · `entity_seen` | AggregatingMergeTree · 매개변수 View | 개체(IP·포트·앱·공격명)의 날별 건수·처음·마지막 시각과 읽는 뷰 (F13, §8) |
| `mv_<롤업>_<간격>_<카테고리>`, `mv_ddos_attack_state`, `mv_ddos_attack_state_threat`, `mv_entity_seen_daily_<카테고리>_<필드>` | MaterializedView | 원본 → 롤업·상태 표 (30개) |

원본 테이블 공통:

- `PARTITION BY toYYYYMMDD(event_time)`, `ORDER BY (tenant_id, toStartOfHour(event_time), device_id, event_time)`
  (docs/architecture.md §5.1: tenant 선두, 시간, 장비. 카테고리는 테이블이 가른다)
- `TTL toDateTime(event_time) + INTERVAL <보관일> DAY`, `ttl_only_drop_parts = 1` (보관 기준은 `event_time`, store-writer §6.1)
- 보조 인덱스: `journal_offset` minmax, IP·식별자 bloom filter, `url`·`user` ngram, `signature`·`rule` token.
  ngram·token은 `lower(assumeNotNull(<칸>))`에 건다 — 엔진은 WHERE에 **같은 식**과 `<칸> IS NOT NULL`을 함께 쓴다
  (ClickHouse의 ngram·token 인덱스는 Nullable 식을 받지 않는다)
- `non_replicated_deduplication_window = 1000` (아래 §5)

### 원문 테이블 — `log_raw` (F10)

**결정(lead 2026-12-07):** 카테고리 없는 레코드는 거절하지 않고 원문 테이블 `log_raw`에 저장한다. 미등록 장비의 로그도
저장·검색돼야 한다(docs/spec/ingest-config.md IC-R5·IC-D2·IC-D3). 결정 기록은 [F10](../../../docs/plan/tasks/F10.md)에 있다.

| 항목 | 규칙 |
|---|---|
| 무엇이 들어가나 | `module_id` = 0인 레코드. 필드가 없고 헤더·`flags`·`raw`만 뜻이 있다(`FLAG_DEVICE_UNKNOWN`·`FLAG_PARSE_FAILED`) |
| 컬럼 | 카테고리 테이블에서 **카테고리 필드만 뺀 것**: 멱등 키 2 + 헤더 칸 7 + `schema_version`·`flags` + 공통 필드(대개 NULL) + 장비 Map(빈 값) + `dev_raw` + `raw`. 같은 모양이라 writer·질의 엔진·롤업 MV가 다른 원본 테이블과 같은 길을 탄다. 비어 있는 Nullable·Map 칸은 거의 공간을 차지하지 않는다 |
| `category` | 상수(ALIAS) `raw` — 카테고리 필터(`category eq raw`)와 카테고리별 집계에 그대로 나온다 |
| 파티션·정렬 키·멱등 | 다른 원본 테이블과 같다(위 "원본 테이블 공통", §5) |
| 보관 기간 | `retention_days.raw` = 180일(가장 긴 카테고리와 같다 — 등록 전 로그가 먼저 사라지지 않게) |
| 롤업 | `stats`(1m·1h·1d)와 `device_types`(1d, IC-D8 장비별 일 요약)의 원천이다. 건수·히스토그램·장비별 추이에 원문 레코드가 빠지지 않는다. `threat`에는 넣지 않는다 |
| 넣지 않는 것 | 모르는 `module_id`(0이 아닌데 표에 없는 모듈 — 실행 중 등록한 사용자 모듈 등). 장비 칸이 있어 원문 테이블에 맞지 않는다 → 지금처럼 거절한다(F10 남은 문제) |

### 장비 유형 요약 — `rollup_device_types_1d` (A8)

검색 화면의 장비 유형 필터가 **범위 안에 로그가 있는 장비 유형만** 보이게 하려는 작은 표다
(spec/openapi/data-query.yaml `GET /api/v1/logs/device-types`, 서버 구현 H7).

| 컬럼 | 뜻 |
|---|---|
| `tenant_id`, `bucket`, `site_id` | 모든 롤업의 앞 키. `bucket`은 UTC 날짜 0시 |
| `device_type`, `device_id` | 차원. 0은 미지정(화면의 `OTHER` 묶음) |
| `event_count` | 그 날·그 장비의 레코드 수 (`SimpleAggregateFunction(sum, UInt64)`) |

- `storage.properties`의 롤업 `device_types`에서 만든다. **롤업별 간격** `rollup.<이름>.intervals`(A8에서 더한 선택 키, 전체 간격의
  부분집합)로 `1d`만 만든다 — 필터 후보에는 날짜면 충분하고 1분·1시간 표는 행만 늘린다.
- 원본 세 테이블마다 MV `mv_device_types_1d_<카테고리>`가 수집할 때 함께 채운다. writer가 따로 넣지 않는다.
- 읽는 쪽은 `sum(event_count)`로 합친다(병합 전 행이 여러 개일 수 있다). 장비 수는 `uniqExact(device_id)`.
- `stats` 롤업 뒤에 선언했다. 질의 엔진은 같은 간격의 후보 중 먼저 선언한 롤업을 고르므로 기존 통계 질의의 롤업 선택은 그대로다.
- 기존 DB에 `create.sql`을 다시 돌리면 표와 MV가 **추가로** 생긴다(`IF NOT EXISTS`). MV는 만든 뒤 들어오는 데이터만 채우므로
  이미 쌓인 로그의 요약이 필요하면 `INSERT INTO rollup_device_types_1d SELECT … FROM log_<카테고리> GROUP BY …`로 한 번 채운다(H7이 정한다).

## 4. 컬럼 — writer가 넣을 것

`columns.json`의 `source`가 출처다. **넣는 컬럼 = `alias`를 뺀 전부.**

| `source` | 컬럼 | 값 |
|---|---|---|
| `journal_stream` | `journal_stream` | `RecordBatch.stream()` (`received`) — 멱등 키 앞부분 (W2) |
| `journal_offset` | `journal_offset` | `StoredRecord.offset()` — 멱등 키 뒷부분 (W2) |
| `header` | `event_time`, `recv_time`, `tenant_id`, `site_id`, `device_id`, `device_type`, `module_id` | 레코드 헤더 그대로. 정수는 `record.proto`의 폭(UInt32·UInt64), 시각은 `DateTime64(6, 'UTC')`(epoch 마이크로초) |
| `schema_version`, `flags` | 같은 이름 | 레코드 헤더 |
| `expand_index` | `expand_index` (UInt8) | `JournalRecord.expand_index`(F11, spec/journal/expand.md §6). 펼치지 않은 레코드는 0. 소비자 런너가 X2(§4.4)를 이미 걸었다(순번 ≥ 크기·크기 > 64면 0). 모든 원본 테이블에 있다 |
| `field` | 공통·카테고리 필드 | `field_id`가 같은 `Field`의 값. **없으면 NULL** (빈 값과 가른다 — IR §3.1·§3.3) |
| `field_key` | `<필드>__key` (ci 문자열·country) | 그 필드 값의 **비교 키**. 키가 값과 다를 때만 넣고, 같거나 값이 없으면 NULL (아래 "비교 키") |
| `alias` | `category` | 넣지 않는다. 테이블마다 상수 |
| `device_map` | `dev_str` … `dev_i64_list` | 장비 고유 필드. 아래 |
| `device_key_map` | `dev_str_key`, `dev_str_list_key` | 장비 문자열·문자열 목록의 비교 키. 키가 값과 다른 칸만 (아래) |
| `device_raw_map` | `dev_raw` | 변환에 실패해 원래 문자열로 남은 값(`Parsers.Column.rawFieldId`). 키는 칸의 질의 이름 |
| `raw` | `raw` | `JournalRecord.raw` |

**장비 고유 필드 (`field_id` ≥ 100000).** `Parsers.columnsOf(module_id)`에서 `fieldId`가 같은 칸을 찾아,
그 칸의 **질의 이름(`queryName`)을 키로**, 값의 타입에 맞는 Map에 넣는다. 칸마다의 대응은 `columns.json`의
`device_fields`(`query_name`, `source_name` = 원래 칸 이름, `map`, `key`)에 있다. 공통·카테고리·헤더 이름과 겹치는
칸의 질의 이름은 `dev.<원래 이름>`이다(A5, schema/README.md §4) — 그래서 Map 키가 컬럼 이름과 겹치지 않는다.

| Map | 표준 타입 | Journal oneof |
|---|---|---|
| `dev_str` | string, country | `str` |
| `dev_i64` | int32, int64 | `i64` |
| `dev_f64` | double | `f64` |
| `dev_bool` | bool | `b` |
| `dev_ip` | ip | `ip` |
| `dev_ts` | timestamp | `ts_us` |
| `dev_str_list` | string[] | `str_list` |
| `dev_i64_list` | int64[] | `i64_list` |

**왜 타입별 Map인가 (H2 남은 문제 3의 결정).** 같은 이름의 장비 칸이 모듈마다 타입이 다르다(지금 15개 — 예:
`reason`은 모듈에 따라 숫자이거나 문자열이다). 레코드에 실제로 담긴 타입의 Map에 넣으므로 `reason = 5`는 `dev_i64`,
`reason = "abc"`는 `dev_str`에서 찾고, `InMemoryQueryEngine`이 "레코드 값의 실제 타입으로 비교"하는 것과 같아진다.
문자열 Map 하나에 몰면 숫자의 순서 비교가 문자열 비교가 된다.

**IP**는 IPv4도 `IPv6` 컬럼에 IPv4-mapped(`::ffff:a.b.c.d`)로 넣는다. 그래서 장비가 IPv4-mapped IPv6 주소를
16바이트로 보낸 경우 IPv4와 구분되지 않는다(IR §3.7과 다른 유일한 경우, 실제 장비 로그에서는 드물다).

**비교 키 (H5 collation).** 문자열 `eq`·`ne`·`in`은 필드의 collation을 따른다(`ci`는 대소문자 무시, `country`는
`cs` + ASCII 대문자 정규화, 식별자 `session_id`·카테고리 `attack_id`는 `cs`). 규칙은 data-query의
`fields.StringEquality` 하나다. writer는 `StringEquality.key(값)`을 만들어 **값과 다를 때만** 저장한다:

| 자리 | 저장 |
|---|---|
| 공통·카테고리 필드 | `<필드>__key` (Nullable). 키가 필요 없는 필드(`cs`이고 정규화 없음 — `session_id` 등)에는 컬럼이 없다 |
| 장비 문자열(`dev_str`) | `dev_str_key[질의 이름] = 키` |
| 장비 문자열 목록(`dev_str_list`) | 원소 하나라도 키가 다르면 `dev_str_list_key[질의 이름] = 원소 전체의 키 목록` |

`columns.json`의 `device_fields[].key`가 그 칸의 방식이다: `none`(키 없음), `lower`(ci), `upper_ascii`(country), `other`.
엔진은 `ifNull(<필드>__key, <필드>) = 키(리터럴)`로 비교한다.

왜 질의에서 `lowerUTF8`로 접지 않는가: ClickHouse의 대소문자 함수는 Java `toLowerCase(Locale.ROOT)`와 ASCII 밖에서
다르다(Kelvin 기호 `K`(U+212A) → Java `k`, `İ`(U+0130) → Java `i̇`). 그렇게 하면 기준 구현과 결과가 갈린다.
키를 값과 다를 때만 저장하므로 대부분의 값(소문자 라벨, 숫자 식별자)은 NULL 표지 비용뿐이다.
Go writer(D1, `services/ingest/go/internal/clickhouse`)는 같은 규칙을 Go로 옮겨 같은 키를 넣는다(`equality.go`).
어긋나지 않는지는 Go 테스트가 지킨다: `TestEqualityKeysMatchJava`(이 디렉터리의 `equality-keys.json` 대조),
`TestDeviceFieldsMatchLedger`(장비 칸의 질의 이름·키 방식을 `columns.json`과 대조), `TestColumnsMatchLedger`(insert 컬럼).
매핑된 칸(`mapped`)은 장비 고유 이름으로 질의되지 않으므로(공통 필드로 옮겨진다) 키를 두지 않는다 — 두 writer가 같다.
Go 이식의 한계: Java의 어말 시그마 규칙은 단어 경계를 BreakIterator로 찾는데, Go는 "글자·숫자·결합 문자가 아닌 글자"로
근사한다. 문장부호가 단어 안에 든 그리스어에서만 다를 수 있다.

**펼친 레코드의 원문 찾기 (F11).** 카운터 줄 하나는 레코드 N개(최대 64)로 펴지고 원문(`raw`)은 머리(`expand_index` = 0)에만
있다(expand.md §3.1). 행의 원문은 **같은 `(journal_stream, journal_generation)`의 `journal_offset − expand_index`** 행에서 찾는다
(§4.2 원문 줄 키). 저장소는 원문을 복사해 채우지 않는다(§6).

```sql
SELECT h.raw FROM log_metrics AS h
WHERE h.journal_stream = {s:String} AND h.journal_generation = {g:String}
  AND h.journal_offset = {offset:UInt64} - {expand_index:UInt8}
```

머리가 없을 수 있다(묶음은 원자적이지 않다 — 충돌·레코드 거절, expand.md §4.1·X1). 그때 "원문 없음"으로 보인다.
`expand_index`가 들어오기 전 DB는 `create.sql`의 `ALTER TABLE … ADD COLUMN IF NOT EXISTS expand_index`가 칸을 더한다(옛 행은 0).

**카테고리가 없는 레코드**(`module_id` 0)는 원문 테이블 `log_raw`에 넣는다(F10, §3 "원문 테이블"). 그 밖에 들어갈 테이블이
없는 레코드(표에 없는 0 아닌 `module_id`)는 writer가 `PARTIAL` + `rejected`로 돌려준다(조용히 버리지 않는다, store-writer §5).

## 5. 멱등성 — `(stream, offset)` (W2)

- 멱등 키 컬럼은 `journal_stream` + `journal_offset`이다.
- **같은 배치의 재전송**(RETRY, 예외): insert마다 `insert_deduplication_token`을 `(stream, 테이블, 첫 offset,
  마지막 offset, 건수)`로 결정적으로 주고 `deduplicate_blocks_in_dependent_materialized_views = 1`을 켠다. 테이블의
  `non_replicated_deduplication_window`가 같은 토큰의 블록을 걸러 내므로 원본과 롤업에 두 번 들어가지 않는다
  (`DdlIntegrationTest`가 확인한다).
- **재시작 뒤**(배치 경계가 달라 토큰이 달라진다): writer가 커밋된 offset 뒤로 이미 들어간 offset을
  `journal_offset` minmax 인덱스로 찾아 건너뛴다. 구체 동작은 store-clickhouse(F9 본 PR)에 둔다.

## 6. 롤업

| 롤업 | 원천 | 차원 (+ `tenant_id`, `bucket`, `site_id`) | 지표 |
|---|---|---|---|
| `stats` | traffic, threat, ddos | category, device_type, device_id, module_id, action, severity, proto, src_country, dst_country | `event_count`, `sum_bytes`, `sum_pkts`, `distinct_src_ip`, `distinct_dst_ip` |
| `threat` | threat | device_type, device_id, module_id, action, severity, src_country, dst_country, signature, threat_category, direction, threat_zone | 같음 |
| `counter` | metrics | device_type, device_id, module_id, stat_zone, stat_direction, proto, outcome, summary, stat_ip_version | `event_count`, `sum_bytes`, `sum_pkts`, 자원 `min_*`·`max_*`·`sum_*`+`count_*` (아래) |

- `bucket`은 `event_time`을 UTC 기준으로 간격에 맞춰 내림한 값이다(IR §3.8). `recv_time` 축의 질의(Q11)는 원본에서 답한다.
- `sum_*`은 없는 값을 0으로 더한다(`InMemoryQueryEngine`의 sum과 같다). `distinct_*`는 `uniq`(근사)라
  IR `approximate: true`에만 쓴다. 정확한 값은 원본에서 답한다.
- 보관: 1m 30일, 1h 400일, 1d 1830일. 원본: traffic 90일, threat·ddos 180일, metrics 30일(F11 — 아래). **제품 기본값이다** — 기본값을
  바꾸려면 `storage.properties`를 고치고 다시 생성한다. **운영 중 원본 보관 기간은 화면·API(`/api/v1/system/retention`, FX11)가 바꾼다** —
  server가 `ALTER TABLE log_<묶음> MODIFY TTL toDateTime(event_time) + INTERVAL n DAY`로 표에 바로 적용하고, 표의 TTL이 단일 기준이다.
  `CREATE TABLE IF NOT EXISTS`는 있는 표의 TTL을 되돌리지 않는다. 그래서 **`create.sql`에 원본 표의 `MODIFY TTL`을 넣지 않는다**(판을
  올릴 때마다 고객이 정한 보관 기간을 기본값으로 되돌린다). 롤업 보관은 화면에서 바꾸지 않는다 — 질의 엔진이 롤업을 고를 때 롤업 보관을
  보지 않는다.
- IP Top-N(Q7 `src_ip`)은 IP를 차원으로 두면 롤업이 원본만큼 커지므로 v0 롤업에 넣지 않았다. 원본에서 답한다.
- 코드값 Dictionary(`device_type`·`module_id`·`proto` 라벨)는 v0에서 만들지 않았다 — 라벨은 API가 준다(S1).

### 카운터 롤업 — `rollup_counter_*` (F11)

카운터·상태 로그(`metrics`, 펼친 레코드)를 모은다. **이벤트 롤업(`stats`·`threat`·`device_types`)의 원천에는 `metrics`가 없다** —
카운터 레코드는 이벤트가 아니므로 이벤트 건수·히스토그램에 섞이지 않는다(expand.md §6). `event_count`는 레코드 수다.

| 무엇 | 규칙 |
|---|---|
| 차원 | `stat_zone`·`stat_direction`·`proto`·`outcome`·`summary`·`stat_ip_version`: 위젯이 존·방향·프로토콜로 묶고 합계 행(SC-Q10 lead 잠정 (a))을 가른다. `device_type`: 위젯 범위. `module_id`: 같은 칸 조합을 내는 모듈(bridgePort·physicalPort)이 여럿이라 모듈로 갈라야 두 번 세지 않는다 |
| 넣지 않은 차원 | `interface_name`(인터페이스 수만큼 행이 는다) — 인터페이스별 위젯이 생기면 측정 뒤 |
| 합 | `sum_bytes`·`sum_pkts`(구간 증가량, IR 3.27). bps는 화면이 `sum_bytes × 8 ÷ 버킷 초` |
| 자원 min·max | `min_<f>`·`max_<f>` = `SimpleAggregateFunction(min|max, Nullable(T))`. 값이 없는 레코드는 빼고, 그룹에 값이 없으면 NULL(IR 3.21·3.22) |
| 자원 avg | `sum_<f>`(합)와 `count_<f>`(값 있는 레코드 수). 읽는 쪽은 **`sum(sum_<f>) ÷ sum(count_<f>)`** — 평균의 평균도, `event_count`로 나누기도 아니다(IR 3.29) |
| NaN | `double` 필드의 NaN은 없는 값으로 본다(IR 3.24): MV가 NULL로 바꿔 min·max·합·수에서 뺀다 |
| 대상 필드 | min·avg: `cpu_usage`·`memory_usage`·`disk_usage`·`session_count`. max: 그 넷 + 장비가 보낸 구간 최댓값 `*_max` 셋 |

질의 엔진(H)은 지금 `count`·`sum`만 롤업에서 답한다. `min`·`max`·`avg`를 롤업에서 읽는 것은 IR 실행(H14)이 `MetricOp`를 더할 때
이 열을 쓴다: `min(min_<f>)`, `max(max_<f>)`, `sum(sum_<f>) / sum(count_<f>)`(분모 0이면 NULL).

**존별 합 = 합계 행 (종단 확인, 2026-12-09, `clips_f`).** `loggen counters`(bridgePort·physicalPort·dpxStatus·Attack_*, 2시간·10초,
존 4개) → ingest-go → ClickHouse에서 모듈마다 `summary = false` 합 = `summary AND stat_ip_version = 'all'` 합 = 원본 합이고,
`rollup_counter_1m`·`1d`의 `event_count` 합 = `log_metrics` 행 수였다(두 번 세지 않음). 결과 표는 docs/plan/tasks/F11.md.

**보관 — metrics 원본 30일.** 장비·존마다 10초에 한 줄이 최대 30레코드로 펴져 이벤트 로그보다 레코드가 많다(장비 1대·존 4개면
하루 약 140만 레코드). 화면은 롤업에서 답하므로 원본은 최근 구간을 원래 해상도로 보기와 원문 확인에 쓴다 — 1분 롤업(30일)과
같게 두었다. 더 긴 추세는 1h(400일)·1d(1830일)가 답한다.

## 7. 공격 단위 상태 표 — `ddos_attack_state` · `ddos_attacks` (F11)

보안 콘텐츠 SC-R8(공격 단위 한 행)·CT-Q1("진행 중인 공격만")을 위한 표다. `storage.properties`의 `attack.*`가 정한다(원천 `ddos`,
키 `attack_id`, 단계 `attack_phase`, 끝 단계 `end`, 속성 `zone`, 최고치 `rate`). 장비 이름으로 가르지 않는다(ADR-0009) — 원천 카테고리와
필드 이름만 쓴다.

| 객체 | 내용 |
|---|---|
| `ddos_attack_state` | AggregatingMergeTree. 키 `(tenant_id, site_id, device_type, device_id, attack_id)`. 상태: `min_event_time`·`max_event_time`, `max_zone`, `max_rate`, `phase_bits_state`(단계마다 비트 하나 — `attack.phases` 순서: start 1, continue 2, end 4, unknown 8), `event_count`. 파티션 없음(공격이 날 경계를 넘으면 행이 갈려 합쳐지지 않으므로), TTL = 마지막 시각 + ddos 보관(180일) |
| `mv_ddos_attack_state` | `log_ddos` → 상태 표. `attack_id`가 없거나 빈 레코드는 모으지 않는다 |
| `mv_ddos_attack_state_threat` | **연결된 탐지 레코드(F12, S9)**: `log_threat` → 같은 상태 표. `threat_attack_id`가 빈 값이 아닌 레코드를 같은 키(`attack_id` = `threat_attack_id`)로 넣고, 자기 칸 `linked_max_rate`(= max `threat_rate`)·`linked_max_event_time`만 채운다. 원천 칸은 합쳐도 값이 바뀌지 않는 중립값(처음 시각 2299-12-31, 마지막 시각 0, 존·속도 NULL, 단계 0, 건수 0). 기간 조건 없음 — 공격 구간 밖의 탐지 레코드도 센다 |
| `ddos_attacks` | 보통 뷰. 병합 전 행을 공격마다 합쳐 최종 값으로 보인다: `started_at`, `last_seen`, `zone`, `peak_rate`(= greatest(ddos `max_rate`, `linked_max_rate`), 한쪽만 있으면 그 값), `phase_bits`, `events`, `phases`(본 단계 수 = `bitCount`), **`attack_state`**(`end`를 봤으면 `closed`, 아니면 `open`). **`events > 0`인 키만** — 탐지 레코드만 있는 공격 ID는 행이 아니다 |

- **진행 중 = `attack_state = 'open'`.** 위젯의 지금 규칙 `phases = 1`(A13b)은 시작·계속 로그가 함께 온 진행 중 공격(단계 2개)을 끝난 것으로
  본다. 이 표는 끝 단계를 봤는지로 가른다.
- **끝 로그를 잃은 공격**은 영원히 `open`이다. "응답 없음"(예: `last_seen`이 N분보다 오래된 open) 판정은 읽는 쪽이 한다 — 표에 `now()`를 넣지 않는다
  (결과가 질의 시각에 따라 달라지면 재현·캐시가 어렵다).
- 기간 조건: 공격이 범위 `[from, to)`와 겹치면 `started_at < to AND last_seen >= from`.
- 읽기: 늘 `ddos_attacks` 뷰를 쓴다(상태 표를 직접 읽으면 병합 전 행이 여러 개다). 테넌트 조건은 실행 계층이 `tenant_id = …`로 붙인다.
- **IR로 읽는 길은 아직 없다.** IR v0의 원천은 레코드(원본 테이블)와 그 롤업이고, 공격 행은 "레코드"가 아니다. 위젯이 이 표를 쓰려면
  spec 변경이 필요하다 — 제안은 docs/plan/tasks/F11.md "결정 필요".
- 기존 DB에 `create.sql`을 다시 돌리면 표·MV·뷰가 새로 생기지만 MV는 그 뒤에 들어오는 레코드만 모은다. 이미 쌓인 공격은
  `INSERT INTO ddos_attack_state SELECT …(MV와 같은 SELECT) FROM log_ddos`로 한 번 채운다.
- **연결 칸 이행(F12).** F11 표에는 `create.sql`의 `ALTER … ADD COLUMN IF NOT EXISTS`(연결 칸 둘)와 `MODIFY TTL`이 붙고, 뷰는
  `CREATE OR REPLACE VIEW`로 바뀐다. 옛 행의 기본값(NULL, 1970-01-01)은 "연결 값 없음"과 같다. `MODIFY TTL`은 다시 돌릴 때마다 TTL을
  다시 계산하지만 표가 작다(공격 수). 탐지 레코드를 한 번 채우려면 `INSERT INTO ddos_attack_state SELECT …(mv_ddos_attack_state_threat와
  같은 SELECT) FROM log_threat`. 단, **A14b 이전에 저장된 dpxIps 레코드는 속도가 장비 칸(`attack_rate`)에만 있어** 이 채우기로도 잡히지
  않는다 — 채우지 않는다(docs/plan/tasks/F12.md).
- **TTL은 `greatest(max_event_time, linked_max_event_time)`를 본다.** 탐지 행의 원천 마지막 시각은 중립값 0이라, 탐지 로그가 시작
  로그보다 먼저 와서 원천 행과 합쳐지기 전에 TTL 병합이 돌면 바로 지워진다. 연결 마지막 시각을 같이 봐서 막는다.

## 8. 개체 상태 표 — `entity_seen_daily` · `entity_seen` (F13)

IR 원천 `entities`(spec/ir/README.md §3.4, S12)의 저장이다. "지난 30일 동안 처음 본 출발지 IP"를 원본 30일을 훑지 않고 답한다.
`storage.properties`의 `entity.*`가 정한다. 종류(`entity_kind`) = 값을 읽은 **레코드 필드 이름**이라 장비로 가르지 않는다(ADR-0009).

| 객체 | 내용 |
|---|---|
| `entity_seen_daily` | AggregatingMergeTree. 키 = 정렬 키 `(tenant_id, entity_kind, entity_value, category, site_id, device_type, device_id, day)`. 값: `entity_ip`(ip 종류면, 아니면 NULL)·`entity_port`(`_port`로 끝나는 int32 종류면)·`events`(sum)·`first_time`(min `event_time`)·`last_time`(max). `day`는 UTC 날짜. 날 파티션, `TTL day + entity.retention_days`(기본 90, 최소 35) |
| `mv_entity_seen_daily_<카테고리>_<필드>` | 종류마다 하나: `log_<카테고리>` → 상태 표. 값이 NULL·빈 문자열이거나 지정되지 않은 주소(`0.0.0.0`, `::`)면 넣지 않는다. `entity.action.<카테고리>.<필드>`가 있으면 `action`의 비교 키(`ifNull(action__key, action)`)가 그 값 가운데 하나인 레코드만 |
| `entity_seen` | **매개변수 뷰** `entity_seen(from_day = …, to_day = …)`: 넓힌 날 범위 `[from_day, to_day)`를 받아 개체 하나 = 행 하나(§3.4의 칸)를 낸다 |

**모으는 종류 (기본).** threat `src_ip`·`dst_ip`·`signature`, traffic `src_ip`(막은 조치 — 콘텐츠 상수 `blocked_action`과 같은 값)·`dst_port`(`allow`)·`app`.
목록에 없는 종류를 질의하면 빈 결과다(오류 아님). 목록은 콘텐츠(A)와 함께 고친다.

**값의 글자 표현(`entity_value`).** IP는 IPv4면 점 십진(`10.0.0.1` — 저장은 IPv4-mapped라 `::ffff:` 앞머리를 뗀다), IPv6면 ClickHouse
`toString(IPv6)`(소문자 축약, `2001:db8::1`). 수는 10진. 문자열은 레코드 값 그대로 — `ci` 필드(`app`)도 접지 않아 `HTTP`와 `http`는 다른 개체다.

**뷰의 칸** (`columns.json` `entity_seen.view_columns`):

| 칸 | 식 | 뜻 |
|---|---|---|
| 키 `tenant_id`·`site_id`·`device_type`·`device_id`·`category`·`entity_kind`·`entity_value`, `entity_ip`·`entity_port` | 그대로 | 테넌트 조건은 읽는 쪽이 바깥 `WHERE tenant_id = …`로 붙인다(키라 안으로 내려간다) |
| `entity_first_seen` | `day < to_day`인 **모든** 행의 `min(first_time)` | 기간 시작으로 자르지 않는다 — "이 기간에 처음" = 값 ≥ 기간 시작 |
| `entity_last_seen` | `from_day ≤ day < to_day`의 `max(last_time)` | |
| `entity_events` (Int64) | 같은 날들의 `sum(events)` | 경계 날은 그날 전체 |
| `entity_days` (Int32) | 같은 날들 가운데 행이 있는 날 수 | "드문 것" |
| (행의 존재) | `HAVING entity_events > 0` | 범위 안 날에 레코드가 없는 개체는 행이 없다 |

```sql
-- 지난 30일(오늘 포함)에 처음 본 threat 출발지 IP. 매개변수는 HTTP param_f·param_t로 보낸다.
SELECT entity_ip, min(entity_first_seen) AS first_seen
FROM entity_seen(from_day = {f:Date}, to_day = {t:Date})
WHERE tenant_id = 0 AND category = 'threat' AND entity_kind = 'src_ip'
GROUP BY entity_ip HAVING first_seen >= {from:DateTime64(6, 'UTC')} ORDER BY first_seen DESC LIMIT 100
```

- 읽기: 늘 뷰(또는 같은 GROUP BY)를 쓴다. 상태 표를 직접 읽으면 병합 전 행이 (키, 날)마다 여럿이다.
- **보관은 느슨하다.** 날 파티션이 지워지는 것은 TTL 병합 때다(`ttl_only_drop_parts`). 보관 기간보다 며칠 오래된 날이 남아 있을 수 있어,
  지평을 정확히 하려면 읽는 쪽이 `day >= today() - entity.retention_days`를 더한다(F13.md "H가 읽을 것").
- **원본 보관과 따로다.** traffic 원본(90일)이 지워져도 개체 표의 처음 본 날은 남는다(보관이 같으면 거의 같이 지워진다).

### 기존 DB 채우기 (한 번)

`create.sql`을 기존 DB에 돌리면 표·MV·뷰가 새로 생기지만 **MV는 그 뒤에 들어오는 레코드만** 모은다. 이미 쌓인 원본은 생성물
`entity-backfill.sql`로 한 번 옮긴다 — 종류마다 MV와 같은 SELECT에 두 조건을 더한 `INSERT … SELECT`다:
`recv_time < {before}`(MV가 이미 센 레코드를 두 번 세지 않게)와 `toDate(event_time) > today() − 보관일`(넣자마자 TTL이 지울 날은 옮기지 않는다).

**정확한 절차 (권장).** 저장 소비자를 멈추면 그동안 원본에 들어오는 행이 없어 경계가 정확하다(Journal이 쌓아 두므로 잃는 것이 없다).

1. store 소비자(ingest의 ClickHouse writer, 또는 server 소비자)를 멈춘다.
2. `create.sql`을 돌린다(개체 표·MV·뷰가 생긴다).
3. `entity-backfill.sql`을 `before` = 지금(UTC)으로 돌린다:
   `clickhouse-client --database clips_x --multiquery --param_before='2026-12-10 09:00:00' < schema/ddl/clickhouse/entity-backfill.sql`
   (HTTP는 문 하나씩, `param_before=` URL 매개변수.)
4. 소비자를 다시 시작한다.

**멈추지 않는 절차.** `before` = MV를 만든 시각(`SELECT metadata_modification_time FROM system.tables WHERE name = 'mv_entity_seen_daily_threat_src_ip'`).
그 시각 전에 받았지만 저장이 늦어 MV를 만든 뒤 들어간 레코드(그 순간의 소비자 지연분)는 두 번 센다 — 처음·마지막 시각은 그대로고 건수만 조금 많다.

- **다시 돌리지 않는다.** 건수가 두 번 더해진다. 잘못 돌렸으면 `TRUNCATE TABLE entity_seen_daily` 뒤 소비자를 멈추고 위 절차를 다시 한다.
- 비용: 원본 보관 범위(최대 90일)를 종류마다 한 번 훑는다(6번). 20k EPS 데이터에서 시간은 I가 잰다. 큰 DB면 종류·달마다 나눠 돌려도 된다
  (`AND event_time < …` 조건을 더해 겹치지 않게).
- 확인: `SELECT entity_kind, sum(events) FROM entity_seen_daily GROUP BY entity_kind`가 원본 건수(같은 조건)와 같다.
