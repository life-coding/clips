# spec/ir — 필터·집계 IR v0

> 상태: **v0** (작업 F4). S7(2026-12-09)에서 지표 `min`·`max`·`avg`를, S8(2026-12-09)에서 원천 `source: "attacks"`(§3.3)를 더했다 — 추가만이라 버전은 그대로 `v0`다(§9).
> 기준 문서: docs/architecture.md §5.2(Query Service 강제 사항), §6.2(S1 검색), §6.3(S2 통계), §13.1(Q1~Q12) · ADR-0008 · ADR-0009
> 쓰는 쪽: H(DSL 파서·`QueryEngine`), F(ClickHouseEngine), G(LuceneEngine), I(bench), J(PoC 콘솔). 단계 2의 realtime·forwarder도 같은 IR을 쓴다.

## 1. 설계 의도

사용자가 입력하는 **텍스트 DSL**과, 엔진이 실행하는 **IR(AST)** 을 분리한다.

```
사용자 입력(DSL 문자열)  ──파서(services/server/data-query, H 흐름)──▶  IR (이 디렉터리)
                                                               │
                                     ┌─────────────────────────┼─────────────────────────┐
                                     ▼                         ▼                         ▼
                            ClickHouseEngine (F)        LuceneEngine (G)       realtime 룰 / forwarder 필터 (단계 2)
```

| 규칙 | 이유 |
|---|---|
| **IR 하나를 검색·탐지 룰·전송 필터가 공유한다** | 같은 조건을 세 번 구현하지 않는다 (docs/architecture.md §5.2, §4.5, §4.6 ① Route) |
| **저장소 개념을 담지 않는다** | SQL·Lucene 문법·인덱스 이름·테이블 이름이 IR에 없어야 두 저장소를 같은 조건으로 비교할 수 있다 (§5.3) |
| **장비별 분기를 담지 않는다** | 장비 지식은 필드 이름과 값, 즉 콘텐츠로만 나타난다 (ADR-0009) |
| **시간 범위는 뺄 수 없다** | 스키마의 `required`로 강제한다 (§5.2) |
| **테넌트는 질의에 담지 않는다** | `tenant_id`·`site_id`는 실행 계층이 주입한다. 루트 스키마가 `additionalProperties: false`이므로 질의에 `tenant_id`를 넣으면 검증에서 거절된다 (ADR-0002, §5.2) |
| **DSL 문법은 여기서 정하지 않는다** | H1의 범위다. F4는 IR만 정한다 |

## 2. 파일

| 파일 | 내용 | 루트 문서인가 |
|---|---|---|
| [common.schema.json](common.schema.json) | `TimeRange`, `Literal`, `FieldName`, `Interval`, `Metric`, `Limit`, `Cursor` 등 공유 정의 | 아니다 (`$defs` 모음) |
| [filter.schema.json](filter.schema.json) | 필터 트리 한 노드. 루트가 곧 `FilterNode` | 아니다 (다른 두 문서가 품는다) |
| [query.schema.json](query.schema.json) | **검색 질의 전체.** `POST /api/v1/logs/search` 본문 | 그렇다 |
| [aggregation.schema.json](aggregation.schema.json) | **집계 질의 전체.** `POST /api/v1/stats/query` 본문 | 그렇다 |
| [examples/search/](examples/search) | `query.schema.json`에 맞는 예제 12개(q18: S8 원천 `attacks` 검색 — H15가, q24~q26: S15 무늬 연산 — H21이 구현과 함께 `pending-search/`에서 옮김) | |
| [examples/stats/](examples/stats) | `aggregation.schema.json`에 맞는 예제 19개(q13~q15: S7 `min`·`max`·`avg`와 카운터 레코드 — H14가, q16~q17: S8 원천 `attacks` — H15가, q19: S12 원천 `entities` — H18이, q20~q23: S13 `having`·`percentile`·공격 시계열 — H19가, q27: S15 정규식 — H21이 구현과 함께 `pending/`에서 옮김) | |
| [sources.json](sources.json) | 원천(`source`)마다 쓸 수 있는 필드·집계 종류·시간 칸. 지금은 `attacks`만(§3.3). `records`의 필드는 스키마 레지스트리가 소유한다(§6) | 아니다 (목록) |

- JSON Schema **draft 2020-12**.
- `$id` 네임스페이스(`https://clipsplatform.dev/spec/ir/v0/`)는 **임시값**이다. Java 패키지 루트와 함께 확정 후 일괄 변경한다(AGENTS.md §2). 파일 사이의 `$ref`는 상대 경로(`common.schema.json#/$defs/...`)이므로 네임스페이스가 바뀌어도 참조는 그대로다.
- `common.schema.json`은 작업 문서(F4 §2)의 파일 목록에 없던 **추가 파일**이다. 같은 정의를 세 파일에 복사하면 반드시 어긋나기 때문에 공유 `$defs`로 뺐다.

## 3. 의미 규칙

스키마가 **모양**을 정하고, 이 절이 **뜻**을 정한다. 엔진 구현(F·G)과 기준 구현(`InMemoryQueryEngine`, H)은 여기를 따른다.

| # | 규칙 |
|---|---|
| 3.1 | **값이 없는 필드에 대한 모든 비교는 거짓이다.** `eq`, `ne`, `lt`, `in`, `range`, `contains`, `starts_with`, `ends_with`, `wildcard`, `regex` 모두 그렇다. 3값 논리(NULL)를 쓰지 않는다 |
| 3.2 | 따라서 "없거나 다르다"는 `{"op":"not","node":{"op":"eq",...}}`로, "있고 다르다"는 `ne`로 표현한다. **`ne`와 `not`+`eq`는 다르다** |
| 3.3 | `exists`는 Journal 레코드에 그 `Field`가 담겼는지와 같은 뜻이다(spec/journal/README.md §2: 값이 없는 필드는 담지 않는다) |
| 3.4 | 시간 범위는 **반열린 구간 `[from, to)`** 다. `range`의 기본 경계도 같다(`include_from: true`, `include_to: false`) |
| 3.5 | `contains`·`starts_with`는 **와일드카드를 해석하지 않는다.** 값을 그대로 찾는다. 사용자가 입력한 `*`를 이 연산으로 바꾸는 일은 DSL 파서(H)가 한다 |
| 3.6 | `contains`·`starts_with`의 대소문자 규칙은 노드의 `case_sensitive`가 정하고 기본은 **대소문자 구분 없음**(`case_sensitive: false`)이다. 그 밖의 문자열 비교(`eq`·`ne`·`in`, 순서 비교, `range`)와 집계 차원은 **필드의 collation**을 따른다 — 3.13~3.18 (I3 결정, S4에서 순서 비교·집계까지 명확화) |
| 3.7 | `ip` 리터럴의 `eq`는 **주소 완전 일치**다. IPv4와 IPv6는 서로 같지 않다(IPv4-mapped IPv6를 같다고 보지 않는다) |
| 3.8 | 시계열 버킷 경계는 **UTC 기준으로 `interval`에 맞춰 내림**한다(`time_zone`이 없을 때 — 3.8a). **비어 있는 버킷은 돌려주지 않는다**. 0으로 채우는 일은 호출자(J)가 한다 |
| 3.8a | **버킷 시간대 (FX12).** `time_series.time_zone`(IANA 이름)이 있으면 버킷이 **그 시간대의 자정**에서 시작한다. 행 시각 t가 든 그 시간대 날짜를 D, D의 자정(그날 처음 있는 순간)을 M(D)라 할 때 — 간격 단위 `d`(n일): 버킷 = M(D′), D′ = 1970-01-01부터 센 D의 날짜 번호를 n의 배수로 내림한 날. 단위 `s`·`m`·`h`: 버킷 = M(D) + ⌊(t − M(D)) ÷ interval⌋ × interval이고, interval은 86400초를 나눠떨어뜨려야 한다(4.21). 버킷은 날을 넘지 않는다 — 여름 시간으로 23·25시간인 날은 그날 마지막 버킷이 짧다. `bucket_start`는 지금처럼 버킷 시작 순간의 RFC 3339 UTC다(§5). `UTC`를 주면 생략과 결과가 같다. **롤업:** 롤업 단위 r로 답하려면 모든 버킷 경계가 r의 배수여야 한다 — interval이 r의 배수이고, 기간 안 그 시간대의 UTC 오프셋이 모두 r의 배수일 때만 그 롤업을 쓴다(Asia/Seoul +09:00 → 1h 롤업은 되고 1d 롤업은 안 된다). 아니면 더 잘은 롤업이나 원본으로 답한다(조용히 UTC 날로 답하지 않는다) |
| 3.9 | `sort`를 생략한 검색은 `[{"field":"event_time","order":"desc"}]`와 같다 |
| 3.10 | 커서는 **불투명**하다. 커서를 만든 질의와 `time_range`·`filter`·`sort`가 다르면 엔진은 거절한다 |
| 3.11 | `limit`은 질의가 요청하는 상한이다. 실행 계층은 더 낮은 자기 상한을 적용할 수 있고, 그러면 응답 `meta.truncated`를 세운다 |
| 3.12 | `$comment`는 사람이 읽는 설명이다. 엔진은 **무시한다** |
| 3.13 | **비교 키.** 문자열 계열 값(`string`, `string[]`의 원소, `country`)은 비교 키 `k(v)`로 비교한다. `k(v)` = 필드에 `normalize`가 있으면 먼저 적용(`upper_ascii`), 그다음 collation이 `ci`면 소문자로 접는다. `cs`면 접지 않는다. 리터럴에도 같은 `k`를 적용한다. collation·normalize의 원천은 스키마 field-index(`collation`, `normalize`)이고, 레지스트리에 없는 이름이나 `n/a` 필드에 온 문자열 값은 타입 기본값(`string` → `ci`, `country` → `cs` + `upper_ascii`)을 쓴다 |
| 3.14 | `eq`·`ne`·`in`: `k(저장 값) = k(리터럴)`이면 같다. 목록 필드는 원소마다 같은 규칙이다 |
| 3.15 | **순서 비교**(`lt`·`lte`·`gt`·`gte`, `range`)도 비교 키로 한다: `k(저장 값)`과 `k(리터럴)`을 **유니코드 코드 포인트 순서**(= UTF-8 바이트 순서)로 비교한다. UTF-16 코드 단위 순서(Java `String.compareTo`)가 아니다 |
| 3.16 | **집계 차원**(`top_n.field`, `group_by.fields`, `time_series.group_by`)은 비교 키가 같은 값을 **한 그룹으로 묶는다.** `ci` 필드에서 `Allow`·`allow`·`ALLOW`는 한 행이다. 지표는 묶인 그룹 전체로 계산한다. 목록 필드(`string[]`·`int64[]`)는 차원이 될 수 없다(4.15, S11-IA — 전에는 "원소마다 묶는다"였다). 묶기는 `limit`·정렬을 적용하기 **전에** 끝나야 한다 |
| 3.17 | 묶인 그룹의 **대표값**(결과 행의 차원 칸에 돌려주는 값)은 그룹에 속한 값들에 `normalize`를 적용한 것 중 **코드 포인트 순서로 가장 작은 값**이다. `Allow`·`allow`가 섞였으면 `Allow`. 대표값은 항상 데이터에 실제로 있던 철자(정규화 필드는 정규화된 철자)다. 집계 결과를 차원으로 정렬하면 대표값의 코드 포인트 순서다 |
| 3.18 | `distinct_count`는 문자열 계열 필드에서 **서로 다른 비교 키의 수**를 센다. `ci` 필드의 `Allow`·`allow`는 하나다. 근사(`approximate`)여도 키 위에서 근사한다 |
| 3.19 | 검색의 `sort`는 collation을 따르지 않는다. 문자열 필드는 **저장된 원래 값의 코드 포인트 순서**로 정렬한다. 커서도 원래 값 기준이다 |

### 3.1 collation 결정의 이유와 엔진 영향 (I3 마무리, S4)

H5가 `eq`·`ne`·`in`을 collation에 맞췄고(기준 구현과 Lucene), 순서 비교와 집계는 "문자 코드 순서,
대소문자가 다르면 다른 값"으로 남아 있었다. 3.15~3.19가 그 빈칸을 닫는다.

