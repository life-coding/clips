# spec/ir — 필터·집계 IR v0

> 상태: **v0** (작업 F4).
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
| [examples/search/](examples/search) | `query.schema.json`에 맞는 예제 8개 | |
| [examples/stats/](examples/stats) | `aggregation.schema.json`에 맞는 예제 8개 | |

- JSON Schema **draft 2020-12**.
- `$id` 네임스페이스(`https://clipsplatform.dev/spec/ir/v0/`)는 **임시값**이다. Java 패키지 루트와 함께 확정 후 일괄 변경한다(AGENTS.md §2). 파일 사이의 `$ref`는 상대 경로(`common.schema.json#/$defs/...`)이므로 네임스페이스가 바뀌어도 참조는 그대로다.
- `common.schema.json`은 작업 문서(F4 §2)의 파일 목록에 없던 **추가 파일**이다. 같은 정의를 세 파일에 복사하면 반드시 어긋나기 때문에 공유 `$defs`로 뺐다.

## 3. 의미 규칙

스키마가 **모양**을 정하고, 이 절이 **뜻**을 정한다. 엔진 구현(F·G)과 기준 구현(`InMemoryQueryEngine`, H)은 여기를 따른다.

| # | 규칙 |
|---|---|
| 3.1 | **값이 없는 필드에 대한 모든 비교는 거짓이다.** `eq`, `ne`, `lt`, `in`, `range`, `contains`, `starts_with` 모두 그렇다. 3값 논리(NULL)를 쓰지 않는다 |
| 3.2 | 따라서 "없거나 다르다"는 `{"op":"not","node":{"op":"eq",...}}`로, "있고 다르다"는 `ne`로 표현한다. **`ne`와 `not`+`eq`는 다르다** |
| 3.3 | `exists`는 Journal 레코드에 그 `Field`가 담겼는지와 같은 뜻이다(spec/journal/README.md §2: 값이 없는 필드는 담지 않는다) |
| 3.4 | 시간 범위는 **반열린 구간 `[from, to)`** 다. `range`의 기본 경계도 같다(`include_from: true`, `include_to: false`) |
| 3.5 | `contains`·`starts_with`는 **와일드카드를 해석하지 않는다.** 값을 그대로 찾는다. 사용자가 입력한 `*`를 이 연산으로 바꾸는 일은 DSL 파서(H)가 한다 |
| 3.6 | 문자열 비교의 기본은 **대소문자 구분 없음**(`case_sensitive: false`). `eq`·`in`의 대소문자 규칙은 필드 타입에 따른다(미결정 I3) |
| 3.7 | `ip` 리터럴의 `eq`는 **주소 완전 일치**다. IPv4와 IPv6는 서로 같지 않다(IPv4-mapped IPv6를 같다고 보지 않는다) |
| 3.8 | 시계열 버킷 경계는 **UTC 기준으로 `interval`에 맞춰 내림**한다. **비어 있는 버킷은 돌려주지 않는다**. 0으로 채우는 일은 호출자(J)가 한다 |
| 3.9 | `sort`를 생략한 검색은 `[{"field":"event_time","order":"desc"}]`와 같다 |
| 3.10 | 커서는 **불투명**하다. 커서를 만든 질의와 `time_range`·`filter`·`sort`가 다르면 엔진은 거절한다 |
| 3.11 | `limit`은 질의가 요청하는 상한이다. 실행 계층은 더 낮은 자기 상한을 적용할 수 있고, 그러면 응답 `meta.truncated`를 세운다 |
| 3.12 | `$comment`는 사람이 읽는 설명이다. 엔진은 **무시한다** |

## 4. 스키마가 강제하지 못하는 규칙 (엔진이 검사한다)

이 조건을 어긴 질의는 **스키마 검증을 통과하지만 실행에서 거절**되어야 한다. 오류는 RFC 9457 형식으로 돌려준다(spec/openapi/common.yaml).

| # | 규칙 | 문제 유형 |
|---|---|---|
| 4.1 | `in.values`의 모든 리터럴은 같은 `type`이어야 한다 | `urn:problem:data.query.literal-type-mismatch` |
| 4.2 | `range.from`과 `range.to`가 둘 다 있으면 같은 `type`이어야 한다 | 같음 |
| 4.3 | 리터럴 타입이 필드의 선언 타입과 호환되어야 한다(필드 타입은 A1이 소유) | `urn:problem:data.query.field-type-mismatch` |
| 4.4 | `lt`·`lte`·`gt`·`gte`는 순서가 있는 타입에만. `bool`에는 쓸 수 없다 | 같음 |
| 4.5 | `contains`·`starts_with`는 문자열 타입 필드에만 | 같음 |
| 4.6 | 쓰인 필드 이름이 실제로 존재해야 한다(공통 모델·카테고리·장비 고유·별칭 중 하나) | `urn:problem:data.query.unknown-field` |
| 4.7 | `time_range.from < time_range.to` | `urn:problem:data.query.invalid-time-range` |
| 4.8 | 필터 트리 깊이와 노드 수가 엔진 상한 이내여야 한다 | `urn:problem:data.query.query-too-complex` |
| 4.9 | `AggSortKey.key`가 차원 필드 이름이거나 지표 컬럼 이름이어야 한다 | `urn:problem:data.query.unknown-sort-key` |
| 4.10 | 엔진이 지원하지 않는 기능(예: `approximate: false`, 흔하지 않은 `interval`)은 명확히 거절한다 | `urn:problem:data.query.unsupported-capability` (spec/interfaces/query-engine.md §5) |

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

`count`·`distinct_count` 집계(1행 1열)의 컬럼 이름은 각각 `count`, `distinct_<field>`다.
`alias`가 차원 이름과 겹치면 엔진은 질의를 거절한다.

## 6. 필드 이름은 A 흐름이 소유한다

IR의 좌변은 **공통 모델 필드 이름**(`schema/model`, A1)이다. 이 스키마는 **문자 규칙만** 정하고(`^[A-Za-z_][A-Za-z0-9_.-]*$`), 어떤 이름이 유효한지는 스키마 레지스트리가 정한다. 장비 고유 필드와 별칭도 같은 이름 공간을 쓴다(A1 §2 별칭 표).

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

## 8. 검증

```bash
go test ./spec/verify/...     # 예제 16개가 해당 스키마를 통과하는지, 금지 질의가 거절되는지
```

검증기는 **`format` 단정을 켠다**(`date-time`, `ipv4`, `ipv6`). 엔진도 같게 동작해야 한다.

## 9. 버전과 변경 규칙

- 버전: **v0**. 루트 문서의 `version`은 `"v0"` 상수이며 생략할 수 없다.
- 같은 메이저 버전에서 **허용**(추가만, ADR-0008): 새 필터 `op` 추가, 새 집계 `kind` 추가, 새 `MetricOp` 추가, 새 선택 속성 추가, 새 `LiteralType` 추가.
- 같은 메이저 버전에서 **금지**: 속성 이름·타입·의미 변경, 필수 속성 추가, 기본값 변경, `op`·`kind` 삭제, §3 의미 규칙 변경.
- 루트 스키마는 `additionalProperties: false`다. 새 속성을 추가하면 **스키마와 검증기를 함께 올린다**(둘이 같은 저장소에 있다). 구현은 모르는 속성을 만나면 거절한다.
- 바꿔야 하면 구현을 멈추고 `spec/` 단독 PR로 먼저 제안한다(AGENTS.md §5.4, docs/plan.md §6.2).

## 10. 미결정

| # | 항목 | 결정 시점 |
|---|---|---|
| I1 | **CIDR 대역 일치**(`src_ip in 10.0.0.0/8`). v0에 없다. H1의 DSL v0 범위에도 없다 | H1 착수 후. 검색 화면에서 대역 조건 요구가 확인되면 `LiteralType`에 `cidr` 추가(같은 버전에서 추가 가능) |
| I2 | **상대 시각**(`now-1h`). v0는 절대 시각만. J가 클라이언트에서 풀어서 보낸다 | 저장 검색·알람 룰 착수 시(단계 2). 룰은 상대 시각이 필요하다 |
| I3 | `eq`·`in`의 대소문자 구분 기본값. 현재는 "필드 타입에 따른다"로만 적혀 있다 | A1이 필드 타입에 `collation`을 둘지 정한 뒤 |
| I4 | `url`, `session_id`를 공통·카테고리 필드로 올릴지 | A1 |
| I5 | `action`·`proto`·`category`·`severity`의 값이 코드값인지 라벨인지 | A1 |
| I6 | 필터 트리 깊이·노드 수 상한의 구체값 | H1 (엔진 상한으로 정하고 capability로 노출) |
| I7 | `min`·`max`·`avg` 지표. v0는 `count`·`distinct_count`·`sum`만 | H1·J1에서 통계 화면 요구가 확인되면 추가(같은 버전에서 추가 가능) |
| I8 | 실시간 탐지 룰의 **윈도우·시퀀스 연산자**(docs/architecture.md §4.5). v0 범위 밖 | 단계 2 realtime 착수 시. 같은 `FilterNode`를 확장할지 별도 스키마로 둘지 함께 결정 |
| I9 | 기간 비교(docs/architecture.md §6.3)를 IR 하나로 표현할지, 질의 두 번으로 둘지 | H1 |