**순서 비교가 collation을 따르는 이유(3.15).** 같은 필드에서 `eq`와 순서 비교가 다른 규칙을 쓰면
`user >= "alice" AND user <= "alice"`가 `user eq "alice"`와 다른 결과를 낸다. ci가 생긴 이유(장비가
`Alice`/`alice`를 섞어 보낸다)는 범위 조건에도 그대로 해당한다. 코드 포인트 순서를 고른 이유: ClickHouse의
문자열 비교와 Lucene의 `BytesRef` 비교가 UTF-8 바이트 순서이고, 그것이 코드 포인트 순서와 같다. 두 저장소가
추가 비용 없이 같은 답을 낸다. 기준 구현(Java)만 `compareTo`(UTF-16 순서)를 피하면 된다 — 둘은 보조 평면
글자와 U+E000~U+FFFF 사이에서만 갈린다.

**집계가 묶는 이유(3.16).** 화면은 Top-N 행을 눌러 그 값으로 검색한다(`eq`). 묶지 않으면 Top-N은
`Allow` 3건·`allow` 5건 두 행을 보이는데, 어느 행을 눌러도 검색은 8건이다. 같은 숫자가 화면마다 달라진다.
또 Top-N 순위가 장비의 표기 습관에 따라 쪼개져서(5건짜리 두 행이 10건짜리 하나보다 아래) 순위 자체가 틀어진다.
`distinct_count`(3.18)도 같은 이유다 — `eq`로 구분할 수 없는 값을 따로 세면 "고유값"이 아니다.

**대표값이 "가장 작은 원래 값"인 이유(3.17).** 후보는 셋이었다.

| 후보 | 버린 이유 / 고른 이유 |
|---|---|
| 처음 만난 값 | 엔진마다, 실행마다 훑는 순서가 달라 결과가 흔들린다. `POST /api/v1/query/compare`의 행 비교(`compare_mode: rows`)가 거짓 불일치를 낸다 |
| 비교 키(소문자) | 데이터에 없던 철자를 보여 준다(장비는 `Block_All`을 보냈는데 화면은 `block_all`). 로그 제품에서 원본과 다른 글자를 보이면 신뢰를 잃는다 |
| **정규화 뒤 코드 포인트 최소값** | 결정적이고(엔진·실행과 무관), 항상 실제로 있던 철자이며, 모든 엔진이 싸게 계산한다(ClickHouse `min`, Lucene은 정렬된 ordinal의 첫 값, 기준 구현은 비교 한 번). `k(대표값)`이 그룹 키이므로 이 값으로 다시 검색하면 같은 그룹이 나온다 |

**대표값을 정하는 범위 — 표는 행, 시계열은 계열(3.17 명확화).** "그룹"이 무엇이냐에 따라 범위가 다르다.

| 집계 | 대표값의 범위 | 뜻 |
|---|---|---|
| `top_n`, `group_by` (표 결과) | **결과 행 하나** | 그 행(차원 키 조합)에 속한 값들의 정규화 값 중 코드 포인트 최소. 다차원 `group_by`에서 같은 키가 행마다 다른 철자일 수 있다(행마다 그룹이 다르므로) |
| `time_series`의 `group_by` | **계열 하나** | 계열 = `group_by` 차원 키의 조합. 차원마다, 질의 결과 전체(모든 버킷)에서 그 계열에 속한 값들의 정규화 값 중 코드 포인트 최소. **그 계열의 모든 버킷 행에 같은 값**을 쓴다 |

시계열을 계열 단위로 고정하는 이유: 화면은 차원 칸의 값으로 계열을 가른다. 버킷마다 대표를 정하면 한 계열이
버킷에 따라 `allow`·`Allow`로 바뀌어 차트가 한 계열을 여러 계열로 그린다. 표 결과는 행이 곧 그룹이라 그런 문제가
없다. 계열 단위 대표값도 결정적이고(엔진·실행과 무관) 실제로 있던 철자다. `time_series.limit`(상위 계열)은 지금처럼
계열 키로 고른다 — 대표값은 고른 뒤 표시하는 값일 뿐 순위에 영향을 주지 않는다. 엔진 구현 예: ClickHouse는 계열 키별
`min(col)`을 창 함수나 하위 질의로 구해 붙이고, Lucene·기준 구현은 계열 키별 최소값을 따로 모은 뒤 행에 채운다.

**검색 정렬이 따르지 않는 이유(3.19).** 정렬은 거르기가 아니라 표시다. 정렬 키를 비교 키로 바꾸면
Lucene은 정렬용 doc values를 하나 더 두어야 하고 ClickHouse는 `ORDER BY lowerUTF8(...)`로 정렬 순서를
쓰지 못한다. 커서(4.6, spec/interfaces/query-engine.md)도 원래 값으로 이어 읽는다. 지금 세 구현이 이미
원래 값으로 정렬하므로 이 행은 현재 동작을 계약으로 적은 것이다.

**엔진 구현자에게 미치는 영향.**

| 엔진 | 이미 맞는 것 | 해야 할 것 |
|---|---|---|
| InMemory (기준, H) | `eq`·`ne`·`in` (`StringEquality.key`, H5) | 순서 비교를 `k`로, 코드 포인트 순서로(`String.compareTo` 금지). 집계 차원을 `k`로 묶고 대표값 = 정규화 값의 코드 포인트 최소. `distinct_count`를 `k`로. 검색 정렬도 코드 포인트 순서 |
| ClickHouse (F) | 없음 (H5 남은 문제: `eq`·`ne`·`in`도 아직 구분) | 리터럴의 `k`는 server(Java)가 계산해 넘기고, 컬럼 쪽은 `lowerUTF8(col)`(ci)로 비교한다. 순서 비교도 `lowerUTF8(col) >= '<k>'`. 집계는 `GROUP BY lowerUTF8(col)` + 대표값 `min(col)`. `distinct_count`는 `uniq(lowerUTF8(col))`(근사) / `uniqExact`. 롤업 테이블이 원래 값을 차원으로 가지면 질의 때 `lowerUTF8`로 다시 묶어 합산하고 `min`을 대표로 쓴다. 롤업의 고유값 상태(HLL)가 원래 값으로 만들어졌으면 ci 필드의 `distinct_count`에 쓸 수 없다 — 원본에서 세거나 상태를 키로 만든다. 컬럼 위의 skip 인덱스는 `lowerUTF8(col)` 조건에 쓰이지 않으므로 필요하면 키를 담은 MATERIALIZED 컬럼을 둔다. `country`는 저장 전에 정규화되어(`upper_ascii`) 있으므로 `cs`인 그대로 비교한다 |
| Lucene (G) | `eq`·`ne`·`in` (`eq.` 키 필드, H5) | 순서 비교는 `eq.` 키 필드에 `TermRangeQuery`(키 필드가 없는 `cs`·정규화 없음 필드는 원래 값 필드). `BytesRef` 순서가 곧 코드 포인트 순서다. 집계는 원래 값(`s.`) ordinal로 모은 뒤 `k(원래 값)`으로 **합쳐서** 대표값 = 가장 작은 원래 값, 그다음 `limit`을 적용한다(키는 원래 값의 함수라 사후 합치기가 정확하다). 또는 키 필드에 doc values를 두고 바로 묶는다. `distinct_count`도 원래 값을 키로 접은 뒤 센다 |

세 엔진이 ASCII 범위에서는 같은 키를 만든다. ASCII 밖에서 소문자 접기 규칙이 엔진마다 다를 수 있는 문제
(ClickHouse `lowerUTF8`와 Java `toLowerCase(Locale.ROOT)`)는 미결정 **I10**이다.

### 3.2 지표 `min`·`max`·`avg` (S7)

> 쉬운 요약: "가장 작은 값·가장 큰 값·평균"을 구하는 지표다. DDoS 공격의 시작·끝 시각(`min`·`max(event_time)`),
> 공격 속도의 최고치(`max(rate)`), 장비 CPU 평균·최고(`avg`·`max(cpu_usage)`)에 쓴다
> ([보안 콘텐츠 명세](../../docs/spec/security-content.md) §5.2 G3).

| # | 규칙 |
|---|---|
| 3.20 | **필드 타입.** `min`·`max`는 순서가 있는 수·시각 타입에만 쓴다: `int32`·`int64`·`double`·`timestamp`. `avg`는 수 타입에만: `int32`·`int64`·`double`. 그 밖의 타입(`string`·`country`·`ip`·`bool`, 목록 `string[]`·`int64[]`)은 실행 전에 거절한다(§4 4.11). 문자열의 최소·최대가 필요하면 `top_n`의 `order: asc`나 검색 정렬을 쓴다 — 문자열 순서는 collation(3.15)이 끼어들어 엔진마다 값이 어긋나기 쉽다 |
| 3.21 | **값이 없는 레코드는 빼고 계산한다.** 그 필드를 담지 않은 레코드(3.3)는 `min`·`max`·`avg`의 입력이 아니다. 0으로 보지 않는다. `avg` = (값이 있는 레코드의 합) ÷ (값이 있는 레코드 수) |
| 3.22 | **입력 값이 하나도 없으면 `null`이다.** 결과 행(그룹·버킷)이 있어도 그 안에 필드 값이 하나도 없으면 `min`·`max`·`avg` 칸은 `null`이다. 0이 아니다(0은 "값이 0이었다"는 뜻이라 섞이면 차트가 거짓을 그린다). 비어 있는 시계열 버킷은 지금처럼 행 자체가 없다(3.8). `sum`의 빈 입력 규칙은 v0 그대로 두고 여기서 바꾸지 않는다 |
| 3.23 | **결과 타입.** `min`·`max`는 필드의 선언 타입 그대로다(`int32`·`int64` → JSON 정수, `double` → JSON 수, `timestamp` → RFC 3339 UTC 문자열, 마이크로초까지). `avg`는 언제나 `double`이다(정수 필드여도). 결과 컬럼의 `type`(data-query.yaml `StatsColumn.type`)도 이대로 적는다 |
| 3.24 | **`double`의 NaN은 없는 값으로 본다**(3.21). Journal에는 NaN이 들어오지 않는 것이 원칙이지만(ingest의 수 변환), 들어와도 엔진마다 NaN 순서 규칙이 달라 결과가 갈리므로 계약으로 막는다. ±무한대는 보통 값처럼 비교한다 |
| 3.25 | **정밀도.** `min`·`max`는 정확한 값이다(근사 없음, `approximate`를 받지 않는다). `avg`는 부동소수 나눗셈이라 엔진마다 마지막 자리가 다를 수 있다 — 엔진 비교(`POST /api/v1/query/compare`)는 `avg` 칸을 상대 오차 1e-9 안에서 같다고 본다. 정수 합이 `int64`를 넘을 수 있으면 엔진은 넓은 정수나 `double`로 더한다(넘침으로 부호가 뒤집힌 평균을 돌려주지 않는다) |
| 3.26 | **정렬과 `null`.** 지표로 정렬할 때(`top_n.metric`, `group_by.sort`, `time_series.limit`의 첫 지표) `null`인 행은 `asc`·`desc` 어느 쪽이든 **맨 뒤**다. 그래서 `top_n`의 `limit`은 값이 있는 그룹을 먼저 채운다 |
| 3.27 | **레코드 최댓값과 "최고 속도"는 다르다.** `max(bytes)`는 레코드 한 건의 최댓값이다. 카운터 레코드(`metrics` 카테고리, 한 구간의 양)에서 "최고 bps"는 *버킷마다 `sum(bytes)`를 구한 뒤 그중 최대*인 2단 집계이고, IR v0에는 없다. 화면은 `time_series(sum(bytes))` 결과에서 최대 버킷을 고른다(bps = `sum_bytes × 8 ÷ 버킷 초`). 장비가 이미 계산해 보낸 순간 속도 칸(`rate` 등)에는 `max`를 바로 쓴다 |
| 3.28 | **시각 지표.** `min(event_time)`·`max(event_time)`은 그룹 안 처음·마지막 발생 시각이다(예: `attack_id`별 공격 시작·끝 — 예제 q13). `recv_time`도 같다. 지속 시간(끝 − 시작)은 IR에 없다 — 화면이 두 칸을 뺀다 |

**롤업과의 호환 (3.29).** Dashboard·Monitor 위젯은 롤업에서 답한다(보안 콘텐츠 SC-N1). 롤업은 미리 묶어 둔
*상태*만 가지므로, 지표마다 필요한 상태가 롤업에 있을 때만 그 롤업으로 답할 수 있다.

| 지표 | 롤업에 있어야 할 상태 | 더 굵은 버킷(1m → 1h)으로 합치는 법 | 비고 |
|---|---|---|---|
| `count` | 건수 | 더한다 | v0 그대로 |
| `sum(f)` | `f`의 합 | 더한다 | v0 그대로(`rollup.<이름>.sums`) |
| `distinct_count(f)` | `f`의 고유값 상태(HLL 등) | 상태를 합친다 | v0 그대로. ci 필드 주의는 §3.1 |
| `min(f)` / `max(f)` | `f`의 최솟값 / 최댓값 상태 (ClickHouse `SimpleAggregateFunction(min, …)`·`SimpleAggregateFunction(max, …)`) | 최솟값들의 최소 / 최댓값들의 최대 | 정확하다. **새 상태** — F11이 `counter` 롤업 등에 더한다 |
| `avg(f)` | `f`의 합 **과** `f`의 값 있는 레코드 수(`count(f)`, NULL 제외) — 또는 둘을 담은 `avgState` | 합끼리·수끼리 더한 뒤 나눈다 | **평균들의 평균을 내지 않는다**(버킷마다 레코드 수가 다르면 틀린다). **전체 건수로 나누지 않는다**(값이 없는 레코드가 평균을 낮춘다, 3.21). 그래서 `sums`만 있는 v0 롤업으로는 답할 수 없다 |
| `min`/`max(event_time)`·`(recv_time)` | – | – | 롤업은 버킷 시작 시각만 가진다. 버킷 정밀도로 답하면 틀린 값이 되므로 **원본에서 답한다** |

- 질의의 지표 중 **하나라도** 쓸 롤업에 상태가 없으면 엔진은 그 질의 전체를 **원본에서** 답한다(롤업 값으로 근사하지 않는다).
  원본에서 답할 수 없는 설정이면 `unsupported-capability`로 거절한다. 어느 쪽인지는 응답 `meta.from_rollup`이 알린다.
- 롤업 차원·상태 목록은 저장소 설정(`schema/ddl/clickhouse/storage.properties`, F 흐름)이 소유한다. IR은 "어떤 상태가 있어야 하는가"만 정한다.
- 엔진의 기존 집계 규칙(필터·차원·버킷)은 그대로다. 위 표는 **지표 칸만** 바꾼다.

### 3.3 원천 `attacks` — 공격 단위 행 (S8)

> 쉬운 요약: DDoS 공격은 시작·계속·끝 로그가 따로 온다. `source: "attacks"`로 질의하면 로그 대신 **공격 하나 = 행 하나**
> (처음·마지막 시각, 존, 최고 속도, 본 단계, 진행 중인지)를 읽는다. "진행 중인 공격만"은 `attack_state = open` 조건 하나다.
> 보안 콘텐츠 SC-R8(공격 단위 한 행)·CT-Q1(진행 중 고르기)의 IR 쪽 답이다(F11 결정 필요 1, lead 결정 (a)).

루트 속성 `source`(`common.schema.json` `Source`)가 질의가 읽는 행의 종류를 정한다. 생략하면 `records`(v0 그대로)다.

**행과 필드.** 행 하나 = 장비 하나 안의 `attack_id` 하나(키 `device_type`·`device_id`·`attack_id`, 테넌트·site는 실행 계층이
주입한다). 원천 레코드는 `ddos` 카테고리에서 `attack_id`가 비어 있지 않은 레코드다. 필드 목록은 [sources.json](sources.json)이 기계가
읽는 원본이다.

| 필드 | 타입 | 뜻 (공격의 모든 원천 레코드에 대해) | 레코드 필드와의 관계 |
|---|---|---|---|
| `device_type` | int32 | 장비 유형 코드 | 공통 필드 그대로 |
| `device_id` | int64 | 장비 ID | 공통 필드 그대로 |
| `attack_id` | string (`cs`) | 공격 식별자 | ddos `attack_id` 그대로 |
| `zone` | string (`ci`) | 방어 존. 레코드들의 `zone` 값 중 코드 포인트 최대(보통 값이 하나다). 없으면 값 없음 | ddos `zone` 그대로 |
| `attack_started_at` | timestamp | `min(event_time)` | 새 이름 |
| `attack_last_seen` | timestamp | `max(event_time)` | 새 이름 |
| `attack_peak_rate` | int64 | `max(rate ∪ 연결된 threat_rate)` — 아래 "연결된 탐지 레코드"(S9). 둘 다 없으면 값 없음 | 새 이름 (ddos `rate`·threat `threat_rate`의 최고치) |
| `attack_phases` | string[] | 본 `attack_phase` 라벨(`start`·`continue`·`end`·`unknown`), 중복 없이 enum 순서. 라벨과 정확히 같은 값만 센다 | 새 이름 |
| `attack_phase_count` | int32 | `attack_phases`의 원소 수(0~4) | 새 이름 |
| `attack_state` | string (`ci`) | `end`를 봤으면 `closed`, 아니면 `open` | 새 이름 |
| `attack_events` | int64 | 원천 레코드 수 | 새 이름 |

**연결된 탐지 레코드 — `attack_peak_rate`만 (S9).** DPX는 공격 시작·종료 로그(3170·3171, ddos)에 속도 칸이 없고, 공격 속도는
탐지 로그(dpxIps 3020, threat)의 `threat_rate`에만 있다(schema A14b). 그래서 최고 속도는 원천 레코드에 더해 **연결된 탐지 레코드**에서도 구한다.

| 규칙 | 내용 |
|---|---|
| 연결 | threat 레코드의 `device_type`·`device_id`가 행의 키와 같고 `threat_attack_id`가 행의 `attack_id`와 **글자 그대로** 같다(`attack_id`와 같은 `cs`). 테넌트·site도 같아야 한다 |
| 쓰는 칸 | `threat_rate`만. `attack_peak_rate = max(원천 레코드의 rate, 연결된 레코드의 threat_rate)`, 값이 있는 것만으로. 다른 칸(`attack_started_at`·`attack_last_seen`·`zone`·`attack_phases`·`attack_state`·`attack_events`)은 **원천 레코드(ddos)만**으로 계산한다 |
| 행을 만들지 않는다 | 원천 레코드가 하나도 없는 `threat_attack_id`(시작·종료 로그를 못 받은 공격)는 행이 없다. 행의 존재·시간 겹침은 위 시간 뜻 그대로다 |
| 시간 | 연결된 레코드도 기간으로 자르지 않는다 — 행 값은 공격 전체의 값이다. 연결된 레코드의 `event_time`이 공격의 `[attack_started_at, attack_last_seen]` 밖이어도 센다(장비가 탐지 로그를 시작 로그보다 먼저 보낼 수 있다) |
| 고른 이유 | 공격 행의 최고치(SC-R8 "최고치", A-DD3·R-W3 표)가 이것 말고는 늘 비어 있다. 탐지 로그는 같은 공격 ID를 이미 갖고 있어(A12) 새 키가 필요 없다. 다른 칸까지 탐지 로그로 넓히면 "공격 = 시작·종료 로그로 이은 것"이라는 행의 정의와 진행 중 판정이 흔들리므로 최고치 하나만 넓힌다 |

**이름 규칙 — 뜻이 같으면 그 이름, 아니면 `attack_` 접두어.** 고른 이유:

| 후보 | 판단 |
|---|---|
| 모든 칸에 접두어(`attack.zone` 등) | 버렸다. 공격 행의 `attack_id`·`zone`·`device_id`는 레코드의 같은 이름 필드와 **값과 뜻이 같다.** 같은 이름이면 드릴다운(`pass` `attack_id → attack_id`)·화면 인자·장비 고르개(`device_id`)·화면 `device_types`가 원천을 가리지 않고 그대로 붙는다. 이름을 바꾸면 콘텐츠가 원천마다 다른 이름을 적어야 한다 |
| 모든 칸을 뷰 칸 이름 그대로(`started_at`, `phases`, `peak_rate`) | 버렸다. 짧은 일반 이름은 레코드 필드 이름 공간과 겹칠 수 있고(레지스트리는 A가 키운다), 그러면 한 이름이 원천에 따라 다른 뜻이 된다. 저장소 칸 이름이 IR에 새는 것이기도 하다(§1 "저장소 개념을 담지 않는다") |
| **같은 뜻은 같은 이름, 공격 단위에만 있는 칸은 `attack_` + 이름 (고름)** | 어떤 이름도 원천에 따라 뜻이 바뀌지 않는다 — 검사기는 이름 하나로 타입을 안다. `attack_` 이름은 지금 레지스트리에 없고, 검증기(`spec/verify` S8)가 **레지스트리에 없음**과 재사용 칸의 **타입 일치**를 지킨다. 레지스트리가 나중에 `attack_` 이름을 쓰려면 이 검사에 걸린다 |

**시간 뜻 — 기간과 겹치는 공격.** `time_range [from, to)`는 `attack_started_at < to AND attack_last_seen >= from`이다. 기간 안에
레코드가 하나도 없어도 기간을 가로지른 공격은 나온다(예: 어제 시작해 지금 진행 중인 공격이 "지난 1시간"에 나온다). 행의 값(`attack_started_at`
등)은 **기간으로 자르지 않은** 공격 전체의 값이다. `time_range.field`는 생략하거나 `event_time`이어야 한다(`recv_time`은 4.12로 거절) — 두 칸이
`event_time`에서 나오기 때문이다.

**쓸 수 있는 연산.**

| 항목 | 규칙 |
|---|---|
| 필터 | 모든 `op`. §3 3.1~3.19 그대로(값 없는 필드 비교는 거짓, collation은 위 표). `attack_phases`는 목록 필드 규칙(원소마다). **`attack_phases`는 필터와 검색 `fields`에만** 쓴다 — 차원·정렬 키·지표 필드는 4.15로 거절(sources.json `filter_only`) |
| 집계 `kind` | `count`·`distinct_count`·`top_n`·`group_by`·**`time_series`(S13 — 아래 "시계열")** |
| 지표 | `count`·`distinct_count`·`sum`·`min`·`max`·`avg`를 필드 타입 규칙(3.20) 그대로. 공격 하나가 행 하나라 `count` = 공격 수다 |
| 검색 | `sort`·`fields`·커서 그대로. `sort`를 생략하면 `[{"field":"attack_started_at","order":"desc"}]`(3.9 대신). 커서가 결정적이도록 엔진은 키(`device_type`·`device_id`·`attack_id`)를 tiebreaker로 붙인다. 행의 `fields`에는 투영과 무관하게 `attack_started_at`·`attack_last_seen`이 늘 들어 있고(data-query.yaml `LogRow`), `raw`는 `null`이다 |
| 롤업 | 쓰지 않는다. 응답 `meta.from_rollup`은 비어 있다(공격 행 자체가 이미 모은 값이다) |
| 기본 범위 | A11의 기본 범위(카테고리 조건이 없으면 `metrics` 제외)는 `records`에만 해당한다 |

**시계열 (S13) — 버킷 = 공격 시작 시각.** `time_series`에서 공격 행은 `attack_started_at`이 든 버킷 **하나에만** 들어간다.
그래서 시계열의 기간 뜻만 다르다: 행은 `attack_started_at ∈ [from, to)`인 공격이다(겹침이 아니라 **시작**). 버킷 값 = 그 버킷에 시작한 공격들의
지표(`count` = 시작한 공격 수, `max(attack_peak_rate)` = 그 공격들의 최고 속도). `group_by`·`limit`·빈 버킷 규칙(3.8)은 레코드 시계열과 같다.

| 후보 | 판단 |
|---|---|
| **(a) 시작 시각 버킷 (고름)** | 공격 하나가 행 하나·버킷 하나라 버킷 합 = 기간의 시작 공격 수 — `sum`·`count`가 기간 값과 맞는다(기준선·`reduce`와도 맞는다). DL6 "월별 공격 추세"·VA1 히트맵(공격 시작 요일×시)이 바로 쓴다 |
| (b) 겹친 버킷마다(진행 중이던 공격 수) | 뒤로 미룸. 한 공격이 여러 버킷에 들어가 버킷 합 ≠ 공격 수, `max(attack_peak_rate)`가 공격 전체 값이라 버킷마다 같은 최고치가 반복된다(그 버킷의 속도가 아니다). "동시 진행 공격 수"가 필요해지면 `time_series`에 선택 속성(예: `bucket_by: overlap`)으로 **추가**한다 |

화면 주의: 시작 시각 시계열에서는 "지난 1시간" 화면에 어제 시작해 진행 중인 공격이 **없다** — 진행 중 숫자·띠는 지금처럼 `count`/검색(겹침 뜻)을 쓴다.

**엔진.**

| 엔진 | 지원 | 구현 메모 |
|---|---|---|
| 기준 구현 InMemory (H) | **반드시.** 뜻의 기준이다(query-engine.md §6.1) | 가진 레코드 전체(기간으로 자르지 않음)에서 키별로 위 표를 계산한 뒤 시간 겹침·필터·집계를 적용한다. `attack_peak_rate`는 연결된 threat 레코드의 `threat_rate`까지(S9 — H 후속) |
| ClickHouse (H, `data-store-clickhouse`) | **반드시** | F11의 뷰 `ddos_attacks`를 읽는다: `started_at`→`attack_started_at`, `last_seen`→`attack_last_seen`, `peak_rate`→`attack_peak_rate`, `phases`→`attack_phase_count`, `phase_bits`→`attack_phases`(비트 1·2·4·8 = enum 순서), `events`→`attack_events`. 칸 대응은 엔진 안에 두고 IR에 내보내지 않는다. S9: 상태 표 `ddos_attack_state`의 `peak_rate`가 `log_threat`의 `threat_rate`도 모아야 한다(`threat_attack_id`가 빈 값이 아닌 행을 키 `device_type`·`device_id`·`threat_attack_id`로 넣는 MV 하나 — F 후속). 그 MV는 행 존재·시각·단계·레코드 수에 영향을 주지 않아야 한다(위 "연결된 탐지 레코드") |
| Lucene (G) | 선택. 못 하면 `capabilities().sources`에 `attacks`를 넣지 않고 실행 때 `unsupported-capability`로 거절한다(4.10) | 엔진 비교(`POST /api/v1/query/compare`)는 두 엔진이 모두 지원할 때만 의미가 있다 |

- 상태가 저장소에서 언제 생기는지(보관 기간, 기존 DB 채우기)는 저장소가 정한다(schema/ddl/clickhouse/README.md §7). 공격의 보관은
  마지막 레코드 시각 기준이라 원본(ddos)보다 오래 남을 수 있다 — 같은 시각 범위에서 원본 레코드가 지워진 뒤에도 공격 행은 남아 있을 수 있다.
- "응답 없음"(끝 로그를 잃은 공격) 판정은 하지 않는다. 화면이 `attack_last_seen`의 나이로 보인다(F11 결정 — 결과가 질의 시각에 따라 달라지지 않게).

### 3.4 원천 `entities` — 개체 단위 행 (S12)

> 쉬운 요약: "지난 30일에 한 번도 없던 출발지 IP가 오늘 나왔다"를 원본 30일을 매번 훑지 않고 답한다. 저장소가 IP·포트·앱 같은 값마다
> **날마다 건수와 처음·마지막 시각**을 모아 두고(F13), `source: "entities"`로 질의하면 **개체 하나 = 행 하나**를 읽는다.
> 값 종류가 적은 필드(공격명·존 쌍·국가)는 이 원천 없이 레코드 집계 `min(event_time)` + 되돌아보기 기간으로 된다(spec/content/README.md §4.29) —
> security-content-v2 SC2-D4 (c).

**행과 키.** 행 하나 = 장비 하나 안의 (카테고리, 개체 종류, 값) 하나. 키 `device_type`·`device_id`·`category`·`entity_kind`·`entity_value`
(테넌트·site는 실행 계층이 주입). 필드 목록은 [sources.json](sources.json) `entities`가 기계가 읽는 원본이다.

| 필드 | 타입 | 뜻 |
|---|---|---|
| `device_type`·`device_id`·`category` | 레코드 필드 그대로 | 키의 일부 |
| `entity_kind` | string (`cs`) | **값을 읽은 레코드 필드 이름**(`src_ip`·`dst_ip`·`dst_port`·`app`·`signature` …). 장비 이름·모듈이 아니라 필드 이름이라 장비 분기가 없다(ADR-0009) |
| `entity_value` | string (`cs`) | 값의 정규 글자 표현 — IP 정규 표기(IPv4 점 십진, IPv6 RFC 5952 소문자), 수 10진, 문자열은 레코드 값 그대로(`ci` 필드도 접지 않는다) |
| `entity_ip` | ip | 레코드 필드 타입이 `ip`인 종류면 그 IP, 아니면 값 없음 — IP 조건(`eq`·`in`)·드릴다운·개체 사전(spec/content §4.19)에 쓴다 |
| `entity_port` | int32 | 필드 이름이 `_port`로 끝나고 타입이 `int32`인 종류면 그 값, 아니면 값 없음 |
| `entity_first_seen` | timestamp | 보관 중인 날 가운데 **기간 끝(`to`)보다 이른 날들**의 `min(event_time)` — 기간 시작으로 자르지 않는다 |
| `entity_last_seen` | timestamp | 기간과 겹친 날들의 `max(event_time)` |
| `entity_events` | int64 | 기간과 겹친 날들의 레코드 수 합 |
| `entity_days` | int32 | 기간과 겹친 날 가운데 레코드가 있던 날 수 |

**시간 뜻 — 날 단위.** 저장 단위가 UTC 하루라서 `time_range [from, to)`는 **날 단위로 넓혀** 읽는다: 행은 [⌊from⌋날, ⌈to⌉날)과 겹친 날에
레코드가 하나라도 있는 개체다. `entity_events`·`entity_days`·`entity_last_seen`은 그 날들로 계산하고, `entity_first_seen`만 `to` 이전의 보관된
모든 날로 계산한다. 그래서:

| 질문 | 질의 |
|---|---|
| 이 기간에 **처음** 본 출발지 IP | `entity_kind eq "src_ip"`, `group_by(entity_ip)` + `min(entity_first_seen)` 늦은 순 → 그 값 ≥ `from`인 행([예제 q19](examples/stats/q19-entities-new-sources.json)). 화면은 받은 행 조건 `within_range`로 고른다(spec/content §4.29). **필터에 `entity_first_seen gte from`을 넣지 않는다** — 필터는 장비별 행에 걸려, 다른 장비가 먼저 본 IP도 "처음"이 된다(장비 하나만 보는 화면이면 필터로 써도 된다) |
| 지난 30일 동안 **드물게**(이틀 이하) 본 IP | 기간 30일 + `entity_days lte 2` |
| 개체 하나의 처음·마지막(옆 패널 머리 카드) | `entity_value eq …` 또는 `entity_ip eq …`, `group_by(device_type)` + `min(entity_first_seen)`·`max(entity_last_seen)` |

- 날 경계 때문에 `entity_events`는 기간 경계의 날 전체를 센다(예: "지난 1시간"이 오늘 하루 전체가 된다). 건수가 기간에 정확해야 하는 카드는 레코드 원천을 쓴다. 엔진은 넓혀 실제로 읽은 기간을 응답 `meta.covered`(spec/openapi/data-query.yaml `ExecutionMetaBase.covered`)로 돌려준다 — [⌊from⌋날 0시, ⌈to⌉날 0시), 보관 지평으로 잘리면 지평의 날부터(기간 전체가 지평 앞이면 `from` = `to`인 빈 구간).
- `time_range.field`는 생략하거나 `event_time`(4.12와 같은 규칙).
- "처음 본 것"의 지평은 **보관 기간**이다(저장소 설정 `entity.retention_days`, 기본 90일). 그보다 오래전에 마지막으로 본 값은 다시 "처음"이 된다. 화면 ⓘ에 "지난 N일 안에서 처음"이라고 적는다.

**쓸 수 있는 연산.** 필터는 모든 `op`. 집계 `kind`는 `count`·`distinct_count`·`top_n`·`group_by`(`time_series` 거절 — 4.13). 지표는 필드 타입 규칙(3.20) 그대로
— 장비를 가로지른 처음 본 시각은 `group_by(entity_kind, entity_value)` + `min(entity_first_seen)`. 검색 기본 정렬은 `entity_first_seen desc`, 커서 tiebreaker는 키.
롤업은 쓰지 않는다(`meta.from_rollup` 비어 있음).

**무엇을 모으나 (저장소 설정 — 콘텐츠·IR이 아니다).** 모든 필드를 모으면 값 종류가 폭발한다. 저장소 설정 `entity.kinds`가 (카테고리, 필드[, `action` 값 목록]) 쌍을 정한다.
기본(F13 제안): `threat`: `src_ip`·`dst_ip`·`signature`, `traffic`: `src_ip`(막은 조치 — 콘텐츠 상수 `blocked_action`과 같은 값)·`dst_port`(`allow`)·`app`. 목록에 없는
종류를 조건으로 쓰면 행이 없을 뿐 오류가 아니다(빈 결과). 그래서 콘텐츠는 기본 목록의 종류만 쓴다 — 목록을 바꾸는 저장소 설정과 콘텐츠는 F·A가 함께 고친다. 원천 `entities`를 지원하는 엔진은 query-engine.md §5.10대로 그 원천의 모든 필드·연산을 지원한다.

**이름 규칙.** 공격 원천과 같다 — 레코드 필드와 뜻이 같은 칸은 그 이름(`device_type`·`device_id`·`category`), 개체 단위에만 있는 칸은 `entity_` 접두어.
레코드 필드 이름 `src_ip`를 값 칸으로 재사용하지 **않는** 이유: 개체 행의 IP는 출발지일 수도 목적지일 수도 있어(`entity_kind`가 정한다) 같은 이름이면 뜻이 원천마다 달라진다.

**엔진.**

| 엔진 | 지원 | 구현 메모 |
|---|---|---|
| 기준 구현 InMemory (H) | **반드시.** 뜻의 기준 | 가진 레코드에서 `entity.kinds`대로 (키, UTC 날)별 건수·min·max를 만든 뒤 위 표를 계산한다 |
| ClickHouse (H, `data-store-clickhouse`) | **반드시** | F13 상태 표 `entity_seen_daily`(아래)를 읽는다. `entity_first_seen`은 같은 키의 `day < ⌈to⌉날` 행들의 `min(first_time)` |
| Lucene (G) | 선택(`capabilities().sources`에 없으면 4.14로 거절) | |

**F13이 저장할 것 (상태 표).**

| 항목 | 내용 |
|---|---|
| 표 | `entity_seen_daily` — 키 (`tenant_id`, `site_id`, `device_type`, `device_id`, `category`, `entity_kind`, `entity_value`, `day`(UTC Date)), 값 `events`(합), `first_time`(min `event_time`), `last_time`(max), `entity_ip`(IP 종류면)·`entity_port`(포트 종류면). AggregatingMergeTree(공격 상태 표 `ddos_attack_state`와 같은 방식, 로그 표 MV) |
| 무엇을 | 위 `entity.kinds`(저장소 설정). 값이 비었거나(`null`·빈 문자열) 0.0.0.0이면 넣지 않는다 |
| 보관 | `entity.retention_days`(기본 90, 최소 35 — 30일 되돌아보기 + 여유). `day` 기준 TTL. 원본 로그 보관(threat 1년, traffic 90일)과 따로 — 원본이 지워져도 "처음 본 것"이 남는다 |
| 크기 | 행 수 ≈ 장비 × 종류 × 하루 고유 값 × 보관 일. 막은 출발지 IP가 가장 크다 — I가 20k EPS 측정 데이터로 잰다(SC2-N3). 넘치면 종류를 줄이는 것은 저장소 설정이다(콘텐츠·IR 변경 없음) |
| 채우기 | 기존 DB는 원본 보관 범위만큼 한 번 채운다(공격 상태 표와 같은 절차, schema/ddl/clickhouse/README.md §7) |

### 3.5 지표 `percentile` (S13)

> 쉬운 요약: "보통은 얼마고, 나쁠 때(상위 5%)는 얼마인가". 평균은 튀는 값 하나에 끌려가지만 p50(가운데값)·p95·p99는 그렇지 않다.
> 세션 바이트 p99, 공격 최고 속도 p95, 장비 CPU p95 같은 칸에 쓴다.

모양: `{"op": "percentile", "field": <수 필드>, "p": 1~99, "approximate": true(기본), "alias": …}` — common.schema.json `PercentileMetric`.
인자 `p`가 있어 `MetricOp`(인자 없는 지표 목록)에 넣지 않고 모양을 따로 둔다(구현의 지표 열거는 H가 이 모양을 받을 때 늘린다).

| # | 규칙 |
|---|---|
| 3.30 | **필드 타입.** `int32`·`int64`·`double`만(3.20의 `avg`와 같다). 시각·문자열·목록은 4.11로 거절 |
| 3.31 | **값 없음.** 값이 없는 레코드는 뺀다(3.21). 입력 값이 하나도 없으면 `null`(3.22). NaN은 없는 값(3.24) |
| 3.32 | **정확(`approximate: false`).** 그룹의 값 n개를 오름차순 x₀…xₙ₋₁로 두고 h = (n − 1) × p ÷ 100, 결과 = x⌊h⌋ + (h − ⌊h⌋) × (x⌈h⌉ − x⌊h⌋) — 선형 보간(Hyndman–Fan 7, ClickHouse `quantileExactInclusive`, NumPy 기본). n = 1이면 그 값 |
| 3.33 | **근사(`approximate: true`, 기본).** 엔진이 스케치(t-digest 등)를 쓸 수 있다. 계약: 결과 값의 **순위 오차 ≤ max(1%, 1/n)**(n = 그룹의 값 수). 곧 결과가 정확 계산(3.32)에서 [p − e, p + e] 백분위 사이의 값이다, e = max(1, 100 ÷ n) 백분율 포인트. 1/n을 둔 이유(S14, H19 결정 2): 값이 적으면 1%가 표본 하나보다 좁아(30개 → 표본 하나가 3.3%) 표본 값을 돌려주는 스케치가 닿을 수 없는 창이 된다 — 이웃 표본 하나까지는 허용한다. 엔진 비교(`POST /api/v1/query/compare`)는 근사 백분위 칸을 이 범위로 같다고 본다. 정확을 못 하는 엔진은 `approximate: false`를 4.10으로 거절한다 |
| 3.34 | **롤업.** 백분위는 합·건수 상태로 합칠 수 없다. 지금 롤업(`sums`·HLL·min·max)으로는 답하지 않고 **원본에서** 답한다(3.29 "하나라도 상태가 없으면 원본"). 저장소가 합칠 수 있는 근사 상태(ClickHouse `quantileTDigestState`)를 롤업에 더하면 그 롤업은 `approximate: true` 질의만 답할 수 있다(F 후속, 측정 뒤) |
| 3.35 | **결과 타입** `double`(정수 필드여도). 기본 이름 `p<p>_<field>`(예 `p95_bytes`) |

### 3.6 집계 뒤 조건 `having` (S13)

> 쉬운 요약: "고유 포트가 20개 이상인 출발지"처럼 **지표 값**으로 그룹을 고른다. 지금은 화면이 받은 상위 N행에서 거르므로, 건수 순위 밖의
> 느린 스캔이 빠졌다(A19 결정 4). `having`은 엔진이 limit **전에** 거르므로 조건에 맞는 그룹이 모두 후보가 된다.

모양: `group_by.having` = 조건 1~4개(모두 참) `{"key": <지표 칸 이름>, "op": eq·ne·gt·gte·lt·lte, "value": <리터럴>}` — aggregation.schema.json `HavingCondition`.

| # | 규칙 |
|---|---|
| 3.36 | **순서.** 필터 → 묶기 → 지표 계산 → **having** → 정렬 → limit. limit은 조건에 맞는 그룹 가운데 상위다. `group_by`에만(`top_n`·`time_series`에는 없다 — 시계열 버킷을 지우면 빈 버킷과 구분되지 않는다) |
| 3.37 | **key는 지표 칸만**(alias 또는 §5 기본 이름). 차원 조건은 `filter`로 쓴다(묶기 전에 걸러야 비용이 준다). 같은 지표를 조건에만 쓰고 결과에서 숨기는 방법은 없다 — 조건에 쓴 지표는 결과 칸에도 나온다 |
| 3.38 | **비교.** 지표 결과 타입(3.23·3.35, `count`·`distinct_count`·`sum` = int64)과 리터럴: 수 지표에는 `int64`·`double` 리터럴을 수로 비교하고, 시각 지표(`min`·`max`의 timestamp)에는 `timestamp` 리터럴. 그 밖은 4.16으로 거절. 칸 값이 `null`이면 모든 `op`이 거짓(3.3과 같다 — `ne`도 거짓) |
| 3.39 | **근사 지표.** `distinct_count`(`approximate: true`)·근사 `percentile`에 걸면 경계 근처 그룹은 엔진마다 들고 날 수 있다. 경계가 중요하면 `approximate: false`(못 하는 엔진은 4.10) |
| 3.40 | **롤업·원천.** `having`은 롤업 선택(3.29)을 바꾸지 않는다. 모든 원천(`records`·`attacks`·`entities`)에 같다. 원천 `entities`의 "장비를 가로지른 처음 본 것"은 `group_by(entity_ip)` + `min(entity_first_seen)` + `having first_seen gte <from>`으로 엔진에서 고른다(§3.4 — 받은 쪽 `within_range`가 limit에 잘리는 문제가 없다) |
| 3.41 | **엔진.** `group_by`를 지원하는 엔진은 `having`도 지원한다(별도 capability 없음 — query-engine.md §5.11). ClickHouse `HAVING`, 기준 구현·Lucene은 그룹 표를 만든 뒤 거른다 |

예제: [q20](examples/stats/q20-slow-scan-having.json)(느린 포트 스캔 — 고유 포트 ≥ 20, 건수와 무관), [q22](examples/stats/q22-entities-first-seen-having.json)(장비를 가로지른 처음 본 IP).

### 3.7 끝 일치·와일드카드·정규식 (S15)

> 쉬운 요약: "공격명이 `RCE`로 끝나는 로그"(끝 일치), "`EXPLOIT*SMB*` 무늬의 공격명"(와일드카드), "`ET (SCAN|POLICY) .*`에 맞는 공격명"(정규식)을 찾는다.
> I3(#206) 검색 종류 표에서 IR에 없던 넷 가운데 셋이다. **원문 전체에서 낱말 찾기(자유 검색)는 넣지 않았다** — 원문에 전문 색인이 필요하다(§10 I12).

| 연산 | 노드 | 뜻 |
|---|---|---|
| `ends_with` | `Match`(`contains`·`starts_with`와 같은 모양: `value`, `case_sensitive`) | 값이 `value`로 끝난다. 글자를 해석하지 않는다(3.5) |
| `wildcard` | `Pattern`(`pattern`, `case_sensitive`) | **값 전체**가 무늬에 맞는다. `*` = 코드 포인트 0개 이상, `?` = 코드 포인트 하나 |
| `regex` | `Pattern` | **값 전체**가 아래 정규식 부분 문법에 맞는다 |

| # | 규칙 |
|---|---|
| 3.42 | **문자열 타입 필드에만**(`string`, `string[]`의 원소, `country`). 값이 없으면 거짓(3.1), 목록 필드는 원소 하나라도 맞으면 참(3.14와 같다). `ip`·수·시각 필드는 거절(4.5) — IP 글자 무늬가 필요하면 대역(`cidr` 리터럴, §3.8)이나 `range`를 쓴다 |
| 3.43 | **앞뒤 고정(anchored).** `wildcard`·`regex`는 값 전체가 맞아야 참이다. 부분 일치는 무늬에 적는다(`*RCE*`, `.*RCE.*`). 고른 이유: Lucene의 `WildcardQuery`·`RegexpQuery`가 색인된 말(term) 전체에 맞추고, ClickHouse·기준 구현은 앞뒤를 붙이기(`^(?:…)$`)만 하면 같아진다. 반대(부분 일치 기본)로 하면 Lucene이 모든 무늬 앞뒤에 `.*`를 붙여 말 사전 전체를 훑는다 |
| 3.44 | **와일드카드 이스케이프.** `\*`·`\?`·`\\`만 글자 그대로다. 그 밖의 `\` 뒤 글자는 문법 오류(4.18). 그 밖의 모든 글자(`.`·`[`·`%`·`_` 포함)는 글자 그대로다 — SQL `LIKE`의 `%`·`_`는 엔진이 번역할 때 이스케이프한다 |
| 3.45 | **정규식 부분 문법** — RE2(ClickHouse)·Lucene `RegExp`·선형 자동자(기준 구현)가 **같은 뜻**으로 읽는 것만 받는다. 아래 문법 밖은 문법 오류(4.18) |
| 3.46 | **`.`은 줄바꿈을 포함한 아무 코드 포인트 하나다**(RE2 `(?s)`). `?`(와일드카드)·`.`(정규식)·문자 클래스는 바이트·UTF-16 단위가 아니라 **코드 포인트** 하나에 맞는다 |
| 3.47 | **대소문자.** `case_sensitive`가 거짓(기본)이면 **ASCII 글자(`A`~`Z` ↔ `a`~`z`)만** 접는다 — 값과 무늬 모두. ASCII 밖 글자는 그대로 비교한다. `ends_with`는 `contains`·`starts_with`와 같은 3.6 규칙(노드의 `case_sensitive`) 그대로다. 무늬 연산만 ASCII로 좁힌 이유: Lucene `RegExp`의 대소문자 무시 플래그가 ASCII 전용이고, RE2 `(?i)`는 유니코드 접기라 엔진마다 답이 갈린다(I10과 같은 문제를 처음부터 막는다). RE2 엔진은 `(?i)`를 쓰지 않고 ASCII 글자를 `[aA]`로 펼쳐 번역한다 |
| 3.48 | **필드의 `collation`·`normalize`를 쓰지 않는다** — 무늬 연산의 대소문자는 3.47만 본다(3.6과 같은 결정). `country`는 저장 전에 정규화되어(`upper_ascii`) 있으므로 그 값에 맞춘다 |
| 3.49 | **비용.** 무늬 연산은 색인을 못 쓰면 전체를 훑는다 — 느린 것은 미지원이 아니다(query-engine.md §5.2). 앞이 `*`·`.*`인 무늬는 Lucene에서 말 사전 전체를 훑는다. 엔진은 그런 질의에 `warnings`를 적을 수 있다. 실행 계층 상한(시간·행)은 그대로 적용된다 |

**정규식 부분 문법 (3.45).** 메타 글자는 `. * + ? ( ) [ ] { } | \ ^ $`와 **Lucene 전용 연산 글자 `@ & ~ < > # "`**다. 메타 글자를 글자 그대로 쓰려면 `\`를 앞에 붙인다(`\.`, `\@`). Lucene 전용 글자를 메타로 둔 이유: 이스케이프하지 않으면 Lucene은 연산(`@` = 아무 문자열, `<1-5>` = 수 범위 …)으로, RE2는 글자로 읽어 답이 갈린다 — IR에서는 둘 다 이스케이프해야만 쓸 수 있게 해서 뜻을 하나로 만든다.

```
무늬     = 가지 ( "|" 가지 )*                     가지는 비어 있을 수 없다
가지     = 조각+
조각     = 원자 수량자?                           수량자는 겹치지 않는다(a**, a+? 금지 — 게으른·소유 수량자 없음)
수량자   = "*" | "+" | "?" | "{" n "}" | "{" n ",}" | "{" n "," m "}"      0 ≤ n ≤ m ≤ 100, "{,m}" 금지
원자     = 글자 | "\" 메타 | "." | 클래스 | "(" 무늬 ")"                 "(?"로 시작하는 묶음 금지(플래그·이름·둘러보기)
클래스   = "[" "^"? 항목+ "]"                    항목 = 클래스글자 | 클래스글자 "-" 클래스글자 (앞 ≤ 뒤, 코드 포인트)
클래스글자 = "\" ( "\" | "]" | "[" | "^" | "-" ) | 그 밖의 글자(줄바꿈 포함, 단 "[" "]" "\" "-" 제외 — "-"는 범위에만)
글자     = 메타가 아닌 코드 포인트
```

이 문법을 그대로 옮긴 검사기와 받는·거절하는 무늬의 예는 [spec/verify/s15_contract_test.go](../verify/s15_contract_test.go)(`s15CheckRegex`·`s15CheckWildcard`, 받는 무늬는 RE2로 컴파일되는지도 본다)에 있다 — 구현(H·G)은 같은 예를 시험에 쓴다.

받지 않는 것(엔진마다 뜻이 달라서): `^`·`$`(3.43이 이미 고정), `\d`·`\w`·`\s`·`\b`·`\p{…}`(클래스로 적는다: `[0-9]`), 역참조, `(?i)` 등 플래그, `{,m}`, 빈 가지(`a|`), 빈 클래스(`[]`).

**상한 (적대적 입력 방어 — 4.19).** 무늬 길이 1~256 코드 포인트(스키마). 수량자 `{n,m}`의 m ≤ 100. 묶음 깊이 ≤ 8. `|` ≤ 31(가지 32개). 수량자 수 ≤ 32. 질의 하나의 `wildcard`·`regex` 노드 ≤ 8. 와일드카드의 `*` ≤ 16. 이 상한 안이어도 엔진의 자동자가 엔진 한도를 넘으면(Lucene `determinizeWorkLimit` 등) 그 질의는 `query-too-complex`다. **역추적 정규식 실행기(Java `java.util.regex`, PCRE)는 쓰지 않는다** — 선형 시간 실행기(RE2·RE2/J·자동자)만 쓴다(같은 입력에 지수 시간이 걸리는 무늬가 있다).

**엔진별 기대.**

| 엔진 | `ends_with` | `wildcard` | `regex` | 색인 메모 |
|---|---|---|---|---|
| 기준 구현 InMemory (H) | 코드 포인트로 끝 비교(대소문자 3.6) | 코드 포인트 위 선형 무늬 맞추기(`*` 탐욕 + 되돌아가기 한 칸, O(값 × 무늬)) | 문법(3.45)을 자체 파서로 검사한 뒤 **자동자**(Lucene `RegExp` → `CharacterRunAutomaton`, 또는 RE2/J)로. `java.util.regex` 금지 | 없음 |
| ClickHouse (H) | `endsWith(col, v)`(UTF-8은 바이트 끝 비교 = 코드 포인트 끝 비교) · 대소문자 무시면 `endsWith(lowerUTF8(col), k(v))` | `like`/`ilike`로 번역할 때 `%`·`_`·`\`를 이스케이프. **`_`가 코드 포인트 하나인지 대조 시험으로 확인**하고, 아니면(바이트) `match`(RE2)로 번역. ASCII 접기(3.47)는 `ilike`가 아니라 무늬 펼치기로 | `match(col, '(?s)^(?:p)$')` — RE2라 선형. 대소문자 무시는 `[aA]` 펼치기(3.47) | `ngrambf_v1` 건너뛰기 색인은 `like`·`match`의 고정 조각(n글자 이상)으로 그래뉼을 건너뛴다. `tokenbf_v1`은 낱말 전체만. 지금 칸에는 색인이 없다 — 필요하면 F가 측정 후 둔다 |
| Lucene (G) | 말 끝 비교 — 역순 말 필드가 없으면 `WildcardQuery("*v")`(말 사전 전체를 훑음 → `warnings`) | `WildcardQuery`(이스케이프는 Lucene 규칙으로 다시) | `RegexpQuery(new RegExp(p, RegExp.NONE))` — 확장 연산 끔, 대소문자 무시는 `RegExp.ASCII_CASE_INSENSITIVE`, `determinizeWorkLimit`을 넘으면 4.19 | 앞이 고정 글자인 무늬만 말 사전을 좁힌다 |

**능력 알림.** 세 연산은 `capabilities().filterOps`에 `"ends_with"`·`"wildcard"`·`"regex"`로 알린다. 알리지 않은 엔진의 질의는 위 계층이 실행 전에 거절한다(4.10, query-engine.md §5.12). 문법·상한 검사(4.18·4.19)는 **엔진과 무관한 IR 규칙**이라 위 계층(H `QueryValidator`) 한 곳이 먼저 본다(§4 검사 순서 ②).

예제: [q24](examples/search/q24-ends-with.json)(끝 일치), [q25](examples/search/q25-wildcard.json)(와일드카드), [q26](examples/search/q26-regex.json)(정규식), [q27](examples/stats/q27-regex-top-n.json)(정규식으로 거른 상위 출발지).

### 3.8 IP 대역 `cidr` (S28)

> 쉬운 요약: "출발지가 `10.0.0.0/8` 안"을 IP 범위 두 개(`range`) 대신 대역 하나로 쓴다. 전송 범위 조건(forwarding.md FW-D8)이 처음 쓴다.

리터럴 `{"type": "cidr", "value": "10.0.0.0/8"}`. **필드 타입이 아니라 리터럴 전용이다** — 저장된 값은 늘 `ip`이고, `cidr`는 그 값을 대역으로 맞추는 우변이다.

| # | 규칙 |
|---|---|
| 3.50 | **`ip` 필드에만**, 연산은 `eq`·`ne`·`in`만이다. `eq` = 값이 대역 **안**이다. `ne` = 값이 있고 대역 **밖**이다(3.2 — 값이 없으면 거짓, "없거나 밖"은 `not`+`eq`). `in` = 대역 여럿 가운데 하나라도 안. 순서 비교·`range`는 거절(4.20) — 대역은 순서 있는 값이 아니다 |
| 3.51 | **주소 체계가 같아야 맞는다.** IPv4 대역은 IPv4 값에만, IPv6 대역은 IPv6 값에만 맞는다. IPv4-mapped IPv6(`::ffff:0:0/96`)는 IPv6 대역이고 IPv4 값에 맞지 않는다(3.7과 같은 규칙) |
| 3.52 | **호스트 비트는 0으로 맞춰 읽는다**: `10.1.2.3/8` = `10.0.0.0/8`(device-registry.yaml `IpOrCidr`와 같다). 접두어 길이 0(`0.0.0.0/0`, `::/0`)은 그 체계의 모든 주소다. IPv6 주소 부분은 RFC 4291 표기(`::` 축약, 끝 IPv4 점 표기 허용, zone `%…` 불가) |
| 3.53 | **`in.values`는 모두 `cidr`다**(4.1). 주소 하나와 대역을 섞고 싶으면 주소를 `/32`·`/128`로 쓴다. 상한은 `in`과 같다(4,096개) |

**엔진별 기대.**

| 구현 | 번역 |
|---|---|
| Go forwarder `scope`(K1 후속) | `netip.ParsePrefix` → `Masked()`, 값은 `prefix.Contains(addr)`. 지금은 모르는 리터럴로 거절한다(`services/forwarder/go/internal/scope/scope.go`) |
| 기준 구현 InMemory·realtime (Java, H·R) | `Literal`에 `CIDR`(네트워크 주소 + 길이), 비교는 같은 체계 + 앞 `n`비트 같음 |
| ClickHouse (H) | 대역을 **주소 범위로 풀어** `col >= 첫 주소 AND col <= 끝 주소`(IPv6 칸은 `toIPv6`). 함수(`isIPAddressInRange`)로 감싸지 않는 이유: 정렬 키·skip 인덱스를 그대로 쓰려고 |
| Lucene (G) | `InetAddressPoint.newPrefixQuery` |

엔진이 아직 `cidr`를 모르면 모르는 리터럴 타입으로 **거절**한다(조용히 틀린 답 대신). 엔진 능력(`capabilities()`)으로 알리는 자리는
spec/interfaces/query-engine.md 후속이다(S28 범위 밖). 예제: [q28](examples/pending-search/q28-cidr.json)(엔진 구현 전이라 `pending-search/`).


## 4. 스키마가 강제하지 못하는 규칙 (엔진이 검사한다)

이 조건을 어긴 질의는 **스키마 검증을 통과하지만 실행에서 거절**되어야 한다. 오류는 RFC 9457 형식으로 돌려준다(spec/openapi/common.yaml).

| # | 규칙 | 문제 유형 |
|---|---|---|
| 4.1 | `in.values`의 모든 리터럴은 같은 `type`이어야 한다 | `urn:problem:data.query.literal-type-mismatch` |
| 4.2 | `range.from`과 `range.to`가 둘 다 있으면 같은 `type`이어야 한다 | 같음 |
| 4.3 | 리터럴 타입이 필드의 선언 타입과 호환되어야 한다(필드 타입은 A1이 소유) | `urn:problem:data.query.field-type-mismatch` |
| 4.4 | `lt`·`lte`·`gt`·`gte`는 순서가 있는 타입에만. `bool`에는 쓸 수 없다 | 같음 |
| 4.5 | `contains`·`starts_with`·`ends_with`·`wildcard`·`regex`는 문자열 타입 필드에만(§3.7 3.42) | 같음 |
| 4.6 | 쓰인 필드 이름이 실제로 존재해야 한다(공통 모델·카테고리·장비 고유·별칭 중 하나) | `urn:problem:data.query.unknown-field` |
| 4.7 | `time_range.from < time_range.to` | `urn:problem:data.query.invalid-time-range` |
| 4.8 | 필터 트리 깊이와 노드 수가 엔진 상한 이내여야 한다 | `urn:problem:data.query.query-too-complex` |
| 4.9 | `AggSortKey.key`가 차원 필드 이름이거나 지표 컬럼 이름이어야 한다 | `urn:problem:data.query.unknown-sort-key` |
| 4.10 | 엔진이 지원하지 않는 기능(예: `approximate: false`, 흔하지 않은 `interval`, 아직 구현하지 않은 지표 `min`·`max`·`avg`)은 명확히 거절한다 | `urn:problem:data.query.unsupported-capability` (spec/interfaces/query-engine.md §5) |
| 4.11 | `min`·`max`는 `int32`·`int64`·`double`·`timestamp` 필드에만, `avg`는 `int32`·`int64`·`double` 필드에만 쓴다(§3.2 3.20). 별칭은 가리키는 필드의 타입으로 본다. 모듈마다 타입이 다른 장비 칸은 query-engine.md §5.6 `unsupportedFieldUses`(쓰임 `metric`)로 미리 알린다 | `urn:problem:data.query.field-type-mismatch` |
| 4.12 | `source: "attacks"`(§3.3)·`"entities"`(§3.4)에서는 필드 이름이 [sources.json](sources.json) 그 원천의 `fields`에 있어야 한다(레코드 필드·별칭·장비 칸은 쓸 수 없다 — 4.6의 이름 공간 대신). `time_range.field`는 생략하거나 `event_time` | `urn:problem:data.query.unknown-field` / `urn:problem:data.query.invalid-time-range` |
| 4.13 | `source: "entities"`의 집계 `kind`는 `count`·`distinct_count`·`top_n`·`group_by`만(`time_series` 거절). `source: "attacks"`는 S13부터 `time_series`도 받는다(§3.3 "시계열") — 원천의 `aggregation_kinds`([sources.json](sources.json))가 기준이다 | `urn:problem:data.query.unsupported-capability` |
| 4.14 | 엔진이 `capabilities().sources`에 없는 원천을 받으면 거절한다(4.10의 한 경우). `records`만 아는 옛 엔진은 `source` 속성 자체를 모르는 속성으로 거절한다(§9) | `urn:problem:data.query.unsupported-capability` |
| 4.15 | **목록 필드는 필터에만** (S11-IA). 타입이 목록(`string[]`·`int64[]` — 레코드는 스키마 field-index, 원천 `attacks`는 [sources.json](sources.json) `filter_only`)인 필드는 **집계 차원**(`top_n.field`, `group_by.fields`, `time_series.group_by`), **검색 정렬 키**(`sort[].field`), **지표 필드**(`distinct_count`·`sum`·`min`·`max`·`avg`의 `field`)로 쓸 수 없다. 필터(원소마다 비교, 3.14)와 검색 `fields`(투영 — 목록 그대로 돌려준다)에는 쓴다. 별칭은 가리키는 필드의 타입으로 본다. 모든 엔진·원천에 같다 — 엔진 능력이 아니라 IR 규칙이다 | `urn:problem:data.query.field-type-mismatch` |
| 4.16 | `having`(§3.6): `key`가 지표 칸 이름이어야 한다(차원·없는 이름 거절). 리터럴 타입이 지표 결과 타입과 맞아야 한다(3.38) | `urn:problem:data.query.unknown-sort-key`(이름) / `urn:problem:data.query.field-type-mismatch`(타입) |
| 4.18 | `wildcard`·`regex`의 `pattern`이 §3.7 문법(3.44 이스케이프, 3.45 정규식 부분 문법)에 맞아야 한다. `detail`에 어긋난 위치(코드 포인트 번호)를 적는다 | `urn:problem:data.query.invalid-pattern` |
| 4.19 | 무늬 상한(§3.7 "상한"): `{n,m}`의 m ≤ 100, 묶음 깊이 ≤ 8, 가지 ≤ 32, 수량자 ≤ 32, 와일드카드 `*` ≤ 16, 질의 하나의 무늬 노드 ≤ 8. 엔진 자동자 한도 초과도 같다 | `urn:problem:data.query.query-too-complex` |
| 4.20 | `cidr` 리터럴(§3.8): 필드가 `ip` 타입이어야 하고(4.3), 연산은 `eq`·`ne`·`in`만이다(순서 비교·`range` 거절 — 4.4). `in.values`는 모두 `cidr`이다(4.1). 주소 부분이 IP 모양이 아니면(스키마가 못 거른 IPv6 모양) 거절 | `urn:problem:data.query.field-type-mismatch`(필드·연산) / `urn:problem:data.query.literal-type-mismatch`(섞임) / `urn:problem:common.bad-request`(모양) |
| 4.21 | `time_series.time_zone`(3.8a): 엔진이 아는 IANA 시간대 이름이어야 한다. 이 속성이 있으면 `s`·`m`·`h` 간격은 86400초를 나눠떨어뜨려야 한다(`7h`·`11m` 거절 — 버킷이 자정에서 다시 시작해 길이가 들쭉날쭉해진다). 단위 `d`는 모두 된다 | `urn:problem:common.bad-request` |
| 4.17 | `percentile`(§3.5): 필드가 `int32`·`int64`·`double`(3.30). 엔진이 `capabilities().metricOps`에 `percentile`을 알리지 않으면 4.10, `approximate: false`를 못 하면 4.10 | `urn:problem:data.query.field-type-mismatch` / `urn:problem:data.query.unsupported-capability` |

**4.15를 고른 이유 (H15 남은 문제 1, lead 결정 (a), 2026-12-09).** 원천 `attacks`의 `attack_phases`를 차원으로 쓰면 ClickHouse는 거절하고
기준 구현은 실행해(목록 값 전체 또는 원소마다) 엔진이 갈렸다. 레코드 원천의 목록 칸(`capec`·`cwe`·`mitre_attack`)도 ClickHouse는
query-engine.md §5.6 `unsupportedFieldUses`로 거절하고 기준 구현은 3.16 "원소마다 묶는다"로 실행했다.

| 후보 | 판단 |
|---|---|
| (a) **목록 필드는 필터에만 — IR 규칙 (고름)** | 뜻이 엔진마다 갈리지 않는다. 원소마다 묶으면 그룹 합이 전체 건수보다 커져(레코드 하나가 여러 행에 들어감) 비율·합계 위젯이 조용히 틀린다. 쓰는 곳이 없다 — 콘텐츠·예제·검색 프리셋 어디도 목록 칸을 차원·정렬로 쓰지 않는다(`spec/verify` S11-IA 검사가 지킨다). 단계별 공격 수는 `attack_phase_count`나 필터(`attack_phases eq "end"`)로 센다 |
| (b) `unsupportedFieldUses`를 원천마다 넓혀 엔진이 알린다 | 버렸다. query-engine.md §5.10("원천을 알리면 모든 쓰임을 한다")을 깨고, 같은 질의의 답이 엔진마다 "된다/안 된다"로 갈리는 일을 계약으로 굳힌다 |

**버전.** §3 3.16의 뜻을 줄이는 변경이지만 **`version`은 `"v0"` 그대로다.** ① 목록 칸을 차원·정렬로 쓰는 저장된 질의·콘텐츠·프리셋·예제가 없다
② ClickHouse(기본 엔진)는 이미 거절하고 있었다 — 바뀌는 것은 기준 구현·Lucene이 "실행"에서 "거절"로 바뀌는 것뿐이고, 그 실행 결과는 엔진 대조에서
어긋나던 값이다. 실행 계층(H)이 4.15를 검사기 한 곳(`QueryValidator`)에서 원천과 무관하게 지킨다(H16 후속). query-engine.md §5.6의 목록 칸 예는 이 규칙으로 넘어갔다.

**검사 순서와 오류 종류 하나로 (S13, H16 남은 문제).** 한 질의가 여러 규칙에 걸리면 **IR 규칙을 엔진 능력보다 먼저** 본다:
① 모양(스키마) → ② IR 규칙(4.1~4.9, 4.11~4.13, **4.15**·4.16·4.17의 타입·이름, 4.18·4.19 무늬 문법·상한) → ③ 엔진 능력(4.10·4.14, query-engine.md §5.6 `unsupportedFieldUses`).
그래서 **목록 필드를 차원·정렬·지표로 쓰면 어느 엔진이든 `field-type-mismatch`다.** 지금 구현은 엔진이 목록 칸을 `unsupportedFieldUses`에 미리 적었으면
`unsupported-capability`를 먼저 돌려준다(ClickHouse·Lucene — store-lucene `FieldUseCapabilityTest`가 그것을 기대한다). 이유:

| 후보 | 판단 |
|---|---|
| **(a) IR 규칙 먼저 — 목록 칸은 늘 `field-type-mismatch` (고름)** | 같은 질의의 오류가 엔진마다 갈리지 않는다(엔진 비교·원격 어댑터가 같은 문제 유형을 본다). 4.15는 엔진 능력이 아니라 IR 규칙이라는 S11-IA 결정과 맞는다. 고칠 곳은 검사 순서 한 곳(H)과 시험 기대 하나(G) |
| (b) 엔진 능력 먼저 — 지금 동작을 계약으로 | 버렸다. 목록 칸을 적은 엔진과 안 적은 엔진(기준 구현)의 오류가 다르다 — 화면 문구·재시도 판단이 엔진에 따라 바뀐다 |

다중 타입 장비 칸(모듈마다 타입이 다른 칸, §5.6)은 IR 규칙이 아니라 엔진 능력이라 지금처럼 `unsupported-capability`다.

## 5. 집계 결과의 컬럼 이름

집계 응답은 `{ columns, rows }` 표 하나다(spec/openapi/data-query.yaml `StatsResult`). 컬럼 이름 규칙은 IR이 정한다.

| 컬럼 | 이름 |
|---|---|
| 차원(`top_n.field`, `group_by.fields`, `time_series.group_by`) | 필드 이름 그대로 |
| 시계열 버킷 | `bucket_start` (RFC 3339 UTC) |
| 지표 | `metric.alias`. 생략하면 기본 이름 |

지표 기본 이름:

| 지표 | 기본 이름 |
|---|---|
| `{"op":"count"}` | `count` |
| `{"op":"sum","field":"bytes"}` | `sum_bytes` |
| `{"op":"distinct_count","field":"src_ip"}` | `distinct_src_ip` |
| `{"op":"min","field":"event_time"}` | `min_event_time` |
| `{"op":"max","field":"rate"}` | `max_rate` |
| `{"op":"avg","field":"cpu_usage"}` | `avg_cpu_usage` |
| `{"op":"percentile","field":"bytes","p":95}` | `p95_bytes` (S13) |

규칙: `count`는 `count`, `distinct_count`는 `distinct_<field>`, `percentile`은 `p<p>_<field>`, 나머지(`sum`·`min`·`max`·`avg`)는 `<op>_<field>`다.
필드 이름에 점이 있으면(`dev.zone_name`) 기본 이름이 `MetricAlias` 모양(`^[a-z][a-z0-9_]{0,63}$`)을 벗어나므로 `alias`를 쓴다.

`count`·`distinct_count` 집계(1행 1열)의 컬럼 이름은 각각 `count`, `distinct_<field>`다.
`alias`가 차원 이름과 겹치면 엔진은 질의를 거절한다.

## 6. 필드 이름은 A 흐름이 소유한다

IR의 좌변은 **공통 모델 필드 이름**(`schema/model`, A1)이다. 원천 `attacks`(§3.3)는 예외로 [sources.json](sources.json)의 닫힌 목록을 쓴다. 이 스키마는 **문자 규칙만** 정하고(`^[A-Za-z_][A-Za-z0-9_.-]*$`), 어떤 이름이 유효한지는 스키마 레지스트리가 정한다. 장비 고유 필드와 별칭도 같은 이름 공간을 쓴다(A1 §2 별칭 표).

예제가 쓰는 필드의 확정 상태:

| 필드 | 출처 | 상태 |
|---|---|---|
| `event_time`, `recv_time`, `device_id`, `device_type`, `module_id`, `category`, `action`, `severity`, `src_ip`, `src_port`, `src_country`, `dst_ip`, `dst_port`, `proto`, `user`, `rule`, `bytes`, `pkts` | A1 공통 필드 후보 | A1에서 확정 |
| `policy` | A1 `traffic` 카테고리 필드 | A1에서 확정 |
| `signature` | A1 `threat` 카테고리 필드 | A1에서 확정 |
| `url` (q04), `session_id` (q12) | **A1 목록에 아직 없다** | **미결정 I4.** A1이 공통·카테고리 필드로 올리거나 장비 고유 필드로 둔다. 후자면 예제의 필드 이름을 A1 확정 후 고친다 |

`action`·`proto`·`category` 리터럴을 예제에서는 `string`으로 썼다(`"deny"`, `"traffic"`). **코드값인지 라벨인지는 A1이 정한다**(미결정 I5). 코드값으로 확정되면 예제의 리터럴 타입을 `int64`로 바꾼다.

## 7. Q1~Q12 대응

| ID | 예제 | 비고 |
|---|---|---|
| Q1 | `search/q01-recent-logs.json`, `search/q01-recent-logs-page2.json` | 커서 페이징 |
| Q2 | `search/q02-field-match.json`, `stats/q02-count.json` | 총 건수는 집계로 |
| Q3 | `search/q03-ip-history.json` | |
| Q4 | `search/q04-partial-match.json` | 필드 `url` 미결정(§6) |
| Q5 | `search/q05-composite.json` | `in`·`range`·`exists`·`not` 조합 |
| Q6 | `search/q06-export.json` | `fields` 투영. CSV·Excel 변환은 범위 밖 |
| Q7 | `stats/q07-top-n-src-ip.json`, `stats/q07-top-n-signature.json` | |
| Q8 | `stats/q08-time-series-daily.json`, `stats/q08-time-series-5m.json` | |
| Q9 | `stats/q09-group-by.json` | 3차원 |
| Q10 | `stats/q10-distinct-count.json` | |
| Q11 | `stats/q11-dashboard-widget.json` | **질의가 아니라 부하 시나리오다.** 이 질의와 Q7·Q8을 위젯 10개 × 사용자 5명으로 동시 반복하는 것이 Q11이다(bench, 흐름 I) |
| Q12 | `search/q12-session-trace.json` | 필드 `session_id` 미결정(§6). 장비를 가로지르는 **결합**은 하지 않는다. 같은 `session_id`를 가진 레코드를 모아 시간순으로 보는 것까지가 v0다 |
| SC M-DD1 | `stats/q13-attack-timeline.json` | S7. `attack_id`·`zone`별 `min`·`max(event_time)` + `max(rate)`. 원본(ddos)에서 답한다(3.29) |
| SC M-DD5 | `stats/q14-counter-traffic.json` | S7, S8에서 A11 규칙으로 맞춤. 카운터 레코드(`metrics`)를 방향(`stat_direction`) × 프로토콜로. **장비 전체 = 합계 행 `summary = true AND stat_ip_version = all`을 모듈 하나(`module_id`, 여기선 bridgePort 3014)에서** — 아래 규칙. 펼치기는 [spec/journal/expand.md](../journal/expand.md) |
| SC M-DD9 | `stats/q15-device-resource.json` | S7. 장비별 `avg`·`max(cpu_usage)` |
| SC D4 | `stats/q16-attacks-open-count.json` | S8. 원천 `attacks`, `attack_state = open`인 공격 수("진행 중 N") |
| SC M-DD1·A-DD3 | `stats/q17-attacks-by-zone.json` | S8. 원천 `attacks`, `group_by(zone, attack_id, attack_state)` + 시작·마지막·최고 속도. q13(원본)과 같은 질문 |
| SC M-DD2·D12·A-DD1 | `search/q18-attacks-open-list.json` | S8. 원천 `attacks` 검색, 진행 중만, 시작 시각 내림차순 |
| I3 끝 일치 | `search/q24-ends-with.json` | S15. 공격명이 `RCE`로 끝남 |
| I3 와일드카드 | `search/q25-wildcard.json` | S15. `EXPLOIT*SMB*`(앞뒤 고정 — 3.43) |
| I3 정규식 | `search/q26-regex.json` | S15. `ET (SCAN\|POLICY) .*` |
| I3 정규식 + 집계 | `stats/q27-regex-top-n.json` | S15. 정규식으로 거른 위협의 출발지 상위 10 |

**카운터 합계 행 규칙 (S8, A11·F11 정리).** 카운터 위젯이 "장비 전체" 양을 구할 때:

| 위젯 | 조건 | 이유 |
|---|---|---|
| 장비 전체 (M-DD5) | `category = metrics` **AND `module_id` = 모듈 하나** AND `summary = true` AND `stat_ip_version = all` | `summary = true`만으로는 Total Zone·IPv4 Total·IPv6 Total이 함께 잡힌다(A11) → `stat_ip_version = all`. 또 bridgePort·physicalPort가 **같은 칸 조합의 합계 행을 따로** 내서 모듈 조건이 없으면 두 모듈의 합이 더해진다(F11 종단 확인: 두 모듈의 합계가 각각 7.9e11·7.2e11) → 모듈 하나로 좁힌다. 콘텐츠는 `scope.module`로 적는다 |
| 존별 (M-DD6) | `category = metrics` AND `module_id` = 모듈 하나 AND `summary = false` | 개별 존은 IP 버전 하나에만 속해 겹치지 않는다(A11). 모듈 조건은 같은 이유 |

q14는 S7 때 `summary = false`(존 합)로 장비 전체를 구했다. 그 방식은 어느 존에도 속하지 않는 트래픽을 빠뜨리고 모듈 조건도 없어서, 위젯(A13b M-DD5)과 같은 위 규칙으로 바꿨다.

## 8. 검증

```bash
go test ./spec/verify/...     # 예제 22개가 해당 스키마를 통과하는지, 금지 질의가 거절되는지, sources.json이 레지스트리와 맞는지(S8)
```

검증기는 **`format` 단정을 켠다**(`date-time`, `ipv4`, `ipv6`). 엔진도 같게 동작해야 한다.

## 9. 버전과 변경 규칙

- 버전: **v0**. 루트 문서의 `version`은 `"v0"` 상수이며 생략할 수 없다.
- 같은 메이저 버전에서 **허용**(추가만, ADR-0008): 새 필터 `op` 추가, 새 집계 `kind` 추가, 새 `MetricOp` 추가, 새 선택 속성 추가, 새 `LiteralType` 추가.
- 같은 메이저 버전에서 **금지**: 속성 이름·타입·의미 변경, 필수 속성 추가, 기본값 변경, `op`·`kind` 삭제, §3 의미 규칙 변경.
- 루트 스키마는 `additionalProperties: false`다. 새 속성을 추가하면 **스키마와 검증기를 함께 올린다**(둘이 같은 저장소에 있다). 구현은 모르는 속성을 만나면 거절한다.
- 바꿔야 하면 구현을 멈추고 `spec/` 단독 PR로 먼저 제안한다(AGENTS.md §5.4, docs/plan.md §6.2).
- 변경 기록:
  - **S7 (2026-12-09):** `MetricOp`에 `min`·`max`·`avg`를 더했다(§3.2, §4 4.11, §5 기본 이름). 위 "허용" 목록의 "새 `MetricOp` 추가"라서
    **`version`은 `"v0"` 그대로다** — 버전 상수를 올리면 지금 저장된 질의·프리셋·위젯이 모두 거절된다. 하위 호환: 기존 질의는 뜻이 바뀌지 않는다.
    새 지표를 모르는 엔진은 `capabilities().metricOps`에 넣지 않고 실행 때 `unsupported-capability`로 거절한다(4.10) — 조용히 틀린 값을 내지 않는다.
  - **S8 (2026-12-09):** 루트에 선택 속성 `source`(`records` 기본 · `attacks`)를 더했다(§3.3, §4 4.12~4.14, [sources.json](sources.json)).
    위 "허용" 목록의 "새 선택 속성 추가"라 **`version`은 `"v0"` 그대로다.** `source`를 생략한 질의는 뜻이 그대로다(기본 `records`).
    `source`를 모르는 엔진은 루트 `additionalProperties: false`로 거절하고, 아는 엔진은 `capabilities().sources`로 알린다(query-engine.md §5).
    같은 PR에서 예제 q14를 A11 합계 행 규칙에 맞췄다(§7) — 예제만 바뀌고 §3 의미 규칙은 그대로다.
  - **S9 (2026-12-09):** 원천 `attacks`의 `attack_peak_rate`를 연결된 threat 레코드의 `threat_rate`까지 넓혔다(§3.3 "연결된 탐지 레코드").
    §3 의미 변경이지만 **`version`은 `"v0"` 그대로다.** 이유: ① 이 칸을 계산하는 엔진이 아직 없다(기준 구현·ClickHouse 엔진은 H 후속,
    F11 상태 표는 ddos `rate`만 모았는데 DPX ddos 로그에는 속도 칸이 없어 **늘 값 없음**이었다) ② 지금 데이터에서 바뀌는 것은 "값 없음 → 값"이다.
    ddos `rate`가 있는 장비라면 최댓값의 후보가 늘어 값이 커질 수는 있어도 작아지지 않는다. 저장된 질의의 모양·이름·타입은 바뀌지 않는다.
  - **meta.covered (2026-12-10, H18 남은 문제 1):** 응답 `meta`에 선택 칸 `covered`(실제로 읽은 구간)를 더했다(spec/openapi/data-query.yaml). 원천 `entities`가 §3.4 날 단위 넓힘을 알린다. 추가라 `version`은 그대로다.
  - **S14 (2026-12-10):** 3.33 근사 백분위 허용 범위를 "순위 오차 ≤ 1%"에서 "≤ max(1%, 1/n)"로 넓혔다(작은 표본에서 1%가 표본 하나보다 좁은 문제, H19 결정 2). 넓히기만 하므로 "v0" 그대로 — 전에 맞던 결과는 여전히 맞는다.
  - **S13 (2026-12-10):** 모두 추가라 **`version`은 `"v0"` 그대로다.** ① `group_by.having`(새 선택 속성, §3.6, 4.16) ② 지표 `percentile`(`Metric`을
    `BasicMetric`(옛 모양 그대로) | `PercentileMetric`으로 나눴다 — 옛 지표는 모두 그대로 유효, §3.5, 4.17) ③ 원천 `attacks`의 `time_series`(4.13에서 풀었다,
    버킷 = 시작 시각, §3.3). ③은 "거절 → 실행"이라 저장된 질의의 뜻은 바뀌지 않는다. ④ 검사 순서(IR 규칙 → 엔진 능력, §4 4.15 아래) — 목록 칸의 오류 종류가
    `unsupported-capability`에서 `field-type-mismatch`로 바뀌는 엔진이 있다(둘 다 실행 전 422 거절이라 저장된 질의의 결과는 같다).
  - **S15 (2026-12-10):** 필터 `op`에 `ends_with`(모양은 `Match`)·`wildcard`·`regex`(새 노드 `Pattern`)를 더했다(§3.7, §4 4.5·4.18·4.19).
    "새 필터 `op` 추가"라 **`version`은 `"v0"` 그대로다.** 기존 질의의 뜻은 바뀌지 않는다(3.1·4.5는 대상 연산만 늘었다). 모르는 엔진은
    `capabilities().filterOps`에 넣지 않고 4.10으로 거절한다(query-engine.md §5.12). 새 문제 유형 `urn:problem:data.query.invalid-pattern`(common.yaml)도 추가다.
  - **S12 (2026-12-10):** 원천 enum에 `entities`(개체 단위 행, §3.4, [sources.json](sources.json))를 더했다. "새 `enum` 값 추가"라
    **`version`은 `"v0"` 그대로다.** `source`를 생략하거나 `records`·`attacks`인 질의의 뜻은 그대로다. 4.12·4.13이 `entities`에도 같다.
    모르는 엔진은 `capabilities().sources`에 넣지 않고 4.14로 거절한다.
  - **S28 (2026-12-21):** `LiteralType`에 `cidr`(리터럴 전용)를 더했다(§3.8, §4 4.20, 미결정 I1 해소). 위 "허용" 목록의 "새 `LiteralType` 추가"라
    **`version`은 `"v0"` 그대로다.** 기존 질의의 뜻은 바뀌지 않는다(`ip` 리터럴 3.7 그대로). `cidr`를 모르는 구현은 모르는 리터럴 타입으로 **거절한다**
    (Go forwarder `scope`는 `unsupported-filter` 422, Java `IrReader`는 `400`) — 조용히 틀린 답을 내지 않는다. 예제 q28은 엔진이 구현할 때까지
    `examples/pending-search/`에 둔다(스키마 검사만).
  - **FX12 (2026-12-26):** `time_series`에 선택 속성 `time_zone`(버킷 원점의 시간대, §3.8 3.8a, §4 4.21, common.schema.json `TimeZone`)을 더했다.
    "새 선택 속성 추가"라 **`version`은 `"v0"` 그대로다.** 생략한 질의는 뜻이 그대로다(UTC 내림) — 대시보드·관제의 짧은 간격 추이는 이 속성을 넣지 않아 바뀌지 않는다.
    보고서(화면·서버 PDF/Excel)가 시스템 시간대를 넣어 1일·6시간 막대가 달력 하루와 맞는다(spec/content/README.md §4.3). 이 속성을 모르는 엔진은 루트·집계의
    `additionalProperties: false`로 거절한다 — 조용히 UTC 날로 답하지 않는다. 예제 q29는 엔진 대조 시험이 모든 엔진에서 돌리므로 엔진 구현과 함께 넣는다.
  - **S11-IA (2026-12-09):** 목록 필드(`string[]`·`int64[]`)는 필터와 검색 `fields`에만 쓴다(§4 4.15, §3 3.16 고침, sources.json `filter_only`).
    H15 남은 문제 1의 lead 결정 (a). **`version`은 `"v0"` 그대로다** — 이유는 §4 4.15 아래 "버전"(쓰는 질의가 없고 기본 엔진은 이미 거절했다).

## 10. 미결정

| # | 항목 | 결정 시점 |
|---|---|---|
| ~~I1~~ | **결정됨(S28).** `LiteralType`에 `cidr`를 더했다(§3.8, 4.20). 전송 범위 조건이 CIDR을 요구했다(forwarding.md FW-D8, K1 남은 문제 1). DSL 문법(검색창에 `10.0.0.0/8` 쓰기)은 아직 없다 — spec/dsl 후속 | 닫힘 (S28 → K1 후속·H·G) |
| I2 | **상대 시각**(`now-1h`). v0는 절대 시각만. J가 클라이언트에서 풀어서 보낸다 | 저장 검색·알람 룰 착수 시(단계 2). 룰은 상대 시각이 필요하다 |
| ~~I3~~ | **결정됨.** A1이 타입·필드에 `collation`(`ci`·`cs`·`n/a`)과 `normalize`를 두었고(schema/README.md §8), `eq`·`ne`·`in`은 H5가 반영했다. 순서 비교·집계 차원·`distinct_count`·정렬은 S4가 §3 3.13~3.19, §3.1로 정했다 | 닫힘 (A1 → H5 → S4) |
| I4 | `url`, `session_id`를 공통·카테고리 필드로 올릴지 | A1 |
| I5 | `action`·`proto`·`category`·`severity`의 값이 코드값인지 라벨인지 | A1 |
| I6 | 필터 트리 깊이·노드 수 상한의 구체값 | H1 (엔진 상한으로 정하고 capability로 노출) |
| ~~I7~~ | **결정됨.** `min`·`max`·`avg`를 지표로 더했다(§3.2, S7). 보안 콘텐츠 명세 G3가 요구했다 | 닫힘 (S7 → H14·F11) |
| I8 | 실시간 탐지 룰의 **윈도우·시퀀스 연산자**(docs/architecture.md §4.5). v0 범위 밖 | 단계 2 realtime 착수 시. 같은 `FilterNode`를 확장할지 별도 스키마로 둘지 함께 결정 |
| I9 | 기간 비교(docs/architecture.md §6.3)를 IR 하나로 표현할지, 질의 두 번으로 둘지 | H1 |
| ~~I11~~ | **결정됨.** 공격 단위 행을 IR로 읽는 길 — 원천 `source: "attacks"`(§3.3). 대안이던 IR `having`(CT-Q1 (a))은 "진행 중"을 표현할 지표가 없어 결국 새 지표가 필요했고, 전용 엔드포인트는 엔진 중립·엔진 비교에서 벗어났다(F11 결정 필요 1) | 닫힘 (S8 → H·A·J 후속, S8.md) |
| I12 | **원문 자유 검색**(필드를 고르지 않고 원문 `raw` 전체에서 낱말 찾기 — I3 검색 종류 `free_text`). S15에 넣지 않았다: 원문에 전문 색인이 없어 지금 하면 원문 전체를 훑는다(F10 남은 문제 4). 하려면 저장 쪽 색인(ClickHouse 원문 칸 `tokenbf_v1`·`ngrambf_v1`·전문 색인, Lucene 분석 필드)과 그 **저장 비용·적재 속도 손실·질의 시간**을 먼저 재야 한다(I) | I가 원문 색인 후보별 크기·적재·질의 비용을 잰 뒤. 그다음 IR에 `text_match`(낱말, 원문 대상) 같은 연산을 더할지 결정 |
| I10 | `ci` 비교 키의 **ASCII 밖 소문자 접기 규칙.** 기준 구현·Lucene은 Java `toLowerCase(Locale.ROOT)`, ClickHouse는 `lowerUTF8`라 일부 글자(예: `İ` U+0130, 낱말 끝 시그마)에서 키가 갈릴 수 있다. ASCII 범위는 세 엔진이 같다. 한글은 대소문자가 없어 영향이 없다 | 대조 테스트나 실제 데이터에서 ASCII 밖 대소문자 차이가 확인되면. 후보: 코드 포인트별 단순 소문자 매핑(UnicodeData)으로 규칙을 좁히고 Java 쪽을 맞춘다 |
