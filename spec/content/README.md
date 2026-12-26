# spec/content — 콘텐츠 팩 형식 v0

> 상태: **v0** (작업 S6, 2026-12-09). 같은 버전 추가: `row_filter`(§4.9, A13b, 2026-12-09), 원천 `from: attacks`(§4.11)·화면 인자 범위 적용과 `ignore_params`(§4.10) (S8, 2026-12-09). 계산한 칸 `derive`(§4.12)·장비 상태 숫자 타일 `row_count`(§4.13)·기준선 `ref_lines`·값별 드릴다운 `routes`(§4.14) (S10, 2026-12-09). 화면 보기(탭·고르개)·위젯 갈래·누르기 동작·개체 사전과 옆 패널·필터 알약(§4.16~§4.20) (S11-IA, 2026-12-09 — [security-content-v2.md](../../docs/spec/security-content-v2.md) SC2-D15~D21). 보조 질의·기준선 띠·좋고 나쁨 방향·위험 점수·단계 잇기·전중후 비교·겹쳐 그리기·히트맵·행 추이·카드 장비 유형 칩·질의 예산(§4.21~§4.28) (S11, 2026-12-10 — SC2-D2·D3·D10, SC2-R1·R2·R5~R7·R9, SC2-N1·N2).
> 기준 문서: [docs/spec/security-content.md](../../docs/spec/security-content.md) 확정 v1 — §4.6(위젯 정의를 콘텐츠로), §4.7(화면 연결), 결정 SC-D1·D4·D6·D7·D9 · ADR-0008 · ADR-0009
> 쓰는 쪽: A13(콘텐츠 파일 작성), H14(콘텐츠 API·펼치기), J14(화면·공통 부품). API는 [openapi/content.yaml](../openapi/content.yaml).

> 쉬운 요약: "Monitor › DDoS 화면에 공격 타임라인이 있다" 같은 장비별 화면 지식을 **코드가 아니라 JSON 파일**로 둔다.
> 위젯 파일 하나 = 질문 하나에 답하는 질의 하나 + 그리는 법 하나 + 눌렀을 때 갈 곳. 화면 파일 하나 = 메뉴 자리 + 위젯 배치.
> 이 디렉터리는 그 파일의 **형식**(JSON Schema)과 규칙만 정한다. 실제 파일은 `schema/content/`(A 흐름)에 있다.

## 1. 위치

| 자리 | 무엇 | 누가 |
|---|---|---|
| `spec/content/*.schema.json` | 형식(JSON Schema 2020-12). 흐름 사이 계약이라 `spec/`에 둔다(AGENTS.md §5.4) | spec(S6) |
| `spec/content/examples/` | 형식을 보이는 예제 한 벌(상수 1, 위젯 22, 화면 6). Go·Java 테스트가 예제를 검사한다 | spec |
| `schema/content/constants.json`, `widgets/<id>.json`, `boards/<id>.json` | **실제 콘텐츠**(SC-D1 a) | A13 |
| `schema/gen/json/content-pack.json` | 묶음 생성물(§7) | A13이 생성기에 더한다 |

형식 파일을 `schema/content/`가 아니라 `spec/content/`에 둔 이유: 콘텐츠를 쓰는 쪽(A)·펼치는 쪽(H)·그리는 쪽(J)이 함께 보는
계약이고, OpenAPI(`content.yaml`)가 `x-json-schema`로 이 파일을 가리킨다. IR(`spec/ir`)과 같은 자리 규칙이다.

## 2. 파일

| 파일 | 내용 | 콘텐츠 파일 |
|---|---|---|
| [common.schema.json](common.schema.json) | 공유 정의: ID·이름 규칙, `Scope`, `ContentFilter`(조건 목록), `ConstRef`, `RelativeRange`, `RefreshSeconds`, `Column`, `Measure`, `Unit` | 아니다 |
| [widget.schema.json](widget.schema.json) | 위젯 하나 | `widgets/<id>.json` |
| [board.schema.json](board.schema.json) | 화면 하나 | `boards/<id>.json` |
| [constants.schema.json](constants.schema.json) | 이름 있는 조건(SC-D9 고위험) | `constants.json` |
| [alert-rule.schema.json](alert-rule.schema.json) | **S24.** 알람 룰 하나(기본 알람 — alerting.md §4.4, AN-K3). 사용자 룰도 같은 칸을 API로 받는다(openapi/alerting.yaml) | `alerts/<id>.json` |

- `$id` 네임스페이스 `https://clipsplatform.dev/spec/content/v0/`는 **임시값**이다(spec/ir/README.md §2와 같다).
- IR은 `$id`(`https://clipsplatform.dev/spec/ir/v0/...`)로 가리킨다. 콘텐츠의 질의 부분은 **IR 스키마 그대로** 검증된다 — 두 곳에 적지 않는다.

## 3. 형식 요약

### 3.1 위젯 (`widgets/<id>.json`)

| 칸 | 필수 | 뜻 | 예 (M-FW1) |
|---|---|---|---|
| `version` | 예 | `"v0"` | |
| `id` | 예 | `<묶음>.<이름>`, 파일 이름 = `<id>.json` | `fw.allow_deny_trend` |
| `spec_ref` | | 명세 번호(추적용) | `M-FW1` |
| `title`, `question` | 예 | 제목, 답하는 질문(ⓘ). 번역은 화면 몫 | |
| `scope` | | `category`·`device_type`(이름)·`module`(키). **질의 조건**이자 **쓸 수 있는 필드의 범위**(§4.2, V3) | `{ "category": "traffic" }` |
| `source` | 예 | 데이터 원천. `kind` = `stats`(IR 집계) · `search`(IR 검색) · `device_status`(장비 수신 상태) · `alerts`(알람 목록, CC1 §4.35) · `device_outages`(기간 안 장비별 끊긴 시간, H39) · `alert_summary`(기간 알람 요약, FX12 §4.36). IR 원천은 `from`(`records` 기본 · `attacks` = 공격 단위 행, §4.11) | `stats` + `time_series` |
| `basis` | | `rollup` / `raw`. 작성자의 기대(SC-N1 "원본" 표시). 실제는 응답 `meta.from_rollup` | `rollup` |
| `requires` | | 질의 모양으로 알 수 없는 전제 기능(§4.5) | `["store.category.metrics"]` |
| `viz` | 예 | 그리는 법 `kind` = `stat`·`line`·`stacked_bar`·`mirror_area`·`gantt`·`top_table`·`matrix`·`bar`·`list` · S11 `heatmap_week`·`chain`·`phase_compare`·`layers` + 칸 묶기. 화면 계산 `derive`(§4.12), 기준선 `ref_lines`(§4.14), S11 기준선 띠 `baseline`·`delta_polarity`(§4.22), 점수 `score`(§4.23), 행 추이 `row_trend`·`rank_change`(§4.26) | `line`, `series: action` |
| `device_types` | | S11: 카드 머리 장비 유형 칩에 쓸 유형 이름(질의 조건 아님, §4.27) | `["NGFW", "IPS"]` |
| `refresh_s` | | 0(누를 때만) 또는 5~3600. 없으면 화면 값 | |
| `drilldown` | | 대상(`board` 또는 내장 `screen`) + 넘길 값(`pass`) + 조건 + 기간 + 값별 대상(`routes`, §4.14) | `search`, `pass action→action` |

원천별 칸:

| `source.kind` | 칸 | 결과 칸(그리는 법이 가리키는 이름) |
|---|---|---|
| `stats` | `from`, `filter`(조건 목록), `aggregation`(**IR `Aggregation` 그대로**), `auto_interval`, `compare`. S11: `inputs`(보조 질의 ≤ 2), `then`, `bind`, `time.anchor`(§4.21) | spec/ir/README.md §5: 차원 = 필드 이름, `bucket_start`, 지표 = `alias` 또는 기본 이름(`count`, `sum_<필드>`, `distinct_<필드>`) |
| `search` | `from`, `filter`, `sort`(IR `SortKey`), `limit` 1~100, `fields` | `fields`(없으면 범위의 모든 이름) |
| `device_status` | `state`, `limit` 1~1000(목록은 100 이하 권장) | device-registry.yaml `DeviceReceiveStatus` 속성. 숫자 타일이면 + `row_count`(§4.13) |
| `alerts` (CC1) | `handling_state`(기본 열린 알람), `condition_state`, `severity`, `rule_kind`, `rule_ids` ≤ 3, `sort`, `range`, `limit` 1~1000 | alerting.yaml `Alert`의 홑값 속성(§4.35). 숫자 타일·막대면 + `row_count` |
| `alert_summary` (FX12) | `rule_kind`, `compare` | alerting.yaml `AlertPeriodSummary`의 `raised`, `resolved`, `open_at_end`, `mean_resolve_seconds` — 한 행(§4.36) |
| `device_outages` (H39) | `limit` 1~1000 | device-registry.yaml `DeviceOutage`(`device_id`·`name`·`device_type_code`·`outage_seconds`·`outages`·`open`), 끊긴 시간 긴 장비부터. 화면 기간을 `from`·`to`로, 보기의 장비 유형(7번)을 `device_type_code`로 넘긴다. 1~6·8은 적용하지 않는다 |

### 3.2 화면 (`boards/<id>.json`)

| 칸 | 필수 | 뜻 |
|---|---|---|
| `version`, `id`, `title`, `description`, `spec_ref` | id·title·version | |
| `menu` | | `section`(dashboard·monitor·analysis·report) + `order` + `label`. **없으면 드릴다운 전용**(SC-D7). `tab`(+ `tab_label`)이 있으면 **탭 보드** — 구역의 탭 줄 [통합] [유형…]의 한 탭(§4.34, J39) |
| `device_types` | | 장비 유형 이름 목록. 질의 조건 + 장비 고르개 목록 + **흐리게 보이기**(SC-D4) |
| `device_selector` | | 장비 고르개(전체 / 한 대, SC-R4). `device_types`가 있어야 한다 |
| `time` | 예 | `default_range`(`24h`), `ranges`, `max_range`. 모든 위젯이 같은 기간(SC-R10) |
| `refresh_s` | | 위젯 기본 새로고침 |
| `params` | | 드릴다운 인자: `name`, `type`(IR 리터럴 타입), `fields`(위젯마다 범위에 있는 것만, 여럿이면 `or` — §4.10), `required` |
| `filter` | | 모든 위젯에 더하는 조건 |
| `layout` | 예 | 12칸 격자: `items[]` = `widget`, `x`, `y`, `w`, `h`, (`refresh_s`), (`ignore_params` — 이 자리에 붙이지 않을 인자, §4.10) |
| `badge` | | 탭 보드의 탭 머리 숫자(보기 `badge`와 같은 모양, §4.34) |

### 3.3 상수 (`constants.json`)

`constants.<이름>` = `title`, `description`, `filter`(IR 필터 노드 하나). 위젯·화면의 조건 목록에서 `{"const_ref": "<이름>"}`로 쓴다.
SC-D9의 고위험은 `high_severity` = `severity in [4,5,6]`이다(예제 [constants.json](examples/constants.json)).

### 3.4 명세 초안(§4.6)에서 바뀐 것과 이유

| 초안 | 이 형식 | 이유 |
|---|---|---|
| `query` = IR + 자리표시자(`$time_range`, `$devices`) | `source.filter`(조건 **목록**) + `source.aggregation`(IR 그대로). 기간·장비 고르개는 화면이 §4.2 규칙으로 더한다 | IR 안에 자리표시자를 두면 IR 스키마로 검증할 수 없다. 목록 한 칸으로 빼면 IR은 고치지 않고 그대로 검증된다 |
| 상수 표기 없음 | `{"const_ref": "high_severity"}` | SC-D9 "콘텐츠의 상수로 둔다". 같은 이유로 IR 안이 아니라 조건 목록의 항목이다 |
| `requires` = 필드·롤업·IR 기능 | 필드·IR 지표는 생성기·server가 **질의에서 뽑는다**. `requires`에는 뽑을 수 없는 것만(§4.5) | 두 번 적으면 어긋난다 |
| `viz`에 `geo` | 1차 목록에서 뺐다. `bar`·`list` 추가 | 지도는 G10(3차). D6·D10은 막대, M-IPS6·D11·D12는 목록이 필요하다. 부품은 같은 버전에서 **추가**할 수 있다(§8) |
| `drilldown.add_filter: "$clicked"` | `pass: [{column, to}]` | 누른 행의 **어느 칸**을 대상의 **어느 인자·필드**로 넘기는지 적어야 생성기가 양쪽이 있는지 검사할 수 있다(V7) |

## 4. 뜻 규칙 (server·화면이 따른다)

### 4.1 펼치기 (H14)

server는 원천 파일을 읽어 아래를 한 뒤 `GET /api/v1/content/boards/{id}`로 준다(content.yaml `Board`).

1. 장비 유형 이름 → 코드, 모듈 키 → `module_id` 코드(사전). 사용자 정의 장비 유형(1000+)은 내장 화면 이름에 없으므로 자기 화면이 없다 — Dashboard만 받는다(§4.6 규칙 4).
2. 상수 참조를 IR 노드로 바꾼다.
3. §4.2의 **정적 부분**을 합쳐 `source.request.filter` 하나로 만든다.
4. 사용 가능 여부를 계산한다(§4.5). 화면의 `enabled`는 테넌트 장비 대장에서 계산한다(SC-D4).

### 4.2 질의 조립 순서

최종 조건 = 아래 항목 중 **있는 것만** 이 순서대로 `and`로 묶은 것. 하나뿐이면 `and` 없이 그 노드, 하나도 없으면 `filter`를 뺀다.

| # | 항목 | 만드는 쪽 | IR |
|---|---|---|---|
| 1 | 화면 `device_types` | server(정적) | `{"op":"in","field":"device_type","values":[int64 코드…]}` |
| 2 | 화면 `filter` 항목들 | server | 상수를 푼 노드들 |
| 3 | 위젯 `scope` | server | `category` → `eq` string, `device_type` → `eq` int64 코드, `module` → `eq` `module_id` int64 코드. `from: attacks`면 `device_type`만 있을 수 있다(§4.11) |
| 4 | 위젯 `source.filter` 항목들 | server | 상수를 푼 노드들 |
| 5 | 장비 고르개에서 한 대 | 화면(동적) | `{"op":"eq","field":"device_id","value":{"type":"int64",…}}` |
| 6 | 화면 인자 `p.<이름>`마다 | 화면 | 그 자리의 적용 필드(content.yaml `LayoutItem.param_fields`, §4.10)가 하나면 `eq`, 여럿이면 `or` of `eq`, 비었으면 붙이지 않는다. 리터럴 타입 = 인자 `type` |
| 7 | 보기의 장비 유형 (S11-IA, §4.16) | 화면(동적) | 장비 유형 보기이고 자리가 `global`이 아니면 `{"op":"in","field":"device_type","values":[int64 코드…]}`(content.yaml `BoardView.device_types`). 통합 보기·`page`·`drawer` 화면은 없음 |
| 8 | 필터 알약마다 (S11-IA, §4.20) | 화면(동적) | 켜진 알약 중 이 자리에 붙는 것(`LayoutItem.filter_fields`). 필드 알약 `=`: 값 하나 `eq`, 여럿 `in` / `≠`: `{"op":"not","node":<eq 또는 in>}`. 상수 알약: 상수 노드(반전이면 `not`) |

- 1~4가 `source.request.filter`(정적), 5~8은 화면이 `and(request.filter, 5, 6, 7, 8)`으로 더한다. 7·8은 S11-IA가 **끝에 더한** 것이라 1~6의 순서는 그대로다(§8).
- `time_range` = 화면 기간, `field: event_time`. 상대 기간은 화면이 지금 시각에서 풀어 절대 시각으로 보낸다(IR I2).
- 테넌트·site는 넣지 않는다 — 실행 API가 주입한다(SC-N6). 콘텐츠에 `tenant_id`·`site_id`가 있으면 생성기가 거절한다(V3).
- `device_status` 원천에는 1~6·8과 기간을 적용하지 않는다(그 API에 인자가 없다). **7번(보기의 장비 유형)만** 붙는다 — IR 노드가 아니라 `GET /api/v1/devices/status`의 질의 인자 `device_type_code`를 보기 코드마다 한 번씩 넣는다(H37). `global` 자리·통합 보기는 넣지 않는다(7번과 같다).
- `alerts` 원천(CC1, §4.35)에는 1~6·8을 적용하지 않는다(알람 목록 API에 그런 인자가 없다). **7번(보기의 장비 유형)과 아래 탭 보드의 유형만** `device_status`와 같이 `GET /api/v1/alerts`의 질의 인자 `device_type_code`로 넣는다(FC1 — server가 룰 `applies_to`로 고른다). 콘텐츠의 `rule_ids`는 더 좁힐 때만 쓴다(선택). 기간은 `range: board`일 때만 `from`·`to`로 넘긴다.
- **장비 유형 탭 보드(§4.34, J39)**: 1번(화면 `device_types`)은 IR이라 `device_status` 원천에 닿지 않는다. 그래서 `menu.tab`이 `overview`가 아닌 탭 보드에서는 화면이 보드 `device_types`의 코드를 `device_type_code`로 넣는다(보기의 7번과 같은 뜻 — 방화벽 탭의 "수신 끊긴 장비"에는 방화벽 장비만). `alerts` 원천도 같다(FC1 — 방화벽 탭의 알람에는 방화벽에 걸린 룰의 알람만). 탭 보드에는 `global` 자리를 두지 않는다(V34 — 1번은 정적이라 풀 수 없다). 통합 탭·탭이 아닌 `page` 화면은 전과 같다(넣지 않는다).

### 4.3 시계열 간격과 비교

**`auto_interval: true`** 이면 화면이 `interval`을 아래 사다리에서 **버킷 수가 360 이하가 되는 가장 작은 값**으로 바꾼다. 거짓이면 적힌 값 그대로.

`1m → 5m → 15m → 1h → 6h → 1d`

- 1m·1h·1d는 롤업 단위다(spec/ir common `Interval`: 엔진은 1m·5m·1h·1d를 반드시 지원). 15m·6h를 엔진이 거절하면(`unsupported-capability`) 화면은 다음 칸으로 올린다.
- 예: 24시간 → 5m(288개), 7일 → 1h(168개), 30일 → 6h(120개; 거절되면 1d).

**버킷 시간대 (FX12).** 보고서 구역(`menu.section = report`) 보드의 시계열은 화면과 server 보고서(PDF·Excel) 모두 `aggregation.time_zone`에 **시스템 시간대**(docs/spec/report.md RP-N9, 보고서 API `time_zone`)를 넣는다 — 1일·6시간 막대가 그 시간대의 달력 하루에서 시작한다(spec/ir README §3.8 3.8a). 빈 버킷을 0으로 채우는 버킷 목록도 같은 규칙(그 시간대 자정에서 간격씩)으로 만든다. 위젯 정의에 `time_zone`을 적지 않는다(설치마다 다르다). 보고서 밖 보드(대시보드·관제·분석)는 넣지 않는다 — 지금처럼 UTC 내림이고, 짧은 간격(1m·5m·15m·1h)은 정시 오프셋 시간대에서 결과가 같다.

**`compare: previous_period`**(stat 전용, V10)면 화면이 같은 요청을 `[from − (to − from), from)`으로 한 번 더 보낸다. 표시: 변화 건수·%; 비교 값이 0이거나 없으면 "비교 불가"(SC-R2).

### 4.4 드릴다운과 주소

| `target` | 넘기는 것 | 화면이 하는 일 |
|---|---|---|
| `{"board": "<id>"}` | `pass[].to` = 대상 화면의 `params[].name` | 그 화면을 연다. 인자는 주소 `p.<이름>`. 대상의 `required` 인자는 모두 넘겨야 한다(V7) |
| `{"screen": "search"}` | `pass[].to` = 필드 이름 → `eq` 조건, + `drilldown.filter`(상수 풀림) | Search(`#/search?s=`)를 그 조건·기간으로 연다 |
| `{"screen": "log_detail"}` | 없음 | 누른 로그 한 건(검색 원천에서만) |
| `{"screen": "monitor.devices"}` | 없음 | Monitor › Devices |

- `time: board`면 지금 화면 기간을, `clicked_bucket`이면 누른 버킷 `[bucket_start, bucket_start + interval)`을 들고 간다(시계열 원천에서만).
- 누른 값의 리터럴 타입: 대상 인자의 `type`(화면 대상) 또는 필드 색인의 타입(검색 대상).
- **화면 주소(SC-R10).** 콘텐츠 화면의 상태는 주소에 남긴다: `range=<상대 기간>` 또는 `from`·`to`(RFC 3339), `device=<device_id>`, `p.<인자>=<값>`. 경로 모양(`#/board/<id>` 등)은 J14가 J10 라우팅에 맞춰 정한다.
- **S11-IA 주소 칸**(경로는 [navigation.md](../../docs/ui/navigation.md): `#/monitor/security`, `#/dashboard`, `#/analysis/investigate`).

| 칸 | 값 | 규칙 |
|---|---|---|
| `tab` | 보기 ID (`tabs` 화면) 또는 탭 키(탭 보드 `menu.tab`, §4.34) | 없거나 모르는 ID·숨은 보기(탭)면 기본 보기(통합). 숨은 보기(탭)를 가리켰으면 "＋ 다른 장비 유형" 목록을 연다 |
| `board` | 탭 안의 보드 ID (§4.34) | 한 탭에 보드가 여럿일 때만. 없거나 그 탭의 보드가 아니면 탭의 첫 보드 |
| `view` | 보기 ID (`selector` 화면) | 같음. 마지막에 고른 보기를 기억하지 않는다(SC2-D17) |
| `device` | 지금 보기의 장비 한 대 | 보기마다 따로 기억하고 주소에는 지금 보기의 것만(§4.16) |
| `f` | 알약 하나(여러 번 나온다) | `<필드>:<eq 또는 ne>:<값>[,<값>…][:<p, d 또는 pd>]` 또는 상수 `@<상수>:<eq 또는 ne>[:<플래그>]`. 값은 퍼센트 인코딩(RFC 3986 — `,` `:` `%`도 인코딩). `p` = 📌 모든 보기에 고정, `d` = 잠시 끔. 고정하지 않은 알약은 **그 보기의 것**이라 `tab`·`view`가 바뀌면 주소에서 빠지고 보기마다 기억된다 |
| `peek` | `<개체 종류>:<값>`(값 퍼센트 인코딩) | 옆 패널. 스택은 마지막 것만 남긴다 |
| `entity`·`v` | 조사 화면(`#/analysis/investigate`)의 개체 종류·값 | 개체 사전의 `page` 화면을 인자 = `v`로 그린다 |

주소에서 읽은 값은 장비가 보낸 문자열일 수 있다(SC2-N7): 필드는 `Board.filter_fields`에 있는 것만, 상수는 콘텐츠 상수만, 값은 IR 리터럴로만 쓰고(질의 문자열에 꿰지 않는다), 값 256자·알약 20개를 넘으면 그 알약을 버린다. 개체 종류는 개체 사전의 것만.

### 4.5 사용 가능 여부와 `requires`

server는 위젯마다 지금 실행할 수 있는지 보고 `availability`를 준다. `unavailable`이면 화면은 "데이터 없음(이유)"을 그리고 **질의하지 않는다**.

| 판단 | 이유 코드 | 어디서 |
|---|---|---|
| 질의가 쓰는 IR 지표 연산(`min`·`max`·`avg` — S7)을 지금 엔진이 못 한다 | `capability_missing` | 질의에서 뽑는다 |
| 질의의 IR 원천(`from: attacks` — S8)을 지금 엔진이 못 한다(`capabilities().sources`) | `capability_missing` | 질의에서 뽑는다 |
| 질의·그리는 법이 쓰는 필드가 지금 레지스트리에 없다 | `field_missing` | 질의에서 뽑는다 |
| `requires`의 값을 지금 못 한다 | `capability_missing` | 아래 표 |

`requires` 값 목록(생성기가 이 밖의 값을 거절한다, V9). 값 추가는 이 표와 `ContentPack.KNOWN_CAPABILITIES`를 함께 고친다.

| 값 | 뜻 | 쓰는 곳 |
|---|---|---|
| `ir.metric.min`, `ir.metric.max`, `ir.metric.avg` | 엔진이 그 지표를 실행한다(S7 → H14). 질의에서 뽑을 수 있으므로 보통 적지 않는다 — 화면에서 따로 계산하는 값이 그 지표를 전제할 때만 | M-DD1 |
| `store.category.<카테고리>` | 그 카테고리의 원본 테이블이 있다(`table.categories`) — 카운터(`metrics`, F11)·G6 카테고리처럼 필드는 있어도 저장하지 않는 카테고리 | M-DD5·DD6(F11 전에는 "카운터 로그 저장 필요") |

### 4.6 메뉴 섞기

메뉴 = 내장 화면 + `GET /api/v1/content/boards`의 `menu`가 있는 화면. 같은 구역에서 `order` 오름차순. 내장 화면의 `order`는 아래로 고정한다(콘텐츠는 이 값을 피한다).

| 구역 | 내장 화면(order) | 콘텐츠 화면 예(order) |
|---|---|---|
| dashboard | – | Overview(10) |
| monitor | Devices(10), System(90) | Firewall(20), IPS(30), DDoS(40) — §4.7 순서 "Devices · Firewall · IPS · DDoS · System" |
| analysis | Statistics(90) | 대상 조사(10), DDoS 공격 이력(20) — SC-D7 |
| report | – | (3차) |

`enabled: false` 화면은 흐리게 보이고, 열면 위젯 대신 "이 유형의 장비를 등록하면 보입니다 — System › Devices" 안내를 둔다(SC-D4).

**S11-IA (SC2-D15~D18).** Monitor의 장비 유형별 화면(Firewall·IPS·DDoS)은 `tabs` 화면 하나("보안 관제", 보기 = 통합·방화벽·IPS·DDoS)로 모이고,
Dashboard는 `selector` 화면 하나, Analysis는 개체 중심(조사 = 내장 화면 + 개체 사전의 `page` 화면, §4.19)이다. 흐린 메뉴(SC-D4)는 보기 단위의 숨김(SC2-D16, §4.16)으로 바뀐다.
`drawer`·개체 `page` 화면은 메뉴를 두지 않는다. 옛 주소(`#/board/monitor.firewall` 등)의 바꿔 보내기는 navigation.md가 정한다.

**J39 (type-tabs T3).** 네 구역 모두 "한 화면의 보기" 대신 **메뉴 × 유형마다 보드 파일 하나**(탭 보드, `menu.tab`)로 탭을 만든다 — 규칙은 §4.34. 탭 보드가 있는 구역은 메뉴에 **탭 화면 한 줄**(자리 = 그 구역 탭 보드의 가장 작은 `order`)로 나오고, 탭 보드 하나하나는 메뉴 줄이 되지 않는다. 내장 화면은 전처럼 메뉴 줄이다(탭 화면 글자·경로, 내장 도구를 통합 탭에서 여는 것(T5)은 navigation.md).

### 4.7 새로고침과 동시 질의

- 자리의 새로고침 = `layout.items[].refresh_s` → 위젯 `refresh_s` → 화면 `refresh_s` → 0. server가 고른 값을 `LayoutItem.refresh_s`로 준다.
- 화면이 보이지 않으면(탭 숨김) 멈춘다(SC-N3). 한 화면이 동시에 보내는 질의는 8개 이하로 줄 세운다(SC-N4). 같은 원천(`request`가 같은 위젯)은 한 번만 보낸다.

### 4.8 그리는 법 메모

| `kind` | 칸 | 메모 |
|---|---|---|
| `stat` | `value`, `tone`, `derive`, `row_filter` | `warn_when_nonzero` = D3 경고색. `derive`로 비율 타일(§4.12), 장비 상태 원천이면 `value.column = row_count`(§4.13) |
| `line`·`stacked_bar` | `measures`(1~4, 첫 값 기본·나머지 전환), `series`. `line`만: `derive`, `ref_lines` | `rate.multiplier`: 값 × 배수 ÷ 버킷 초. 바이트 합 → bps는 8 |
| `mirror_area` | + `split{column, up, down}`, `ref_lines`(`side`) | M-DD5: `split.column = stat_direction`(카운터의 방향 필드, spec/journal/expand.md), 위 `inbound`, 아래 `outbound`, `series = proto` |
| `gantt` | `row`, `bar`, `start`, `end`, `label`, `open_when{column, equals}` | M-DD1(S8 뒤): `from: attacks` + `group_by(zone, attack_id, attack_state)` + `min(attack_started_at)`→`started_at`, `max(attack_last_seen)`→`last_seen`; `open_when: {column: attack_state, equals: "open"}`(IR 예제 q17). S8 전 모양(원본 `min`·`max(event_time)` + `open_when phases = 1`)은 시작·계속 로그가 함께 온 진행 중 공격을 끝난 것으로 그린다 |
| `top_table`·`list` | `columns[]`(`bar`, `unit`), `row_filter{column, equals 또는 in}` | `list`: `highlight_new`, `hide_when_empty`(D12 띠 — 거른 뒤 행 수로), `tone`. `row_filter`: 화면이 받은 행 중 그 칸 값이 맞는 행만 그린다(CT-Q1 (b), §4.9) |
| `matrix` | `x`, `y`, `value` | M-FW6 |
| `bar` | `category`, `value`, `series`, `order`(`dictionary` = 사전 순서 고정, 위험도), `orientation` | D6·D10. 알람 원천이면 `value.column = row_count` — 받은 행을 `category` 값마다 센다(§4.35) |
| `heatmap_week` (S11) | `value`, `where`, `fold`, `week_start` | VA1. 원천 `time_series` `1h`(§4.26) |
| `chain` (S11) | `key`, `stages[]`(`input`, `where`, `per_key`, `first`, `last`, `count`), `tolerance_s`, `window`, `rows` | CO1·CO2(§4.24) |
| `phase_compare` (S11) | `rows[]`(`column`, `where`, `reduce`, `multiplier`, `vs_pre`, `delta_polarity`), `ratios[]` | DL1·DL4. 원천 `time_series` + `time.anchor`(§4.25) |
| `layers` (S11) | `layers[]`(`input`, `chart` = `line`·`stacked_bar`·`mirror_area`, `weight`), `shade` | DH1. 보조축 대신 쌓기(§4.25) |
| `stat` (S11 추가) | `reduce`(시계열 원천), `spark`, `delta_polarity`, `baseline` | BL1(§4.22) |
| `top_table` (S11 추가) | `score`, `row_trend`, `rank_change` | RK1·VA4(§4.23·§4.26) |

장비가 보낸 문자열(공격명·정책명 등)은 **글자로만** 그린다(SC-N5).

### 4.9 받은 행 거르기 (`row_filter`)

`top_table`·`list`의 선택 칸. 집계 뒤 조건(`HAVING`)이 IR에 없어서(CT-Q1) "진행 중인 공격만"처럼 **집계 결과의 행을 고르는** 일을 화면이 한다.

| 규칙 | 내용 |
|---|---|
| 모양 | `{"column": "<결과 칸>", "equals": <값>}` 또는 `{"column": …, "in": [<값>, …]}`(1~32개). 둘 중 하나만 |
| 비교 | 수는 수로(`1` = `1.0`), 문자열은 글자 그대로(대소문자 구분). 값이 `null`이거나 칸이 없는 행은 남기지 않는다 |
| 질의 | 바꾸지 않는다. 화면이 받은 행에서 거른다 — 그래서 원천 `limit`에 잘린 행은 볼 수 없다. 원천은 `limit`을 넉넉히(CT-Q1 추천의 1,000) 두고 진행 중 후보가 먼저 오게 정렬한다 |
| 순서·빈 결과 | 거른 뒤에도 원천 순서를 지킨다. `hide_when_empty`는 거른 뒤 행 수로 판단한다 |
| 검사 | `column`이 원천 결과 칸에 있다(V5) |
| 바뀔 때 | **공격 단위 행이 생겼다(S8, §4.11).** "진행 중"을 거르던 `row_filter phases = 1`은 `from: attacks` + 원천 `filter` `attack_state eq "open"`으로 옮기고 지운다(A 후속). 칸 자체는 형식에 남는다(§8 — 지우기 금지). 공격이 아닌 다른 "집계 뒤 조건"은 여전히 이 칸이나 IR `having`(CT-Q1 (a), 미정)으로 |

### 4.10 화면 인자의 적용 범위 (S8)

> 쉬운 요약: 공격 상세 화면(A-DD1)은 "공격 ID" 인자 하나로 DDoS 공격 로그(`attack_id`)와 탐지 로그(`threat_attack_id`)를
> 함께 거른다. 인자에 두 이름을 적으면, 위젯마다 **자기가 아는 이름 하나**만 골라 조건을 붙인다.

| 규칙 | 내용 |
|---|---|
| 쓸 수 있는 필드 | 위젯의 범위에서 쓸 수 있는 이름(V3): 공통 필드 + `scope.category`의 카테고리 필드 + `scope.module`의 장비 칸. `from: attacks`면 spec/ir/sources.json `attacks.fields` |
| 적용 필드 | 자리마다 `applied(p, 자리)` = `p.fields` 중 그 위젯이 쓸 수 있는 것(원래 순서). 자리의 `ignore_params`에 `p.name`이 있으면 빈 목록 |
| 조건 | 적용 필드가 하나면 `eq`, 여럿이면 `or` of `eq`(A-T1 `src_ip`·`dst_ip`처럼 범위 안에 둘 다 있으면 지금처럼 `or`). 비었으면 **붙이지 않는다** |
| 누가 계산하나 | server가 펼칠 때 계산해 `LayoutItem.param_fields`로 준다(content.yaml). 화면은 레지스트리를 모르므로 다시 계산하지 않는다 |
| 생성기 (V8) | ① `p.fields`의 모든 필드가 인자 `type`과 맞는 타입이다 ② 모든 필드가 이 화면의 **어떤 위젯 하나 이상**에서 쓸 수 있다(아무도 못 쓰는 이름은 오타다) ③ 적용 필드가 비는 자리(장비 상태 원천 제외)는 `ignore_params`에 `p.name`을 적어야 한다 — 안 적으면 거절 ④ `ignore_params`의 이름은 화면 인자다 |
| 화면 표시 | `param_fields[p]`가 빈 자리에는 값이 있을 때 "‹인자 라벨›로 거르지 않음" 표시를 단다(사용자가 그 위젯이 공격 하나만 보인다고 오해하지 않게) |
| 드릴다운 | 그대로다. `pass.to`는 대상 화면의 인자 이름이다. 대상 화면의 위젯마다 위 규칙으로 적용된다 |

예 (A-DD1 공격 상세, A 후속):

```json
"params": [{ "name": "attack", "label": "공격 ID", "type": "string",
             "fields": ["attack_id", "threat_attack_id"], "required": true }]
```

| 자리의 위젯 | 범위 | 적용 필드 | 붙는 조건 |
|---|---|---|---|
| 머리 카드(`from: attacks` 검색, limit 1) | 공격 행 | `attack_id` | `attack_id eq <값>` |
| 공격 속도 추이(ddos 원본) | `category: ddos` | `attack_id` | `attack_id eq <값>` |
| 상위 출발지(threat·DDOS) | `category: threat` | `threat_attack_id` | `threat_attack_id eq <값>` |
| 장비 전체 트래픽(metrics, `ignore_params: ["attack"]`) | `category: metrics` | 없음 | 없음 + "공격 ID로 거르지 않음" |

**고른 이유.** 적용 필드가 없는 위젯을 어떻게 할지 세 후보가 있었다.

| 후보 | 판단 |
|---|---|
| 생성기가 무조건 거절(A13b 선택지 (a) 원안) | 버렸다. 공격 상세에 "그 시각 장비 전체 트래픽" 같은 맥락 위젯을 둘 수 없다 |
| 조용히 붙이지 않는다 | 버렸다. 오타나 범위 실수(카테고리를 빠뜨린 위젯)가 "거르지 않은 위젯"으로 조용히 바뀐다. 사용자는 그 숫자가 공격 하나의 것이라고 믿는다 |
| **명시적으로만 뺀다(`ignore_params`) + 화면 표시 (고름)** | 작성자가 뜻을 적어야 하고(생성기가 지킨다), 보는 사람에게도 드러난다 |

**하위 호환.** S8 전에는 `params[].fields`가 공통 필드만이어서 모든 위젯이 모든 필드를 쓸 수 있었다 — 그 화면들에서는 적용 필드 = `fields`
전체이고 조건이 그대로다. 그래서 형식 버전을 올리지 않는다(§4.2 조립 **순서**는 그대로이고 6번의 필드 고르기만 넓혔다). `param_fields`가 없는
옛 server의 응답에서 화면은 `fields` 전체를 붙인다.

### 4.11 원천 `attacks` — 공격 단위 행 (S8)

`source.from: "attacks"`(`stats`·`search`)면 위젯은 로그 레코드가 아니라 **공격 하나 = 행 하나**를 읽는다(spec/ir/README.md §3.3).
server는 펼칠 때 `from`을 IR 루트 `source`로 옮긴다.

| 항목 | 규칙 |
|---|---|
| `scope` | `category`·`module`을 두지 않는다(생성기 거절) — 공격 행에는 카테고리·모듈 칸이 없다. `device_type`은 된다 |
| 쓸 수 있는 필드(V3) | spec/ir/sources.json `attacks.fields`(`attack_id`, `zone`, `device_id`, `device_type`, `attack_started_at`, `attack_last_seen`, `attack_peak_rate`, `attack_phases`, `attack_phase_count`, `attack_state`, `attack_events`) |
| 화면 쪽 조건(§4.2) | 화면 `device_types`·장비 고르개는 그대로 붙는다(공격 행에 `device_type`·`device_id`가 있다). 화면 `filter`의 필드도 이 목록에 있어야 한다(V3) |
| 집계 | `count`·`distinct_count`·`top_n`·`group_by`, **S13부터 `time_series`**(버킷 = 공격 시작 시각 — 버킷 합 = 시작한 공격 수, IR §3.3 "시계열"). 진행 중이던 공격 수가 아니다 — 진행 중 숫자·띠는 지금처럼 `count`·검색(겹침 뜻). 실행은 H 후속(그전에는 `unavailable`) |
| 기간 | 화면 기간과 **겹치는** 공격(`attack_started_at < to AND attack_last_seen >= from`) |
| **진행 중** | 원천 `filter`에 `{"op":"eq","field":"attack_state","value":{"type":"string","value":"open"}}`. 간트는 `open_when: {column: attack_state, equals: "open"}`(차원에 `attack_state`를 넣는다) |
| `basis` | `raw`로 둔다(롤업이 아니다). 응답 `meta.from_rollup`은 비어 있다 |
| 사용 가능 여부 | 엔진이 `attacks`를 못 하면 `capability_missing`(§4.5). `requires`에 따로 적지 않는다 — 질의에서 뽑는다 |

S8 뒤 바꿀 위젯(A 후속): M-DD1 간트(`from: attacks`, q17 모양), M-DD2 진행 중 표(`row_filter` 지우고 원천 조건), D4 "진행 중 N"(`stat` + `count` + 원천 조건,
q16 — `row_filter`로 못 하던 것), D12 띠(`list` + `from: attacks` 검색 + `hide_when_empty`, q18), A-DD3 공격 이력, A-DD1 머리 카드.

### 4.12 계산한 칸 (`derive`, S10)

> 쉬운 요약: "차단 비율" 타일은 질의를 하나 더 만들지 않는다. 조치별 건수(`group_by action`)를 한 번 받아 화면이
> "막은 조치의 건수 합 ÷ 전체 건수 합"을 계산한다. 어떤 행이 "막은 조치"인지는 D1과 같은 상수(`blocked_action`)로 적는다.

`stat`·`line`의 선택 칸. **질의는 바꾸지 않는다** — 화면이 받은 행으로 새 칸을 만든다.

| 규칙 | 내용 |
|---|---|
| 묶기 | 받은 행을 `per` 칸 값으로 묶는다. 생략하면 시계열 원천은 `["bucket_start"]`(버킷마다), 그 밖에는 `[]`(전체가 묶음 하나 → 행 하나). `per`의 값이 `null`인 행은 `null`끼리 한 묶음 |
| `ratio` | 묶음마다 `Σ(numerator.where에 맞는 행의 numerator.column) ÷ Σ(denominator.where에 맞는 행의 denominator.column) × scale`. `where`를 생략하면 묶음의 모든 행 |
| 0으로 나누기 | 분모 합이 0이거나 분모에 맞는 행이 없으면 값은 `null` — 타일은 "–", 선은 그 버킷에서 끊는다. **0이나 무한대로 그리지 않는다** |
| 빈 분자 | 분자에 맞는 행이 없으면 분자는 0(분모가 있으면 0%) |
| 빈 칸 | 칸 값이 `null`이거나 수가 아니면 합에서 뺀다 |
| 범위 | 결과를 자르지 않는다(100% 초과도 그대로 — 카운터 구간 어긋남 같은 데이터 문제를 숨기지 않는다) |
| 그린 뒤 | `derive`가 있으면 그리는 법(`value`·`measures`·`series`)·드릴다운 `pass`는 **계산한 표**(`per` 칸 + 계산한 칸)를 가리킨다. 원천 칸과 계산한 칸을 한 그림에 섞지 않는다 — 섞어야 하면 위젯을 둘로 둔다(M-DD7 누적 영역 + 차단 비율 선) |
| 행 조건 `where` | `{column, equals 또는 in}`(비교는 `row_filter`와 같다, §4.9) 또는 `{"const_ref": …}`. 상수는 결과 칸 하나에 대한 `eq`·`in` 노드여야 하고 server가 펼칠 때 `{"column": <필드>, "in": [<값>…]}`로 바꿔 준다(content.yaml `Widget.viz`). 화면은 상수 파일을 모른다 |
| 단위 | 백분율은 `scale: 100` + `unit: percent`(0~100, 자원 % 위젯과 같은 눈금). 화면은 소수 한 자리까지 적는다(`12.3%`). `rate`는 쓰지 않는다(비율은 초당 값이 아니다, V13) |
| 비교 | `compare: previous_period`면 두 기간에 각각 계산한다. `unit: percent`의 변화량은 **%p**(차이)로 적고, %의 %는 적지 않는다. 어느 한쪽이 `null`이면 "비교 불가" |
| 잘림 주의 | 원천 `limit`·`time_series.limit`에 잘린 행은 분모에서 빠진다. 묶음 안의 값 종류(조치·결과 사전 크기)보다 `limit`을 넉넉히 둔다. `top_n` 원천에는 쓸 수 없다(V13) |

예 (M-FW2 차단 비율 — 예제 [fw.block_ratio.json](examples/widgets/fw.block_ratio.json)):

```json
"source": { "kind": "stats", "aggregation": { "kind": "group_by", "fields": ["action"], "metrics": [{ "op": "count" }], "limit": 64 } },
"viz": {
  "kind": "stat",
  "derive": { "columns": [{
    "name": "block_ratio", "op": "ratio",
    "numerator": { "column": "count", "where": { "const_ref": "blocked_action" } },
    "denominator": { "column": "count" },
    "scale": 100 }] },
  "value": { "column": "block_ratio", "unit": "percent" }
}
```

| 위젯 | 원천 | `derive` |
|---|---|---|
| M-FW2 차단 비율 | traffic `group_by(action)` `count` | 분자 `where const_ref blocked_action` |
| M-IPS2 차단율 | threat `group_by(action)` `count` | 같음 |
| M-DD7 차단 비율 선 | metrics·bridgePort `time_series group_by(stat_direction, outcome)` `sum(bytes)`, `outcome in (tx, drop)` | `per: [bucket_start, stat_direction]`, 분자 `where {column: outcome, equals: drop}`, `series: stat_direction` |

**고른 이유 — 화면 계산(a) vs IR 계산 지표(b).**

| 후보 | 판단 |
|---|---|
| (b) IR 지표에 조건(`count` + `filter` — SQL `countIf`)과 계산 지표 | 버렸다(지금은). 엔진 셋(기준 구현·ClickHouse·Lucene)과 롤업 재작성을 모두 고쳐야 하고, 질의 하나가 내는 값은 (a)와 같다 |
| **(a) 화면이 받은 행으로 계산 (고름)** | 세 위젯 모두 "조치·결과별 행을 한 번 받아 나눈다"로 닫힌다. 엔진·IR·롤업 변경 없음. 행 수가 사전 크기(수십)라 화면 비용도 작다 |

조건별 행이 너무 많아 (a)로 받을 수 없는 비율(예: 수천 개 값 가운데 일부)이 생기면 (b)를 IR에 **추가**한다 — 이 칸은 그대로 둔다.

### 4.13 장비 상태 숫자 타일 (`row_count`, S10)

D11 "끊긴 장비 N"은 장비 상태 원천(`GET /api/v1/devices/status`)을 `stat`으로 그린다.

| 규칙 | 내용 |
|---|---|
| 값 | `value.column = "row_count"` = 받은 행 수. 장비 상태 원천에서만 있는 칸이다(V10) |
| 조건 | 원천 `state`(server가 거른다) + 선택 `viz.row_filter`(화면이 받은 행에서 거른 뒤 센다 — 예: `state in [stale, never]`) |
| 잘림 | 원천 `limit`은 1~1000(API 상한). 응답 `page.has_more`가 참이면 정확한 수가 아니므로 "N+"로 적는다. 다음 페이지는 읽지 않는다 |
| 같이 쓰기 | 목록(D11 list)과 타일이 같은 `state`·`limit`이면 요청을 한 번만 보낸다(§4.7) |
| 그 밖 | `compare`·`derive`·`rate`는 쓰지 않는다(V10). `tone: warn_when_nonzero`로 0이 아니면 경고색 |

### 4.14 기준선(`ref_lines`)과 값별 드릴다운(`routes`) (S10)

**기준선** — `line`·`mirror_area`의 선택 칸(1~4개). 시계열 위에 가로선을 겹쳐 그린다.

| 모양 | 뜻 |
|---|---|
| `{"label": "CPU 경보", "value": 80}` | 고정 값. 그리는 값과 같은 단위(`rate`·`scale`을 거친 뒤, 백분율은 0~100). 자원 위젯의 80% 같은 **제품 기준**에 쓴다 |
| `{"label": "임계값", "column": "threshold"}` | 같은 질의의 결과 칸. 버킷마다 그 칸의 **가장 큰 값**(계열을 가리지 않는다)을 계단선으로, 값이 없는 버킷은 끊는다. `rate`는 적용하지 않는다 — 장비가 보낸 임계값은 이미 그 단위다. M-DD8처럼 **장비가 로그에 담아 보내는 기준**에 쓴다(지표 `max(threshold_*)`을 같은 `time_series`에 더한다) |
| `measure` | 그 값(`measures[].column`)을 고를 때만 보인다(bps 기준선은 pps로 바꾸면 숨긴다). 생략하면 늘 |
| `side` | `mirror_area`에만. `up`·`down` 한쪽에만 그린다. 생략하면 위·아래 둘 다(거울) |

다른 질의의 값(회선 용량 = `physicalPort.speed` 등)을 기준선으로 쓰는 일은 정하지 않았다(§9 CT-Q3) — 질의 둘을 한 위젯에 두면
펼치기·동시 질의·사용 가능 여부가 모두 커진다. 그 값이 매핑되고 요구가 확정되면 기준선 모양에 `source`를 **추가**한다.

**값별 드릴다운** — `drilldown.routes`. 누른 행의 `column` 값으로 대상을 고른다(D10: 장비 유형 → 그 유형의 Monitor 화면).

```json
"drilldown": {
  "target": { "screen": "search" },
  "pass": [{ "column": "device_type", "to": "device_type" }, { "column": "action", "to": "action" }],
  "routes": {
    "column": "device_type",
    "cases": [
      { "equals": "NGFW", "target": { "board": "monitor.firewall" } },
      { "equals": "IPS",  "target": { "board": "monitor.ips" } },
      { "equals": "DDOS", "target": { "board": "monitor.ddos" } }
    ]
  }
}
```

| 규칙 | 내용 |
|---|---|
| 고르기 | `cases[]`를 위에서부터 보고 처음 맞는 대상으로 간다. 맞는 것이 없으면 드릴다운의 `target`·`pass`·`filter`(기본 대상) — 그래서 기본 대상은 늘 필수다 |
| 값 | `equals` 하나 또는 `in` 여럿. 비교는 `row_filter`와 같다(§4.9). `column`이 `device_type`이면 **장비 유형 이름**을 적고 server가 펼칠 때 코드로 바꾼다(화면 `device_types`와 같은 규칙). 사용자 정의 유형(1000+)은 이름이 없으므로 기본 대상으로 간다 |
| 넘길 값 | 경우마다 자기 `pass`·`filter`를 적는다. 기본 대상의 것을 물려받지 않는다 — 대상마다 인자 이름이 다르다. `time`은 드릴다운의 값 하나 |
| 장비 중립 | 값 → 화면 대응은 콘텐츠 파일에만 있다. 화면(J)은 `routes`를 해석할 뿐 장비 유형을 모른다(ADR-0009) |
| 펼친 모양 | content.yaml `WidgetDrilldown.routes`: 경우마다 `in`(코드로 푼 값), `target`, `pass`, `filter`(IR 노드 또는 `null`). 없으면 기본 대상만 |

### 4.15 그릴 값 상한 (`measures` 4개) — 유지 (S10)

A15는 자원 위젯에 CPU·메모리 `avg`·`max` 4개를 넣고 세션 수(5번째)를 뺐다. **상한 4를 그대로 둔다.**

| 근거 | 내용 |
|---|---|
| 위젯 하나 = 질문 하나 | 세션 수는 "부하"가 아니라 "연결 규모"라는 다른 질문이고 단위도 다르다(%·건). 같은 전환 단추에 섞으면 눈금이 바뀌어 비교를 잘못 읽는다 |
| 자리 | `measures`는 전환 단추다. Monitor 화면의 4~6칸 너비 위젯에서 단추 5개 이상은 제목 줄을 넘친다(콘솔 밀도 원칙) |
| 대안이 싸다 | 위젯을 하나 더 두면 된다. 같은 원천이 아니어서 질의가 하나 늘지만 롤업 질의라 싸고, SC-N4 줄 세우기 안이다 |
| 되돌리기 | 상한을 올리는 일은 같은 버전에서 할 수 있다(§8 — 기존 파일이 깨지지 않는다). 내리기는 못 한다. 그래서 작게 두고 요구가 오면 올린다 |

`derive.columns`(4)·`ref_lines`(4)도 같은 이유로 4다.

### 4.16 화면 보기 — 탭과 고르개 (S11-IA, SC2-D15~D17)

> 쉬운 요약: Monitor는 화면 하나에 탭(통합 → 방화벽 → IPS → DDoS), Dashboard는 화면 하나에 보기 고르개(전체 · 방화벽 · IPS · DDoS).
> 둘 다 콘텐츠에서는 "보기(`views[]`)마다 배치 하나"로 같고, 그리는 모양(`presentation`)만 다르다. 장비가 없는 유형의 보기는 숨는다.

| 규칙 | 내용 |
|---|---|
| 모양 | `presentation: tabs`(Monitor) · `selector`(Dashboard). 둘 다 `views[]`(2~16)가 있고 화면 `layout`을 두지 않는다(보기마다 `layout`). `page`(기본)·`drawer`는 `layout` 하나 |
| 통합 보기 | `group: integrated` 보기가 **하나**, `order`가 가장 작다 = 첫 탭·기본 보기. `device_types`를 두지 않는다 |
| 장비 유형 보기 | `group: device_type` + `device_types`(이름, 화면 `device_types`가 있으면 그 안). 이름을 여럿 둘 수 있다(IPS 보기 = IPS + NGFW의 IPS 기능 로그, v1 monitor.ips와 같다) |
| 순서 | `order` 오름차순(통합 → 방화벽 20 · IPS 30 · DDoS 40 · 2차 유형 …). 보기 ID·`order`는 화면 안에서 유일 |
| 숨김 (SC2-D16) | 장비 유형 보기는 테넌트에 그 `device_types`의 등록(삭제되지 않은) 장비가 하나도 없으면 `enabled: false` — 화면은 탭·고르개에 그리지 않고, 줄 끝 흐린 "＋ 다른 장비 유형" 한 칸에 모아 누르면 숨은 보기 목록과 "System › Devices에서 등록" 안내를 보인다. 탭 순환(관제 모드)에도 넣지 않는다. 통합 보기의 `enabled` = 화면의 `enabled` |
| 유형 거르기 | 장비 유형 보기의 자리에는 §4.2 7번(`device_type in (보기 코드)`)이 붙는다. **`global: true` 자리는 붙지 않는다**(늘 전체 — Dashboard 상태 띠, SC2-D17 (c)). `device_status` 원천은 IR 조건 대신 API 인자 `device_type_code`로 보기의 유형을 받는다(§4.2, H37) — 방화벽 보기의 "수신 끊긴 장비"에는 방화벽 장비만 나온다 |
| 바뀌는 것 (SC2-D17) | 보기마다 배치가 따로라 숫자 띠·주 추이·유형 고유 카드는 보기마다 다른 위젯이다. 공통 틀 위젯(`group: any`)은 여러 보기의 **같은 자리**에 두고 보기의 유형으로 걸린다(작성 규칙 — 생성기는 자리까지 보지 않는다). 상태 띠는 `global` |
| 기간·필터 | 화면 하나의 기간이라 보기 사이에 이어진다. 필터 알약은 기본이 지금 보기, 📌이면 모든 보기(§4.20) |
| 장비 고르개 | 화면 `device_selector`가 참이면 보기마다: 장비 유형 보기 = 그 `device_types`의 장비, 통합 보기 = 화면 `device_types`의 장비(유형 묶음 목록). **보기마다 따로 기억**한다 — 방화벽 한 대를 고른 채 DDoS 탭으로 가면 DDoS는 "전체" |
| 불러오기 | **보이는 보기만** 질의·새로고침한다. 처음 여는 보기는 그때 질의, 떠난 보기의 결과는 5분 기억(다시 오면 바로 그리고 뒤에서 다시 읽음). 브라우저 탭이 숨으면 멈춘다(SC-N3) |
| 새로고침 | 자리 → 위젯 → **보기 `refresh_s`** → 화면 → 0 (§4.7에 보기 단계를 더함) |
| 머리 숫자 `badge` | 보기의 `badge.widget`(`stat`)의 값을 탭 이름·고르개 항목 옆에 `tone` 아이콘(● critical · ▲ warning · · info)과 함께. 질의 = 그 위젯 + 보기 유형 거르기(7번) + 장비 고르개, 기간 = `badge.range`(없으면 화면 기간), `badge.refresh_s`(기본 30초). 값이 없거나 0이면 그리지 않는다. 숨은 보기는 읽지 않는다. 화면 동시 질의 8개(SC-N4)에 함께 센다(SC2-N5) |
| 화면 인자 | 보기가 있는 화면은 보통 인자가 없다. 있으면 §4.10이 자리마다 적용된다 — `param_fields`는 보기의 자리마다(= 탭마다) 온다 |

### 4.17 위젯 갈래 (`group`, S11-IA, SC2-R10)

| 값 | 뜻 | 놓일 수 있는 곳 |
|---|---|---|
| `integrated` | 통합·연계: 장비 유형 둘 이상을 함께 쓰거나 유형과 무관한 전체 값(D10 장비 유형별 활동, 위험 점수). D11 끊긴 장비는 H37부터 보기의 유형으로 걸리므로 `any`다 | 통합 보기, `page`·`drawer` 화면. 장비 유형 보기에는 `global` 자리로만(유형으로 거르면 뜻이 없다) |
| `device_type` | 장비 유형별: 한 유형의 로그·카운터만 | 장비 유형 보기, `page`·`drawer`. 통합 보기에는 두지 않는다 |
| `any` | 공통 틀: 유형으로 걸러도 뜻이 같다(위험도 분포, 출발 국가, 요일×시간, 상위 공격) | 어디든. 장비 유형 보기에서는 그 유형으로 걸린다(`global`이면 안 걸린다) |

- 없으면 `scope.device_type`이 있을 때 `device_type`, 없을 때 `any`로 읽는다(옛 위젯 그대로 유효). `scope.device_type`이 있으면 `device_type`이어야 한다.
- 화면 표시(짝 문서 §1.5): 통합 위젯 카드 머리에 쓰는 장비 유형 칩, 공통 틀 위젯에는 "‹유형›으로 거름".

### 4.18 누르기 동작 (`drilldown.default`·`actions`, S11-IA, SC2-D19)

> 쉬운 요약: 값을 누르면 **다른 화면으로 가지 않고 그 자리에서 거른다**(위에 알약, 되돌리기). 빼기·옆 패널·검색·다른 화면은 메뉴에서 고른다.
> v1의 `target`은 버리지 않는다 — 메뉴의 "이동"(`open`) 또는 "검색에서 열기"(`search`)의 목적지가 된다.

| 종류 | 하는 일 | 쓰는 칸 | 쓸 수 있는 곳 |
|---|---|---|---|
| `filter` | 누른 값으로 알약 `필드 = 값`을 더한다(같은 필드 알약이 있으면 값을 더한다 = 또는) | `columns`(알약이 될 결과 칸, 없으면 그린 표의 필드 칸 전부), 타일은 `conditions` | 필드 칸이 있는 원천. 타일은 `conditions`가 있을 때 |
| `exclude` | 알약 `필드 ≠ 값`(IR `not`) | `columns` | 같음 |
| `peek` | 옆 패널(§4.19)에 개체 요약 | `column`(없으면 누른 칸), `entity`(없으면 개체 사전에서 칸의 필드로) | 개체 사전에 있는 필드 칸 |
| `search` | Search(`#/search?s=`)를 연다: 이 자리에 붙는 알약 + 화면 기간 + 누른 행. 누른 행은 `target`이 `search`면 그 `pass`·`filter`, 아니면 누른 행의 필드 칸마다 `eq` | `label` | 어디든(레코드를 찾는다 — 공격 행은 같은 이름의 레코드 필드로, §4.11) |
| `open` | `target`(+ `routes`, `pass`, `time`)으로 간다 — v1 드릴다운 그대로(§4.4·§4.14) | `label` | `target`이 `search`가 아니거나 `routes`가 있을 때 |
| `time_zoom` | 누른 버킷 `[bucket_start, + interval)`(또는 끈 구간)으로 **화면 기간**을 바꾼다. 되돌리기에 쌓인다 | – | `time_series` 원천 |
| `expand` | 검색 행을 제자리에서 펼친다(필드 전체·원본) | – | 레코드 `search` 원천 |

- **필드 칸.** 알약·검색 조건이 될 수 있는 결과 칸 = 이름이 필드인 칸(집계 차원, 검색 `fields`). 지표·`bucket_start`·`derive` 칸·`row_count`는 아니다. 목록 필드는 차원이 될 수 없으므로(IR 4.15) 차원 칸으로는 나오지 않는다.
- **새 탭은 종류가 아니다.** 이동하는 동작(`open`·`search`·옆 패널의 "전체 화면으로")은 모두 `Ctrl`/가운데 누르기와 메뉴 "새 탭에서 열기"로 새 탭에서 연다. 메뉴의 "값 복사"도 늘 있다(콘텐츠와 무관).
- **메뉴** = `actions`의 순서(+ 새 탭·값 복사). 종류마다 하나까지. 마우스를 올리면 값 옆 아이콘 ＋(`filter`) · −(`exclude`) · ⓘ(`peek`)를 있는 것만.

누르는 곳마다 기본 동작 (content.yaml `WidgetInteraction.defaults` — server가 계산해 준다)

| 누르는 곳 | 기본 | 없으면 |
|---|---|---|
| 값(표 칸·막대·도넛 조각·행렬 칸·범례 항목·간트 막대) | `drilldown.default`. 단 `peek`이고 누른 칸이 **범주 칸**(개체 사전에 없는 필드 칸)이면 `filter`(있을 때 — 아래 개체·범주) | `filter`(누른 칸이 필드 칸일 때) → 아니면 `open`·`search` 중 있는 첫 것 → 없으면 메뉴만 |
| 시계열 버킷·끌기 | `time_zoom`(있을 때) | 값과 같음 |
| 숫자 타일 | `filter`(타일 `conditions`가 있을 때) | `open`·`search` 중 있는 첫 것 |
| 검색 원천 행 | `expand`(있을 때) | 값과 같음 |

공격 위젯(간트·진행 중 공격 행)은 `default: peek`으로 옆 패널을 연다(짝 문서 §2.3).

**개체 값은 옆 패널, 범주 값은 거르기 (G7, SS-D22, J46).** 필드 칸 중 개체 사전(§4.19)의 필드가 있는 위젯(= 개체 칸 — IP·공격명·장비·존·공격)은
`peek` 동작을 두고 `default`를 `filter`·`exclude`로 두지 않는다(보통 `peek`, 행 기본 `expand`·`open`도 된다 — V18). `default`를 빼면 위 표로 `filter`가
되므로 적어야 한다. 범주 칸(장비 유형·심각도·국가·조치처럼 개체 사전에 없는 필드 칸)은 `default: peek`이어도 화면이 `filter`로 거른다 — 칸마다
콘텐츠를 나누지 않는다. 옆 패널 머리에 "이 값으로 거르기"(보던 화면에 알약, §4.19 패널 안 누르기와 같은 규칙)를 둬 예전 기본(거르기)도 한 번에 된다.

**하위 호환 — `actions`가 없는 위젯(옛 모양·드릴다운 없음).** 묵시 동작을 쓴다: 필드 칸이 있으면 `filter`·`exclude`, 그 칸 중 개체 사전에 있는 필드가 있으면 `peek`,
`time_series`면 `time_zoom`, 레코드 검색이면 `expand`, 그리고 `target`이 있으면 `search`(대상이 `search`)이거나 `open`(그 밖 — `log_detail`·`monitor.devices` 포함) 하나 —
이 순서다. 숫자 타일의 `filter`는 옛 `drilldown.filter`가 상수 참조·`eq`·`in` 노드뿐일 때 그것을 `conditions`로 쓴다(D1·D3 타일). 그래서 **옛 콘텐츠도 누르면
제자리에서 걸러지고**(SC2-R13), 옛 이동은 메뉴에 남는다. 옛 `target`의 뜻·`pass`·`routes` 규칙(V7·V15)은 그대로다. `actions`가 있으면 묵시 동작을 더하지 않는다.

### 4.19 개체 사전과 옆 패널 (`entities`, `presentation: drawer`, S11-IA, SC2-D18·D21)

`constants.json`의 `entities.<종류>` = `title`, `type`(IR 리터럴 타입), `fields`(이 종류의 값이 담기는 필드), `drawer`(옆 패널 화면), `page`(선택, 전체 화면), `order`.

| 규칙 | 내용 |
|---|---|
| 개체 판정 | 칸의 필드가 어느 종류의 `fields`에 있으면 그 종류의 개체다. 필드 하나는 종류 하나에만. 화면 코드에 필드 목록이 없다(ADR-0009). 예(A18): ip = `src_ip`·`dst_ip`·`nat_src_ip`·`nat_dst_ip`, zone = `zone`·`threat_zone`·`src_zone`·`dst_zone`·`stat_zone`, signature = `signature`, attack = `attack_id`·`threat_attack_id`, device = `device_id`, policy = `policy` |
| 옆 패널 화면 | `presentation: drawer`: 메뉴·장비 고르개·보기 없음, 인자 **하나**(필수, `type` = 개체 `type`, `fields` = 그 화면 위젯에 붙일 필드 — §4.10). 내용은 짝 문서 §2.4(머리 카드 · 사건 띠 · 관련 상위 · 최근 로그 10 · 동작 단추) |
| 전체 화면 | `page`(없으면 `drawer` 화면을 전체 폭으로): `presentation: page`, 같은 타입의 필수 인자 하나. Analysis › 조사(`#/analysis/investigate?entity=<종류>&v=<값>`)와 옆 패널의 "전체 화면 ↗"이 연다. v1 대상 조사(`analysis.target`)는 ip의 `page`가 된다 |
| 열기 | `peek` 동작 → 인자 값 = 누른 값. 오른쪽 겹침 480px(넓은 화면 최대 40%, 크기 조절), 보던 화면을 흐리게·막지 않는다. 주소 `peek=<종류>:<값>` |
| 기간 | 보던 화면의 기간으로 연다. 옆 패널 화면의 `time.ranges`가 패널 안 빠른 전환(예: 24시간 / 7일) |
| 패널 안 누르기 | 같은 규칙(§4.18)이되: 다른 개체(`peek`) → 패널 안에서 바뀌고 ‹ 뒤로(최대 5단), `filter`·`exclude` → 알약은 **보던 화면**에 더한다(보던 화면의 `filter_fields`에 없는 필드면 그 동작을 끈다), 이동 동작은 화면을 떠난다 |
| 닫기 | ✕ · `Esc` · 같은 값 다시 누르기. 초점은 누른 자리로 돌아간다 |
| API | 옆 패널·전체 화면도 `GET /api/v1/content/boards/{id}`로 읽는다. 종류 목록은 `GET /api/v1/content/entities`(조사 화면 고르개, 주소 `peek` 다시 열기) |

### 4.20 필터 알약 (S11-IA, SC2-D19·D20)

| 규칙 | 내용 |
|---|---|
| 모양 | 필드 알약 `{필드, = 또는 ≠, 값 1~32개}` 또는 상수 알약 `{상수, 반전}`. 둘 다 고정(📌)·끔 표시를 가진다 |
| 만들기 | `filter`·`exclude` 동작, 숫자 타일의 `conditions`, 주소 `f=`(§4.4). 같은 필드·같은 연산의 알약이 있으면 값을 더한다(= 또는) |
| 범위 (SC2-D20) | 기본은 **지금 보기에만**. 📌 고정이면 그 화면의 **모든 보기**. 기간·장비 고르개는 원래 화면 전체(§4.16). `page`·`drawer` 화면은 보기가 하나라 구분이 없다 |
| 쓸 수 있는 필드 | 화면의 알약 필드 전체 = content.yaml `Board.filter_fields`(위젯 동작의 필드 칸 + 개체 필드, 타입 포함). 자리마다 붙는 필드 = `LayoutItem.filter_fields` = 그중 그 위젯 범위(V3)에서 쓸 수 있는 것 — **server가 계산한다**(§4.10 `param_fields`와 같은 계산, 원천 `attacks`면 sources.json 이름). 상수 알약은 상수의 필드가 모두 있을 때만 붙는다 |
| 못 붙는 자리 | 알약을 붙이지 않고 카드 머리에 "‹필드 라벨›로 거르지 않음"(§4.10 표시와 같은 모양). 같은 개체의 다른 필드(`src_ip` 알약을 `dst_ip`에)로 넓히지 않는다 — 조용히 뜻을 바꾸지 않는다 |
| 조건 | §4.2 8번. `≠`는 IR `not`(값이 없는 행도 남는다 — "이 값 빼기"의 뜻, IR 3.2) |
| 되돌리기 | 알약 추가·삭제·바꾸기와 `time_zoom`의 마지막 10개. 브라우저 기록에는 쌓지 않는다(보기·옆 패널 열기는 쌓는다, 짝 문서 §2.5) |
| 검색으로 | `search` 동작은 이 자리에 붙는 켜진 알약을 검색 조건으로 들고 간다 |

### 4.21 보조 질의 (`source.inputs`·`then`·`bind`·`time.anchor`, S11)

> 쉬운 요약: 위험 점수·단계 잇기·행 추이·전중후 비교는 질의 하나로 답이 나오지 않는다. 위젯이 **질의를 몇 개 더** 이름 붙여 적고,
> 화면이 결과를 그 이름으로 잇는다. 엔진은 지금처럼 질의를 하나씩 실행할 뿐이다(IR·엔진 변경 없음, SC2-D3).

| 칸 | 자리 | 뜻 |
|---|---|---|
| `inputs[]` | `stats` 원천 | 보조 질의 1~2개. 모양 = 원천(`stats`·`search`) + `id`(위젯 안 이름, `main` = 원천 자신) + 선택 `scope`(없으면 위젯 `scope`) |
| `then[]` | 원천·보조 질의 | 앞 결과의 칸 값으로 `in` 조건: `{input, column, field, type, limit(≤1000, 기본 1000)}` |
| `bind[]` | 원천·보조 질의 | 화면 인자를 정한 필드에 `eq`로: `{param, field}` |
| `time.anchor` | 원천·보조 질의 | 다른 질의(검색) 첫 행의 시각 칸으로 질의 기간을 정한다(§4.25) |

| 규칙 | 내용 |
|---|---|
| 펼치기(server) | 보조 질의마다 원천과 같은 §4.1 펼치기(이름 → 코드, 상수, §4.2 1~4번 = 화면 `device_types`·`filter` + **그 질의의** `scope`·`filter`)를 해서 content.yaml `WidgetInput.request`로 준다. `then`·`bind`·`time`은 그대로 옮긴다 |
| 화면 조건 | §4.2 5번(장비 한 대)·7번(보기 유형)은 **모든 질의**에 붙는다(`global` 자리면 7번 없음). 6번(인자)·8번(알약)은 server가 질의마다 계산한 `LayoutItem.input_fields[<id>]`(`param_fields`·`filter_fields`)로 붙인다 — 원천은 지금처럼 자리의 `param_fields`·`filter_fields`. `input_fields`가 없으면(S11 전 server) 보조 질의에는 6·8번을 붙이지 않는다(조용히 넓히지 않고, 알약 표시는 원천 기준) |
| 순서 | `then`·`anchor`가 가리키는 질의를 먼저 보내고, 서로 기대지 않는 질의는 함께 보낸다. 순환 금지, 깊이 2까지(V21) |
| `then` 값 | 앞 결과의 `column` 값을 결과 순서대로, 중복·`null`을 빼고 앞에서 `limit`개. 리터럴 타입 = `type`. **앞 결과에서 온 값만** 쓴다(SC2-N4 — 사용자 입력·주소를 조건으로 꿰지 않는다) |
| `then` 빈 값 | 값이 0개면 그 질의를 **보내지 않고** 결과를 빈 표로 본다(IR `in`은 값 1개 이상) |
| `then` 잘림 | 값이 `limit`보다 많았거나 앞 결과가 잘렸으면(`meta.truncated`, 또는 행 수 = 앞 질의 `limit`) 카드 발에 "상위 N개만 계산"(SC2-R9) |
| `bind` | 인자 값이 있으면 `{"op":"eq","field":<field>,"value":{type = 인자 type}}`. 값이 없으면 그 질의를 보내지 않는다. 같은 인자가 §4.10 규칙으로도 붙으면(`or` of 필드) 뜻이 겹치므로 놓는 자리는 그 인자를 `ignore_params`에 적는다(V21). 방향이 있는 질의(이 IP가 **출발지**)에 쓴다 |
| 사용 가능 여부 | §4.5를 **모든 질의**로 본다. 어느 하나라도 실행할 수 없으면 위젯 전체가 `unavailable`(이유에 질의 `id`) — 일부만 그려 뜻이 바뀌는 일(점수 항목이 조용히 빠짐)을 막는다 |
| 기간 | 모든 질의가 화면 기간(`time.anchor`가 있으면 그 기간). 위젯 안 `time_series` 질의는 **같은 간격**: `auto_interval` 질의가 하나라도 있으면 원천 기준 사다리(§4.3)로 고른 값을 모두에 쓴다. 행 추이 질의만 따로(§4.26) |

### 4.22 기준선 띠 (`viz.baseline`)·좋고 나쁨 방향 (`delta_polarity`)·탭 머리 "!" (S11, BL1·BL2, SC2-D2·D10·R1·R2)

> 쉬운 요약: "어제보다 +133%" 대신 "**같은 요일·같은 시각의 지난 4주**와 견주어 평소 범위 안인가"를 띠로 보인다.
> 화면이 원천 질의를 1시간 간격으로 바꿔 한 번 더 읽고 가운데값·MAD로 띠를 계산한다. 엔진은 바꾸지 않는다.

쓸 수 있는 곳: `stat`, `line`, `mirror_area`(위·아래 띠 하나씩). 원천 = `stats`이고 `from`이 `records`(`attacks`는 시계열이 없다).

**질의** (화면이 원천 요청에서 만든다 — 콘텐츠에 질의를 따로 적지 않는다)

| 질의 | 모양 | 기간 |
|---|---|---|
| 기준선 | 원천 요청 그대로 + 집계를 `time_series` `interval: 1h`로(원천이 `time_series`면 `group_by`·`limit`·지표 그대로 간격만, 아니면 원천 지표를 `count`/`sum`… 그대로 둔 1시간 시계열 — `distinct_count` 타일은 쓸 수 없다, V22) | [⌊from⌋ₕ − `weeks`×7일, ⌈to⌉ₕ − 7일) |
| 지난주(`last_week`, 기본 참) | 원천 요청 그대로 | [from − 7일, to − 7일) |
| 데이터 시작(보기마다 하나, 위젯 질의 아님) | `time_series` `interval: 1d` + `count`, 조건 = §4.2 1·7번만(화면·보기 장비 유형) | [오늘 0시 − 8×7일, 지금) |

- 7일 앞 = **브라우저 시간대의 달력으로 7일**(SC2-D10). 서머타임이 있는 시간대에서도 같은 벽시계 시각을 잇는다.
- 데이터 시작 = 데이터 시작 질의에서 건수 > 0인 가장 이른 날. 쓸 주 수 = min(`weeks`, ⌊(from − 데이터 시작) ÷ 7일⌋). **0이면 "기준선 쌓는 중(N일)"**(N = 지금 − 데이터 시작, 일) — 띠·벗어남·탭 "!"를 그리지 않는다. 1 이상 `weeks` 미만이면 있는 주만 쓰고 발에 "평소 = 지난 N주". 조용한 지표(고위험 0건)가 늘 "쌓는 중"으로 보이지 않게 위젯 질의가 아니라 보기 전체로 본다.

**계산** (§4.1 계산 규칙 초안의 확정)

| 단계 | 규칙 |
|---|---|
| 값 고르기 | `measure`(없으면 첫 값)의 칸. 행이 여럿이면 `where`(없으면 모든 행)에 맞는 행을 버킷마다 더한다. `mirror_area`는 `split.up`·`down` 값마다 따로 |
| 빈 버킷 | 0(조용한 시각의 0도 평소다, IR 3.8 — 화면이 채운다) |
| 시계열 띠 | 버킷 시작 t마다 표본 = 주 w = 1…W의 "t − w×7일이 든 1시간 칸" 값 × (버킷 초 ÷ 3600). 1분·5분 화면은 시 칸을 버킷 길이로 나눠 쓴다 |
| 타일 띠 | 표본 = 주 w마다 [⌊from⌋ₕ − w×7일, ⌈to⌉ₕ − w×7일)의 1시간 칸 합 × ((to − from) ÷ (⌈to⌉ₕ − ⌊from⌋ₕ)) — 시 단위로 맞춘 구간을 기간 길이로 고친 값(짧은 기간은 어림, 발 ⓘ에 적는다) |
| 가운데·폭 | c = 가운데값(표본), MAD = 가운데값(|표본 − c|), 반폭 h = max(`k` × 1.4826 × MAD, `min_width.abs`, c × `min_width.rel`) |
| 띠 | [max(0, c − h), c + h]. `rate`·`scale`이 있으면 그리는 값과 같은 단위로 바꾼 뒤 그린다 |
| 벗어남 | 값 > c + h = 위, 값 < c − h = 아래. 정도 = 값 ÷ c("평소의 ×2.1", c ≥ 1일 때) 또는 값 − c("평소보다 +37건", c < 1) |
| 그리기 | 띠 = 본문 글자색 8~10%(짝 문서 §7.2), 지난주 = 흐린 선, 띠 밖 버킷 = 점(색은 아래 방향 규칙). 타일 = "평소 900~1,400" + 벗어나면 "평소의 ×2.1", 변화 배지는 **지난주 같은 시각** 대비 |

**`delta_polarity`** (`stat`·`line`·`mirror_area`·`phase_compare` 줄·비율)

| 값 | 변화 배지 색 | 띠 벗어남 색 | 탭 머리 "!" |
|---|---|---|---|
| `up_bad` | 늘면 위험 상태색, 줄면 보조 글자색 | 위 = 주황(나쁨), 아래 = 파랑(평소보다 적음) | 위로 벗어날 때만 |
| `up_good` (= **줄면 나쁨**) | 줄면 위험 상태색, 늘면 성공 상태색 | 아래 = 주황(나쁨), 위 = 파랑 | 아래로 벗어날 때만 |
| `neutral`(기본) | 보조 글자색 | 양쪽 파랑·주황(갈라지는 두 색, 짝 문서 §7.2) | 양쪽 |

색만으로 알리지 않는다 — 점·배지에 ▲▼ 아이콘과 화면 읽기 문구("평소보다 많음")를 함께 단다.

**탭 머리 "!"** (S11-IA 남은 문제 1) — 보기 `badge.when: outside_baseline`. 위젯은 `baseline`이 있는 `stat`(V22). 값 = `badge.range`(없으면 화면 기간) 동안의 타일 값, 띠 = 같은 기간의 타일 띠. 나쁜 쪽(위 표)으로 벗어나면 숫자 없이 `tone` 아이콘 "!" + 화면 읽기 문구 "‹위젯 제목› 평소 범위 벗어남". 쌓는 중·기준선 실패·위젯 `unavailable`이면 그리지 않는다. 숨은 보기는 읽지 않는다(§4.16).

**타일과 시계열 원천.** `stat`의 원천이 `time_series`면 `reduce`(`sum`·`max`·`last`)로 버킷을 모아 값을 만든다 — 작은 추이(`spark`)·기준선이 같은 결과를 쓰게 해 질의를 하나 줄인다. `count`·`sum` 지표의 버킷 합은 기간 값과 같다. `distinct_count`의 버킷 합은 기간 값이 아니므로 `reduce: sum`과 함께 쓰지 않는다(V22).

### 4.23 위험 점수 (`viz.score`, `constants.json` `scores`, S11, RK1·RK2, SC2-D3·R5)

> 쉬운 요약: 건수 순위 대신 "먼저 볼 것" 순위. 출발지마다 정해진 사실(고위험이 있었나, 막지 못했나, 여러 장비에서 보였나 …)에
> **상수에 적힌 점수**를 더한다. 어떤 항목이 몇 점을 보탰는지(이유 칩)를 늘 함께 보인다. 기계 학습이 아니다.

| 단계 | 규칙 |
|---|---|
| 후보 | 원천(`main`) 결과의 `key` 값(원천 순서). 보조 질의에만 있는 키는 버린다. 후보 상한 = 원천 `limit`(≤ 1,000 권장 — 보조 질의 `then` 상한) |
| 이은 칸 | `columns[]`마다 키가 같고 `where`에 맞는 `input` 행의 `column`을 `agg`(`sum` 기본 · `max`)로. 맞는 행이 없으면 `sum` = 0, `max` = `null` |
| 입력의 키 칸 (S14) | 입력 행의 키 값은 `columns[].key` 칸에서 읽는다(기본 `score.key`). 같은 개체를 다른 이름으로 돌려주는 입력 — 원천 `entities`의 `entity_ip` — 을 `src_ip` 키에 잇는다. 값은 같은 타입으로 비교한다(IP 정규 표기, 문자열은 그대로). 키 칸이 `null`인 행은 잇지 않는다 |
| 점수 칸 `where`의 `within_range` (S14) | §4.29와 같은 뜻 — 칸 값(시각)이 **화면 기간** [from, to) 안인 행만 그 이은 칸에 모은다. "이 기간에 처음 본 출발지"(`min(entity_first_seen)`)를 점수 항목으로 쓴다. 화면이 계산한다(질의는 그대로) |
| 항목 값 | `column` = 이은 칸 하나, `max` = 여럿 중 큰 것(`null` 뺌), `ratio` = 분자 ÷ 분모(분모 0·`null`이면 `null`) |
| 항목 점수 | 모델 상수 `scores.<model>.factors.<factor>`: `tiers` = 값 ≥ `gte`인 구간 중 가장 높은 것의 `points`, `per` = min(값 × `per`, `max_points`)(값 < `min`(기본 1)이면 0). 값 `null` = 0점 |
| 점수 | round(min(Σ 항목 점수, 모델 `max`(기본 100))) — **0~100 정수**(SC2-R5). 반올림은 0.5 올림 |
| 이유 | `reasons` 칸 = 점수 > 0인 항목 `{factor, label, value, points}`를 점수 큰 순(같으면 `factors` 순서). 화면은 "고위험 3 +30" 칩으로 그린다 |
| 행 | 점수 ≥ `min_score`(기본 1)인 키를 점수 큰 순(같으면 원천 순서) `top`개. 표 `columns`는 `key`·이은 칸·`name`·`reasons`·원천 칸을 가리킨다 |
| 숨는 항목 | 항목 `device_types`의 유형이 테넌트에 하나도 등록되지 않았으면 server가 그 항목을 뺀다(§4.13 "DDoS 장비가 없으면 DDoS 관여는 빠진다") |
| 펼치기(server) | `score.model`을 풀어 `factors[]`마다 `label`·`tiers` 또는 `per`·`max_points`·`min`을 넣고 `score.max`를 둔다(content.yaml `Widget.viz` 설명). 화면은 상수 파일을 모른다(§4.12 `where`와 같은 방식). 모델에 없는 항목은 생성기가 거절(V23) |
| 실패 | 보조 질의 하나라도 실패하면 점수를 그리지 않고 카드 오류(§4.28) — 일부 항목만으로 순위를 매기면 "먼저 볼 것"의 뜻이 바뀐다 |

경계 (단계 2로 넘기는 것): 점수를 **저장하지 않는다**(새로 고치면 다시 계산), 시간에 따른 쌓임·식음(RK3)·여러 기간 누적 없음, 점수로 경보·알림을 만들지 않는다, 경보 큐·담당·처리 상태 없음(WF2), 학습한 가중치 없음. "처음 봄"(+10)은 개체 상태 원천(S12 `entities`·F13)이 생기면 보조 질의 하나로 더한다(지금 모델에 없다).

예 — RK1([analysis.source_risk.json](examples/widgets/analysis.source_risk.json), 질의 3개): 원천 = 탐지 `group_by(src_ip)` `count`·고유 목적지·포트·장비 유형·공격 ID, `high` = 고위험 `group_by(src_ip, action)`(`then src_ip`), **`seen` = 원천 `entities`(`scope: {}`) `entity_kind = src_ip`·`category = threat` `group_by(entity_ip)` + `min(entity_first_seen)`·`count`(`then entity_ip ← main src_ip`) — 점수 칸 `{input: seen, key: entity_ip, column: count, where: [{first_seen, within_range}]}`**(S14). 항목: 고위험 건수(×10, 최대 30), 막지 못함(고위험 중 탐지만 비율 ≥ 0.5 → 15), 여러 장비(2종 15 · 3종 25), 넓게 두드림(고유 목적지·포트 중 큰 값 ≥ 20 → 15), **처음 봄(10)**, DDoS 관여(5, DDOS 장비가 있을 때만) — 최고점 합 100.

**S14 — "허용 연결 있음"(+25)을 뺀 이유.** 질의 예산 3(SC2-N2)에 원천·고위험·처음 봄이 들어가 자리가 없다. 후보:

| 후보 | 판단 |
|---|---|
| **(a) 허용 연결 항목을 빼고 단계 잇기(CO1)에 맡김 (고름)** | 그 항목은 "출발지의 허용 연결이 하나라도 있다"(목적지 무관 — S11 결정 5)라 침투 근거로 약했다. 같은 표적으로 허용됐는지는 IP 옆 패널 CO1이 처음·마지막 시각과 함께 보인다. 점수표를 열고 IP를 누르면 바로 보인다. 항목 최고점 합이 100이 되어 상한에 잘리는 일도 없어진다 |
| (b) 고위험 보조 질의를 원천에 합침 | 버렸다. IR에 조건 붙은 건수(`count where severity ≥ 4`)가 없어 원천 하나로 고위험 수·탐지만 비율을 함께 셀 수 없다 |
| (c) 예산을 4로 | 버렸다. SC2-N2(위젯 질의 ≤ 3)는 화면 전체 동시 8 예산의 전제다 |
| (d) "처음 봄"을 넣지 않음 | 버렸다. 새 공격자는 운영자가 가장 먼저 묻는 것이고(v2 §4.4), 개체 상태 표(F13·H18)가 생겨 싸게 읽는다 |

### 4.24 단계 잇기 (`viz.kind: chain`, S11, CO1·CO2, SC2-R6)

> 쉬운 요약: 따로 보면 평범한 세 줄(스캔 차단, 공격 탐지, 허용 연결)이 **이 순서로** 나오면 침투 시도다. 단계마다 질의 결과의 처음·마지막 시각을 모아
> 화면이 순서를 확인한다. 실시간 경보가 아니라 지난 기간을 보는 조사 화면용이다(실시간 룰은 단계 2).

| 단계 | 규칙 |
|---|---|
| 단계 행 | 단계마다 `input`(기본 `main`) 결과 중 `where`(모두 참, §4.9 비교 + 수 비교 `gt`·`gte`·`lt`·`lte`)에 맞는 행 |
| 키 | `key`가 있으면 단계 행을 키 값으로 나눈다. `per_key: false` 단계는 키와 무관한 공통 단계(행에 키 칸이 없다 — 출발지 하나의 정찰은 표적마다 나뉘지 않는다) — 모든 키에 같은 값. `key`가 없으면 모든 행이 한 키 |
| 단계 값 | 키마다 n = Σ`count`, 처음 = min(`first`), 마지막 = max(`last`). n ≥ 1이면 그 단계가 **있다** |
| 순서 판정 | t₁ = 단계 1의 처음. 단계 i(≥2): 처음ᵢ ≥ tᵢ₋₁ − `tolerance_s`이면 tᵢ = 처음ᵢ, 아니고 마지막ᵢ ≥ tᵢ₋₁ − `tolerance_s`이면 tᵢ = 마지막ᵢ("이후에도 있었다"), 둘 다 아니면 거기서 끊긴다. 모든 단계가 이어지고 t_마지막 − t₁ ≤ `window`(없으면 화면 기간)면 **성립** |
| 결과 | 성립 · 일부(앞에서부터 k단계까지 이어짐 — "①→② 이어짐, ③ 없음") · 없음. 이어진 단계도 tᵢ가 처음이 아니라 마지막이면 "이후에도 있음"으로 적는다. **판단 근거**(단계마다 tᵢ·n)를 늘 함께 그린다(SC2-R6) |
| 정확도 | 처음·마지막 두 시각만으로 본 **순서 후보**다(사이 사건의 정확한 짝을 찾지 않는다). 카드 ⓘ에 "처음·마지막 시각으로 본 순서" |
| 그리기 | 키 하나 = 단계 칸 2~4개를 화살표로(짝 문서 §11), 단계 없음은 점선 칸. 키 여럿 = 키마다 한 줄(이어진 단계 수 큰 순, 같으면 t₁ 이른 순) `rows`개 |
| 근거로 가기 | 단계 칸의 "근거 보기" = Search: 그 단계 질의의 펼친 조건 + 키 값(`key` 칸이 필드면 `eq`) + 기간 [처음ᵢ, 마지막ᵢ] |
| 상한 | 단계 2~4, 키 ≤ 1,000(`then` 상한), 단계 질의 행 ≤ IR `group_by.limit`(원천 상한 그대로), `tolerance_s` 0~3,600(기본 60 — 장비 사이 시계 어긋남), `window` ≤ 7일 |
| 시각 어긋남 | 장비 시각은 수신 설정 시간대로 맞춰졌다고 본다(security-content-v2 §4.5 추정). 그보다 큰 어긋남은 `tolerance_s`를 올려 덮지 않는다 — 카드에 "장비 시각 차이가 크면 순서가 틀릴 수 있음" |

예 — CO1([entity.ip_chain.json](examples/widgets/entity.ip_chain.json), 질의 3개): 원천 = 이 IP가 **출발지**(`bind ip → src_ip`)인 로그 `group_by(category, action)` + 처음·마지막·고유 포트 → 정찰(공통, traffic 차단 + 포트 ≥ 20), `attempts` = 탐지 `group_by(dst_ip)` → 공격 시도(표적별), `allowed` = 허용 traffic `group_by(dst_ip)` + `then dst_ip ← attempts` → 같은 표적 허용(표적별). `key = dst_ip`. CO2(여러 출발지)는 같은 모양에 `key = src_ip`, 단계 질의마다 `group_by(src_ip)`(목적지 일치는 보지 않는다 — 카드에 적는다).

### 4.25 공격 전·중·후 (`phase_compare`)·겹쳐 그리기 (`layers`) (S11, DL1·DL4·DH1, SC2-R7)

**기준 시각 (`time.anchor`)** — 질의 기간을 화면 기간이 아니라 **다른 질의의 행 하나**에서 정한다.

| 규칙 | 내용 |
|---|---|
| 기준 행 | `input`(검색 원천, 보통 `from: attacks` + `bind attack → attack_id`, `limit: 1`)의 첫 행 |
| 시작·끝 | `start`·`end` 칸. 끝이 `null`이거나 `open_when`이 맞으면 끝 = 지금(진행 중) |
| 구간 | `part`: `span` [시작 − `pad`, 끝 + `pad`) · `pre` [시작 − `pad`, 시작) · `during` [시작, 끝) · `post` [끝, 끝 + `pad`). 지금보다 뒤는 지금에서 자른다. `pad` 기본 30분, 1분~24시간 |
| 행 없음 | 기준 질의가 빈 결과면 다른 질의를 보내지 않고 카드에 "공격을 찾지 못했습니다(보관 기간이 지났을 수 있음)" |
| 화면 기간 | 이 위젯은 화면 기간 고르개와 무관하다 — 카드 머리 범위 칩에 "공격 기준 ±30분" |

**`phase_compare`** — 원천 = `time_series` + `time.anchor`(`part: span`). 간격은 §4.3 사다리로 [시작 − pad, 끝 + pad)에서 고른다.

| 규칙 | 내용 |
|---|---|
| 구간 나누기 | 버킷을 `bucket_start`로: 전 = < 시작, 중 = 시작 ≤ · < 끝, 후 = ≥ 끝. 버킷 단위라 경계가 간격만큼 어긋날 수 있다 — 발에 "구간 경계 ±‹간격›" |
| 줄(`rows`) | 행을 `where`로 골라 구간마다: `sum` = 합, `max` = 가장 큰 버킷, `avg_rate` = 합 × `multiplier` ÷ 구간 초(구간 초 = 그 구간 버킷 수 × 간격, 빈 버킷 포함), `max_rate` = max(버킷 합) × `multiplier` ÷ 간격 초 |
| 비율(`ratios`) | 구간마다 `derive` `ratio`와 같은 계산(§4.12: 분모 0이면 "–") |
| 공격 전 대비(`vs_pre`) | 중 ÷ 전 × 100. DL4 "정상 유지율"은 통과(tx) 줄에 — 공격 트래픽이 통과에 섞였는지는 가릴 수 없다(추정치라고 ⓘ에 적는다) |
| 진행 중 | 후 구간은 "진행 중"(값 없음). 중 구간은 지금까지 |
| 색 | 줄·비율의 `delta_polarity`로 전 → 중 변화를 칠한다(§4.22 표) |

**`layers`** — 층 2~3개를 위아래로 쌓은 작은 시계열(x축·십자선 공유, **층마다 축 하나 — 보조축 금지**, 짝 문서 §11).

| 규칙 | 내용 |
|---|---|
| 층 | `input`(기본 `main`)의 `time_series` 결과를 `chart`(`line`·`stacked_bar`·`mirror_area` 모양 그대로)로. `weight` = 높이 비율 |
| 간격 | 위젯 안 시계열 질의는 같은 간격(§4.21) — 층의 버킷이 맞는다 |
| 음영(`shade`) | `input`(검색, 보통 `from: attacks`)의 행마다 [`start`, `end` 또는 지금)을 모든 층 뒤에 상태 "위험" 색 6~8%. 화면 기간 밖은 자른다, 앞에서 50행까지. `label` 칸 값을 음영 위 작은 글자(공격 존)로 |
| 쓰지 않는 것 | 층에 `baseline`(질의 예산)·`derive`의 섞인 칸. 층 안 `ref_lines`는 된다 |
| 옛 위젯 | v1 M-FW1의 "차단 비율 보조축", M-IPS8 "두 축 선"은 이 모양으로 옮긴다(A 후속) |

DH1 예([ddos.health_layers.json](examples/widgets/ddos.health_layers.json)): 원천 = 자원(`avg(cpu_usage)`·`max(session_count)`), `traffic` = 방향별 바이트(거울), `attacks` = 공격 행(음영). DL1 예([ddos.attack_phase_compare.json](examples/widgets/ddos.attack_phase_compare.json)): 기준 `attack` 행 + 원천 = 카운터 바이트 `group_by(outcome, stat_direction)`, `then zone → stat_zone`(공격 존의 카운터만 — DDoS 존과 카운터 존 이름이 같다는 것은 추정, security-content-v2 §4.7).

### 4.26 요일 × 시간 히트맵 (`heatmap_week`)·행 추이 (`row_trend`)·순위 변화 (`rank_change`) (S11, VA1·VA4)

**`heatmap_week`**

| 규칙 | 내용 |
|---|---|
| 원천 | `time_series` `interval: 1h`, `auto_interval` 거짓(V26). `group_by`가 있으면 `where`(없으면 모든 행)의 값을 시마다 더한다 |
| 접기 | 버킷 시작을 **보는 사람 브라우저 시간대**(SC2-D10)의 (요일, 시)로. `fold: avg`(기본) = 칸 합 ÷ 기간 안에 그 칸이 나온 횟수(빈 버킷 0 포함), `sum` = 칸 합 |
| 빈 칸 | 기간 안에 한 번도 나오지 않은 칸(기간 < 7일) = "없음" 무늬. 0과 구분한다 |
| 기간 | 7일·28일을 권한다. 28일 = 672점(롤업 1h) |
| 그리기 | 7행 × 24열, `week_start`(기본 월) 행이 위. 색 = 계열 1 한 색 5단계(짝 문서 §7.2), 칸 말풍선(요일·시·값·평균에 쓴 주 수) |
| 누르기 | 칸 = 그 (요일, 시)의 버킷들 — 거르기가 아니라 `search`/`open`(대상이 `clicked_bucket`이면 그 칸의 **가장 최근** 버킷) |

**`row_trend`** (순위 표·목록의 "추이" 칸, 폭 96px·높이 20px)

| 규칙 | 내용 |
|---|---|
| 질의 | `input` = `time_series` 보조 질의: `group_by`에 `key`, `then: key ← main`, `limit` = 원천 행 수 이상. 간격 = 사다리(§4.3)에서 **버킷 48개 이하**가 되는 가장 작은 값(§4.21의 "같은 간격"에서 빠진다) |
| 그리기 | 행의 키와 같은 계열의 `column`을 버킷마다(빈 버킷 0). 축·눈금 없음, 마지막 점만. 계열이 없는 행은 빈 칸(0선이 아니다 — 잘렸을 수 있다) |

**`rank_change`** — 원천의 `compare: previous_period` 결과로 행마다 이전 순위를 찾는다(같은 정렬). "변화" 칸: ↑n · ↓n · = · 신규(이전 결과에 없음). 이전 결과가 원천 `limit`에 잘렸으면 "신규"는 "이전 상위 N 밖"의 뜻이다 — 칸 ⓘ에 적는다.

### 4.27 카드 장비 유형 칩 (`device_types`, S11, J16 남은 문제 2)

통합·연계 위젯 카드 머리의 장비 유형 칩(짝 문서 §1.5)을 그리려면 위젯이 쓰는 유형 목록이 응답에 있어야 한다. server가 위젯마다 계산해 content.yaml `Widget.device_types`로 준다.

| 순서 | 출처(`source`) | 규칙 |
|---|---|---|
| 1 | `declared` | 위젯 `device_types`(이름)가 있으면 그것 |
| 2 | `query` | 없으면 질의 조건: 원천·보조 질의의 `scope.device_type`과 펼친 정적 조건의 `device_type` `eq`·`in` 값의 합집합 |
| 3 | `category` | 그것도 없으면 질의 `scope.category`마다 레지스트리에서 그 카테고리 매핑이 있는 장비 유형의 합집합(module → 장비 유형은 레지스트리 사전) |
| 4 | `none` | 셋 다 없으면 빈 목록 — 화면은 칩을 그리지 않는다("전체") |

- 항목 = `DeviceTypeRef` + `registered`(테넌트에 그 유형의 등록 장비가 있나). 화면은 `registered`인 것만 칩으로 그린다(SC2-D16과 같은 뜻 — 없는 유형을 보이지 않는다).
- 칩은 `group: integrated` 위젯에만 그린다. `device_type`·`any` 위젯은 탭·"‹유형›으로 거름"이 말해 준다(§4.17).
- 질의는 바꾸지 않는다 — 칩은 표시일 뿐이다. 선언한 유형이 질의와 어긋나면(유형을 적었는데 질의가 그 유형 로그를 못 읽음) 생성기가 잡지 못한다(작성 규칙).

### 4.28 질의 예산·캐시·실패 (S11, SC2-N1·N2·N5)

**위젯 하나의 질의 수 ≤ 3**(SC2-N2, 생성기 V28):

| 셈 | 질의 |
|---|---|
| 원천 | 1 |
| 보조 질의 | `inputs` 수(≤ 2) |
| 비교 | `compare: previous_period` 1(`rank_change`도 이것) |
| 기준선 | `baseline` 1 + `last_week`(기본 참) 1 |

- `baseline.last_week`와 `compare: previous_period`는 함께 쓰지 않는다(타일 변화 배지는 기준선이 있으면 지난주 대비). 기준선 위젯에 보조 질의를 두지 않는다(타일 작은 추이는 `reduce`로 원천을 쓴다).
- 기준선 계열 × 점 ≤ 20,000(SC2-N1): 점 = (`weeks` − 1) × 168 + ⌈최대 기간⌉ₕ, 계열 = 원천 `time_series.limit`(없으면 1). 최대 기간 = 놓인 화면의 `time.max_range`(없으면 30일). 넘으면 생성기가 거절(V22).
- 화면 전체: 보이는 보기의 질의는 동시에 8개까지 줄을 선다(SC-N4) — 위젯 안 여러 질의·탭 머리 질의·데이터 시작 질의가 모두 이 줄에 선다. 같은 요청(펼친 IR + 기간이 같다)은 한 번만 보낸다(§4.7).

**캐시** (화면 메모리, 탭·사용자마다)

| 결과 | 다시 읽는 때 | 이유 |
|---|---|---|
| 기준선 | 기간 끝이 다음 시(時)로 넘어갈 때(최대 1시간 기억) | 7일 이상 지난 1시간 칸은 바뀌지 않는다(롤업 지연은 몇 분) |
| 데이터 시작 | 1시간 | 하루 단위 값 |
| 지난주 | 위젯 새로고침마다, 단 최소 300초 | 지난주 구간도 지금과 함께 움직인다 |
| 원천·보조·비교 | 자리 `refresh_s`(§4.7) | 지금 값 |
| 떠난 보기 | 5분(§4.16) | – |

**실패와 일부 결과** (짝 문서 §8에 더한다)

| 상황 | 그리는 법 |
|---|---|
| 원천 실패 | 카드 오류(§8 그대로). 다른 질의 결과도 그리지 않는다 |
| 기준선·데이터 시작 실패 | 값은 그리고 띠 없이, 발에 "평소 범위를 읽지 못했습니다 · 다시 시도". 탭 "!" 없음 |
| 지난주 실패 | 지난주 선·배지 없이 그린다(발 문구 없음 — 덜 중요) |
| 보조 질의 실패(점수·잇기·전중후·겹치기·행 추이) | 점수·잇기·전중후 = 카드 오류("일부 질의 실패 — 다시 시도"; 일부로 판정하면 뜻이 바뀐다). 겹치기 = 실패한 층만 "이 층을 읽지 못함", 음영 실패는 음영 없이. 행 추이 = 추이 칸만 비움 |
| `then` 빈 값 | 질의를 보내지 않고 빈 결과 — 점수 항목 0, 잇기 단계 "없음"(**"확인 못함"이 아니다**) |
| `then`·원천 잘림 | 발에 "상위 N개만 계산"(SC2-R9) |
| 기준 행 없음 | "공격을 찾지 못했습니다" |
| 사용 불가 | 어느 질의든 실행 불가면 위젯 전체 `unavailable`(§4.21) |
| 기준선 쌓는 중 | §4.22 — 띠·"!" 없이 "기준선 쌓는 중(N일)" |

### 4.29 되돌아보기 기간 (`time.lookback`)·기간 안 조건 (`within_range`) (S12, NW1·NW2·NW3, SC2-D4 (c))

> 쉬운 요약: "지난 30일에 한 번도 없던 공격명이 오늘 나왔다"를 보려면 화면 기간(24시간)보다 **긴 기간**을 읽어야 한다. 질의에 되돌아볼 길이를 적으면
> 화면이 그만큼 앞에서부터 읽고, 받은 행 가운데 처음 본 시각이 **화면 기간 안**인 것만 남긴다. 값 종류가 적은 필드(공격명·존 쌍·국가)에 쓴다.
> 종류가 많은 필드(IP·포트·앱)는 원본 30일을 훑게 되므로 원천 `entities`(§4.30)를 쓴다.

| 칸 | 자리 | 뜻 |
|---|---|---|
| `time.lookback` | 원천·보조 질의 | 질의 기간 = [to − max(`lookback`, 화면 기간 길이), to). 1d~90d. `anchor`와 함께 쓰지 않는다(스키마) |
| `row_filter.within_range: true` | `top_table`·`list`, S14부터 점수 칸 `score.columns[].where`(§4.23) | 칸 값(시각)이 **화면 기간** [from, to) 안인 행만. 시각이 아니거나 `null`이면 거짓 |

| 규칙 | 내용 |
|---|---|
| 쓰는 곳 | `group_by`·`top_n`·`count`·`distinct_count` 질의와 검색. **`time_series`에는 쓰지 않는다** — x축이 화면 기간과 어긋난다. 비교(`compare`)·기준선 위젯에도 쓰지 않는다(둘 다 기간을 따로 옮긴다) (V29) |
| 정렬 | "처음 본 것"은 `min(event_time)` 늦은 순(`sort first_seen desc`)으로 받는다 — `limit`에 잘려도 화면 기간 안의 행은 앞에 있다. 잘렸으면 발에 "상위 N개만"(§4.28) |
| 비용 | 롤업으로 답할 수 있는 필드만(`basis: rollup`, 레코드 원천). 30일 × 1d 롤업이면 가볍다. 원본(`basis: raw`)에 `lookback`을 쓰면 원본 30일을 훑는다 — 생성기는 막지 않지만 Dashboard·Monitor에는 두지 않는다(SC-N1) |
| 장비 고르개·알약 | 그대로 모든 날에 붙는다(기간만 길어진다) |
| 화면 기간 칩 | 카드 머리 범위 칩에 "지난 30일 중 처음"(§4.25 기준 시각 칩과 같은 자리) |
| 누르기 | 드릴다운·검색의 기간은 **화면 기간**이다(되돌아본 기간이 아니다) — 누른 것은 "이 기간에 나온 그것"이다 |

예 — NW1([ips.first_seen_signatures.json](examples/widgets/ips.first_seen_signatures.json)): `group_by(signature)` + `min`·`max(event_time)`·`count`, `time.lookback: 30d`, `row_filter {first_seen, within_range}`.

### 4.30 원천 `entities` — 개체 단위 행 (S12, NW4·RK "처음 봄"·EN1 머리 카드, spec/ir/README.md §3.4)

IR 원천 `entities`(개체 하나 = 행 하나, 날 단위 상태 표)를 콘텐츠는 `source.from: "entities"`로 읽는다. 규칙은 원천 `attacks`(§4.11)와 같다.

| 규칙 | 내용 |
|---|---|
| 범위 | `scope`에는 `device_type`만(행에 카테고리·모듈 칸 범위가 없다 — `category`는 행의 **칸**이라 조건 `category eq …`으로 쓴다). 쓸 수 있는 이름 = sources.json `entities.fields`(V3) |
| 시간 | 날 단위(UTC)로 넓혀 읽는다(IR §3.4) — "지난 1시간" 화면에서 `entity_events`는 오늘 하루 전체다. 그래서 **개체 원천 위젯은 Monitor(1시간 기본)에 두지 않고** Dashboard(24시간·7일)·Analysis·옆 패널에 둔다. 카드 ⓘ에 "날 단위" |
| 처음 본 것 | `group_by(entity_ip)`(또는 `entity_value`) + `min(entity_first_seen)` 늦은 순 + `row_filter within_range`. 원천 필터에 `entity_first_seen gte` 를 쓰지 않는다(IR §3.4 — 장비별 행에 걸린다) |
| 드문 것 | 화면 기간(예 30일) 동안 `entity_days ≤ N` — 행 조건(`row_filter lte`) 또는 원천 필터(`entity_days lte`; 장비별 행이라 "그 장비에서 드문 것") |
| 개체 사전 | `entity_ip`를 개체 `ip`의 필드에 더하면 표의 IP 칸에서 옆 패널(`peek`)이 열린다(V19는 원천 칸을 받는다). `entity_value`는 종류가 섞여 개체로 두지 않는다 |
| 사용 가능 | 엔진이 `capabilities().sources`에 `entities`를 알리지 않으면 위젯은 `unavailable`(§4.5, 이유 "개체 상태 표 없음") |
| 위험 점수 "처음 봄" | RK1 모델에 항목 `first_seen`(+10), 보조 질의 `from: entities`(`scope: {}` — 위젯의 `category` 범위를 받지 않게), `then entity_ip ← main src_ip`, 점수 칸 `key: entity_ip` + `where within_range`(S14, §4.23). "허용 연결" 항목은 뺐다 — 단계 잇기(CO1)가 본다 |

예(NW4, H가 원천을 실행한 뒤 A가 넣는다 — 지금 예제에 두지 않는 이유: 예제 팩은 server가 기동 때 펼친다):

```json
{ "kind": "stats", "from": "entities",
  "filter": [{ "op": "eq", "field": "entity_kind", "value": { "type": "string", "value": "src_ip" } },
             { "op": "eq", "field": "category", "value": { "type": "string", "value": "threat" } }],
  "aggregation": { "kind": "group_by", "fields": ["entity_ip"],
    "metrics": [{ "op": "min", "field": "entity_first_seen", "alias": "first_seen" }, { "op": "sum", "field": "entity_events" },
                { "op": "distinct_count", "field": "device_type", "alias": "device_types" }],
    "sort": [{ "key": "first_seen", "order": "desc" }], "limit": 100 } }
```
+ `viz.row_filter {"column": "first_seen", "within_range": true}` — IR 예제 [q19](../ir/examples/stats/q19-entities-new-sources.json).

### 4.31 사건 띠 (`viz.kind: event_strip`) (S12, EN1·EN2, 짝 문서 §7 표)

> 쉬운 요약: 개체 하나가 **어느 장비에서 언제** 보였는지를 장비 유형마다 한 줄로, 같은 시간축에 점으로 그린다. 공격 구간이 있으면 같은 축에 막대 줄을 더한다.

| 규칙 | 내용 |
|---|---|
| 원천 | `time_series` + `group_by`에 `lane`(보통 `device_type`), 계열 `limit` ≤ 8 = 줄 ≤ 8 (V31). `where`가 있으면 그 행만 |
| 줄 | `lane` 칸 값마다 한 줄. 순서 = 장비 유형 사전 `order`(lane이 `device_type`일 때), 아니면 값 합 큰 순. 줄 이름은 사전 라벨 |
| 점 | 버킷 값 > 0이면 점 하나. 크기 3단계 = 위젯 안 0 아닌 값의 세 구간(⅓·⅔ 분위). 겹치는 점은 묶어 숫자. 말풍선: 줄·버킷 시각·값 |
| 구간 막대(`spans`) | `input`(검색 보조 질의, 보통 `from: attacks` + `bind`)의 행마다 [`start`, `end` 또는 지금) 막대를 맨 아래 줄 `lane_label`에. 화면 기간 밖은 자른다, 앞에서 50행까지. `label` 칸 값을 막대 위 작은 글자로 — `layers`의 `shade`(§4.25)와 같은 계산 |
| 누르기 | 점 = `time_zoom`(그 버킷) · `filter`(줄 값) · `search`. 막대 = 공격 `peek` |
| 쓰는 곳 | IP·존·장비 옆 패널과 조사 화면(SC2-N3 원본). 줄 = 장비 유형이라 위젯 갈래는 보통 `integrated` |

예 — EN1([entity.ip_event_strip.json](examples/widgets/entity.ip_event_strip.json)): `time_series(1h, group_by device_type, limit 8)` + 인자 `ip`(src_ip·dst_ip `or`).

### 4.32 행 꼬리표 (`viz.tags`) (S12, BH1·BH3, A17b 남은 문제 5)

> 쉬운 요약: 표의 행마다 조건으로 이름표("포트 스캔"·"호스트 훑기")를 붙인다. 두 표로 나누던 것을 한 표로 보이고, 이름표로 거를 수도 있다.

| 규칙 | 내용 |
|---|---|
| 자리 | `top_table`·`list` |
| 값 | `rules`를 차례로 보고 `when`(모두 참, §4.9 비교 + 수 비교)이 맞는 **첫 규칙의 `value`**가 `name` 칸 값. 맞는 규칙이 없으면 `null`. 같은 `value`를 여러 규칙에 써서 "또는"을 만든다 |
| 순서 | ① 원천(·점수·계산한 칸) 표 → ② 꼬리표 → ③ `row_filter`(꼬리표 칸을 볼 수 있다) → ④ 그리기. `when`은 ①의 칸만 본다(V32) |
| 그리기 | `columns`가 `name`을 가리키면 그 칸에 `label` 칩(`tone` 색 + 글자, 색만으로 알리지 않는다). `null`은 빈 칸. 칸 머리말 = `tags.label` |
| 누르기 | 꼬리표 칸은 필드 칸이 아니다 — 알약이 되지 않는다(§4.18) |
| 경계 | 꼬리표는 받은 행에만 붙는다. 질의 `limit`에 잘린 행은 판정하지 못한다 — 발에 "상위 N 출발지 중"(§4.28) |

예 — BH1([fw.scan_sources.json](examples/widgets/fw.scan_sources.json)): 고유 포트 ≥ 20 + 고유 목적지 ≤ 3 = 포트 스캔, 반대 = 호스트 훑기, 둘 중 하나만 ≥ 20 = 넓게 두드림 + `row_filter scan_kind in [...]`.

### 4.33 알람 룰 (`alerts/<id>.json`, S24)

> 기준: [docs/spec/alerting.md](../../docs/spec/alerting.md) 확정 v2 §4.3·§4.4. 예제: [examples/alerts/](examples/alerts/) — 기본 알람 9개(시스템 6 + 위협 3) 전부.

**장비 지식은 `applies_to`와 IR의 필드·값에만 있다**(ADR-0009). 새 장비 유형의 대표 위협 알람은 파일 하나를 더하면 되고 엔진 코드를 고치지 않는다(AN-K3).

| 칸 | 뜻 |
|---|---|
| `version` / `rule_version` | 콘텐츠 형식 버전(`v0`) / 룰의 판(1부터). 명세 예시의 `version: 1`은 `rule_version`이다 — 위젯·화면 파일과 같은 자리에 형식 버전을 두려고 이름을 나눴다 |
| `kind` | `realtime`(realtime, 5초) · `periodic`(server 스케줄러, 30초) · `health`(server 상태 평가기, 5초) — AL-D17 |
| `applies_to` | `"*"` 또는 장비 유형 이름 목록. 엔진은 `device_type in [코드…]`로만 쓴다 |
| `scope` | 알람 대상 종류(AL-R5). 위협 룰은 `tenant`·`site`·`device`만 — 그 단위 **안에서** 묶음 키마다 센다 |
| `filter`·`threshold`·`group_by` | 로그 룰: IR 필터 그대로 + "창 동안 N건 이상"(미끄럼 창) + 묶음 키(realtime ≤ 2) |
| `clear_filter` | realtime만: 이 로그가 오면 열린 알람에 메모·조건 해소(AL-D24, DDoS 종료) |
| `aggregation` + `condition`, `evaluate_every` | periodic만: IR 집계 + 지표 칸 비교, 평가 간격(≥ 10초) |
| `health` | `check`(판정 이름) + `params` + `levels`(단계별 심각도) |
| `caution` | 로그 룰만, 선택(S30 — core-flow CF-D13 "주의 상자"): `filter`(근거 범위 안에서 셀 로그) + `text`(문구 틀, 자리표시 `{count}`) + `count_gte`(보일 조건, 기본 1). server가 알람 상세에서 근거 구간의 기간·대상·묶음 키 값으로 **룰 `filter` 대신** 이 `filter`를 세어 문장을 채운다(alerting.yaml `AlertCaution`). 예: 방화벽 차단 룰 → `action = allow` "차단 알람인데 허용 {count}건이 섞여 있다" |
| `suppress`·`severity`·`auto_resolve`·`default_enabled` | 억제 창(기본 15m — AL-D6), OCSF 심각도 이름(AL-D5), 자동 해결(**health만** — AL-D20), 설치 때 켜짐(AL-R15) |

채널은 콘텐츠에 없다 — 받는 사람은 설치 때 비어 있고(화면 알림만), 사용자가 덮어쓰기(`PUT /api/v1/alert-rules/{id}/override`)로 정한다(§4.4.2).

**장애 판정(`health.check`) v0** — 판정은 server 코드이고 룰은 임계만 정한다. 값은 열린 문자열이다. `forward.*` 4개는 전송 기본 알람(FW-D11, A24 `schema/content/alerts/sys.forward_*.json`·`sys.forwarder_down.json`)이 쓰고, 입력은 ops-metrics.yaml `ForwardRuleMetrics`(`disconnected_since`·`hold_ratio`·`gaps_total`)와 forwarder 프로세스 수집 상태다. 평가는 server(상태 평가기, forwarding.md §5 T8).

| `check` | 대상(`scope`)·묶음 키 | `params` | `levels`의 판정 값 |
|---|---|---|---|
| `device.log_gap` | `device` | `gap`(학습 전 고정 임계, 길이 — G4), `learned`(학습 뒤 MO-R2 판정을 쓸지) | – |
| `disk.usage` | `process` × 파티션 | – | 사용률 0~1 |
| `ingest.backlog` | `process` | `store_lag_seconds`(store 소비자 지연), `drop_for`(역압·UDP 버림이 이어진 길이) | – |
| `process.down` | `process` | `consecutive_failures`(연속 수집 실패 수) | – |
| `realtime.lag` | `process` | `lag_seconds`, `for`(이어진 길이) | – |
| `forward.disconnected` | `process` × 전송 규칙(`rule_id`) | `for`(끊김이 이어진 길이, 기본 룰 60s), `exclude_udp`(UDP 규칙 제외 — 연결이 없다) | – |
| `forward.hold` | `process` × 전송 규칙 | – | 보류 한도 사용률 0~1(`hold_ratio` — 시간·크기 중 큰 쪽) |
| `forward.gap` | `process` × 전송 규칙 | – (`gaps_total`이 늘면 발동 — 잃은 구간은 지나간 일이라 `auto_resolve: false`로 둔다) | – |
| `forward.process_stale` | `process`(forwarder) | `stale_for`(지표가 오지 않은 길이, 기본 룰 30s) | – |
| `audit.backlog` | `process`(server) | `max_pending`(감사 아웃박스에 쌓인 수, 기본 룰 10000), `max_age`(가장 오래된 것의 나이, 기본 룰 10m) — 둘 중 하나만 넘어도 발동(access.md §4.4.3·AC-R21, P5) | – |
| `store.rollup_error` | `process`(ingest) | – (`io.store_rollup_errors_total`이 늘면 발동 — 첫 관측·되감김(재기동)은 기준만 잡는다. 빠진 롤업은 지나간 일이라 `auto_resolve: false`, 재계산 `clips-ctl rollup recompute`로 고친다 — H39 PA-4) | – |
| `store.retention_early_delete` | `process`(ingest) | – (`io.store_retention_early_deleted_days_total`이 늘면 발동, 건수 = 늘어난 날 수 — 첫 관측·되감김(재기동)은 기준만 잡는다. 지운 날은 되돌릴 수 없어 `auto_resolve: false`. 디스크를 늘리거나 보관 기간을 줄인다 — FX11, system.yaml §7) | – |
| `notify.failure` | `channel` | – (재시도까지 실패하면 발동). **화면 알림으로만** 보낸다 — 덮어쓰기의 `channels`를 무시한다 | – |
| `report.failure` | `report`(예약 ID, 예약 없는 실행이면 실행 ID) | – (보고서 생성이 다시 시도까지 실패하면 발동, 같은 예약의 다음 성공으로 해소 — RP-R9·RP-D10, reports.yaml §3). **화면 알림으로만** — 소유자 메일은 보고서 모듈이 따로 보낸다 | – |
| `report.delivery_failure` | `report` | – (보고서 메일이 재시도까지 실패하면 발동, 같은 예약의 다음 발송 성공으로 해소). **화면 알림으로만** | – |

### 4.34 탭 보드 — 메뉴 × 장비 유형 보드 (`menu.tab`, J39, docs/ui/type-tabs.md T1~T7)

> 쉬운 요약: Dashboard·Monitor·Analysis·Report 모두 같은 탭 줄 **[통합] [방화벽] [IPS] [DDoS] …** 이다. 탭 하나 = 보드 파일 하나(`dashboard.firewall` 등).
> 새 장비 유형의 탭은 보드 파일을 더하면 생긴다(코드 변경 없음, AN-K3). 장비가 없는 유형의 탭은 숨는다.

| 규칙 | 내용 |
|---|---|
| 탭 보드 | `menu.tab`이 있는 보드. `presentation`은 `page`(또는 없음) — 보기(`views`)를 두지 않는다(스키마). 이름은 `<구역>.overview`(통합)·`<구역>.<유형 키>`를 권한다(작성 규칙 — 엔진·화면은 이름을 해석하지 않는다) |
| 탭 줄 | 한 구역의 탭 보드를 `menu.tab`으로 묶는다. 첫 탭 = `overview`(통합, 글자는 화면이 "통합" — 구역에 통합 탭 보드가 없으면 화면이 그 구역의 내장 통합 화면을 통합 탭으로 쓴다: Analysis = 조사, T5·navigation.md), 그다음 장비 유형 탭을 각 탭 첫 보드의 `menu.order` 순으로, 끝에 "＋ 다른 장비 유형"(SC2-D16). 장비 유형 탭 글자 = `menu.tab_label` |
| 한 탭에 보드 여럿 | 같은 `section`·`tab`의 보드는 `order` 순이고 첫 보드가 기본. 화면은 탭 안에서 `menu.label`(없으면 `title`)로 고르게 하고 주소 `board=`에 남긴다(§4.4). 같은 탭의 보드는 `tab_label`·`device_types`가 같다(V34) |
| 장비 유형 탭 | `tab` ≠ `overview`. 보드 `device_types`(필수, 스키마)가 §4.2 1번으로 모든 위젯에 붙고, 장비 상태 위젯에는 `device_type_code`로 붙는다(§4.2). `global` 자리 없음(V34). `group: integrated` 위젯을 두지 않는다(§4.17 — 유형으로 거르면 뜻이 없다) |
| 통합 탭 | `tab` = `overview`. 장비를 가로지르는 공통 질문만(T2) — `group: device_type` 위젯을 두지 않는다(V34). 유형 전용 정보는 그 유형 탭의 머리 숫자(`badge`)가 "숫자 + 링크" 몫을 한다 |
| 한 정보는 한 곳에 | 같은 `section`에서 통합 탭 보드에 놓은 위젯을 장비 유형 탭 보드에 다시 놓지 않는다(V34, docs/ui/type-tabs.md T4 — 공통 위젯과 수신이 끊긴 장비는 통합 탭에만). 메뉴(구역) 사이의 반복은 묻는 기간이 달라 막지 않는다 |
| 숨김 (T7, SC2-D16) | 장비 유형 탭 보드의 `enabled`는 전처럼 "테넌트에 `device_types`의 등록 장비가 있나"(content.yaml `Board.enabled`)다. **탭 보드에서는 흐리게(SC-D4)가 아니라 숨김**: 화면은 `enabled: false`인 장비 유형 탭을 탭 줄에 그리지 않고 "＋ 다른 장비 유형" 목록에 둔다. 질의·머리 숫자도 보내지 않는다. 통합 탭은 숨지 않는다(`enabled: false`면 전처럼 안내). 등록돼 있지만 로그가 없으면 탭은 보이고 화면이 "로그 없음 — 수신 설정" 안내를 둘 수 있다(화면 몫) |
| 머리 숫자 `badge` | 보드의 `badge`(보기 `badge`와 같은 모양·뜻 — `stat` 위젯, `tone`, `range`, `when`, `refresh_s`). 질의 = 그 위젯을 이 보드에서 펼친 것(§4.2 1~4) + 이 보드의 장비 고르개, 기간 = `badge.range`(없으면 화면 기간). 한 탭에 하나(V34). 화면은 탭 줄을 그릴 때 구역의 탭 보드 응답(`GET /api/v1/content/boards/{id}`)에서 `badge`·`widgets`를 읽는다. 화면 동시 질의 8개(SC-N4)에 함께 센다 |
| 기간·필터·장비 | 기간·필터 알약은 탭 사이에 이어진다(T6, SC2-D15) — 알약의 필드가 새 탭 보드의 `filter_fields`에 없으면 그 탭에서는 붙지 않는다(§4.20). 장비 고르개는 탭마다 따로(§4.16과 같다). 기간이 새 탭 보드의 `time.ranges`·`max_range` 밖이면 그 보드의 `default_range` |
| 불러오기 | 보이는 탭의 보드만 질의한다(§4.16과 같다). 머리 숫자는 숨지 않은 탭마다 |
| 드릴다운 | 대상은 보드 ID 그대로(`target.board`). 대상이 탭 보드면 화면이 그 탭으로 연다. 대상 `view`는 보기 화면(§4.16)에만 쓴다 |

**옛 보기 화면에서 옮기기(이행 규칙).**

| 옛 것 (S11-IA) | 탭 보드 |
|---|---|
| `tabs`·`selector` 화면 하나 + `views[]` | 구역의 탭 보드 여럿. 보기 하나 = 보드 하나(배치·`refresh_s`·`badge`를 옮긴다) |
| 통합 보기(`group: integrated`, ID 아무거나) | `menu.tab: overview` |
| 장비 유형 보기 `id`·`label`·`device_types` | `menu.tab` = 보기 `id`, `menu.tab_label` = 보기 `label`, 보드 `device_types` = 보기 `device_types` |
| 보기 `order` | 보드 `menu.order`(구역 안 유일, V8) |
| 자리 `global: true` | 통합 탭에서는 뜻이 없어 뺀다. 장비 유형 탭에는 둘 수 없다 — 그 정보는 통합 탭에 둔다(T4 한 정보는 한 곳에) |
| 주소 `?tab=<보기 id>`·`?view=<보기 id>` | `?tab=<menu.tab>`. 통합 보기 ID는 `overview`로 읽는다. 옛 링크가 열리도록 보기 ID = 탭 키로 옮긴다 |

- 한 구역에 보기 화면(`tabs`·`selector`, `menu` 있음)과 탭 보드를 **함께 두지 않는다**(V34). 탭 보드가 하나라도 있는 구역은 `menu`가 있는 콘텐츠 보드가 모두 탭 보드다.
- 보기 화면(§4.16)은 v0에서 그대로 유효하다(옛 팩·예제). 새 콘텐츠는 탭 보드를 쓴다.
- 탭 보드를 모르는 화면(J39 이전)은 탭 보드를 v1 메뉴 줄처럼 그린다(`menu.label` 순, `enabled: false`는 흐리게) — 틀리지 않고 모양만 옛것이다.

### 4.35 원천 `alerts` — 알람 목록 (CC1, A27, docs/spec/type-content.md §4.7)

> 쉬운 요약: 통합 탭의 "알람 요약"과 유형 탭의 "이 유형 알람"을 위젯으로 그린다. 새 API는 없다 — 화면이 Alerts 화면과 같은 알람 목록 API(`GET /api/v1/alerts`)를 부른다.

| 규칙 | 내용 |
|---|---|
| 부르는 API | alerting.yaml `listAlerts`. 권한도 그 API의 것(`alerts:alert:read`) — 없으면 그 위젯만 "권한 없음"(§6과 같다) |
| 인자 | `handling_state`(생략하면 **열린 알람** = `new`·`acknowledged`·`assigned` — server가 펼칠 때 채운다), `condition_state`, `severity`, `rule_kind`(→ API `kind`), `sort`(기본 `severity`), `limit`. 펼친 모양은 content.yaml `AlertsWidgetSource`(`queries[]`·`sort`·`range`·`limit`) |
| 룰로 거르기 | `rule_ids`(1~3). API `rule_id`가 하나뿐이라 **룰마다 요청 하나**다. 화면은 받은 행을 합쳐 `sort` 순서(`severity`면 심각도 내림차순 → `last_at` 내림차순, `last_at`·`first_at`이면 그 시각 내림차순)로 다시 늘어놓고 `limit`까지 쓴다. 응답 하나라도 `page.has_more`면 합친 결과도 잘린 것이다 |
| 장비 유형 | 알람에는 장비 유형 칸이 없다. 그래서 §4.2의 IR 조건(1~6·8, 화면 `device_types` 포함)을 **적용하지 않고**, 유형은 룰(`applies_to`)로 고른다. 장비 유형 보기(7번)·장비 유형 탭 보드(§4.34)에서는 화면이 그 유형 코드를 API `device_type_code`로 넣고, server가 `applies_to`가 겹치는 룰(기본·사용자 `user.*` 모두)의 알람만 준다(FC1 — `"*"` 룰의 알람은 들지 않는다). `rule_ids`는 **선택**이다 — 주면 그 룰들로 더 좁히고(요청마다 `device_type_code`도 함께), 룰마다 `applies_to`가 보드 `device_types`와 겹쳐야 한다(V35 — 안 겹치면 늘 빈 결과). 통합 탭은 인자 없이 모든 알람을 볼 수 있다. (A27~FC1 전: 유형 탭은 `rule_ids` 필수였다 — 사용자 룰이 유형 탭에 나오지 않았다) |
| 기간 | `range: none`(기본) — 기간 없음(열린 알람은 오래돼도 열려 있다). `range: board` — 화면 기간을 `from`·`to`로(API가 `last_at`에 건다, 최근 알람 목록) |
| 결과 칸 | alerting.yaml `Alert`의 홑값 속성: `id`, `rule_id`, `rule_title`, `kind`, `severity`, `scope_type`, `scope_id`, `scope_name`, `handling_state`, `condition_state`, `count`, `fire_count`, `reopen_count`, `first_at`, `last_at`, `in_maintenance`, `late_evaluated`, `updated_at`. 배열·객체 칸(`group_values`·`assignee`·`resolution`)은 그리지 않는다 |
| 그리는 법 | `list`, `stat`(`value.column = row_count`, 선택 `row_filter` — §4.13과 같다), `bar`(`value.column = row_count` — 받은 행을 `category` 값마다 센다. `order: dictionary`면 `severity`는 `informational`→`fatal` 순). 그 밖의 부품·`derive`·`compare`·`baseline`은 쓰지 않는다(V10). 잘린 결과(`has_more`)의 숫자는 "N+" |
| 드릴다운 | `open`으로 내장 화면 `alerts`(Alerts 화면)만. `pass`·`filter`·`routes` 없음. `filter`·`exclude`·`peek`·`search`·`expand`는 쓰지 않는다(알람은 로그가 아니다). 알람 한 건 상세는 Alerts 화면 몫 |
| 질의 예산 | 요청 수 = `rule_ids` 수(없으면 1) ≤ 3(V28). 같은 요청(같은 인자)을 쓰는 위젯끼리는 한 번만 보낸다(§4.7) |
| 장비가 보낸 문자열 | 알람에는 묶음 키 값처럼 장비 문자열이 들어갈 수 있다 — 글자로만 그린다(SC-N5) |
| 옛 화면·server | 이 원천을 모르는 화면은 "이 콘솔이 그릴 수 없는 위젯"(§8). 모르는 server는 위젯을 펼치지 못해 실패하므로 콘텐츠(A)는 이 원천을 펼치는 server(H)와 함께 나간다(H → A 순서, 콘텐츠 팩이 server 안에 함께 배포된다) |

### 4.36 원천 `alert_summary` — 기간 알람 요약 (FX12, docs/spec/report.md RP-G1)

> 쉬운 요약: 보안 요약 보고서에 "이 기간에 알람이 몇 건 생기고, 몇 건 해결됐고, 끝에 몇 건 남았고, 해결까지 평균 얼마 걸렸나"를 큰 숫자 타일로 보인다. Monitor › 알람이 "지금 열린 알람"이라면 이것은 **기간 요약**이다.

| 규칙 | 내용 |
|---|---|
| 부르는 API | alerting.yaml `summarizeAlerts`(`GET /api/v1/alerts/summary`). 권한은 그 API의 것(`alerts:alert:read`) — 없으면 그 위젯만 "권한 없음"(§6) |
| 인자 | 화면 기간을 늘 `from`·`to`로(기간 없는 요약은 없다). `rule_kind` → API `kind`. 장비 유형 보기(7번)·장비 유형 탭 보드(§4.34)에서는 `alerts`와 같이 유형 코드를 `device_type_code`로 넣는다(룰 `applies_to`로 고른다). §4.2의 IR 조건(1~6·8)은 적용하지 않는다 |
| 결과 | 한 행: `raised`(기간에 새로 생김), `resolved`(기간에 해결), `open_at_end`(기간 끝에 남음), `mean_resolve_seconds`(해결된 알람의 평균 처리 시간, 없으면 `null`). 뜻은 alerting.yaml `summarizeAlerts` 표 |
| 그리는 법 | `stat`만(`value.column`이 위 칸 중 하나). 처리 시간은 `unit: seconds`. 같은 요청을 쓰는 타일끼리는 한 번만 부른다(§4.7) — 네 타일이 요청 하나다 |
| 비교 | `compare: previous_period`면 비교 기간(보고서는 RP-D4 달력 단위)으로 한 번 더 부른다. 비교 값이 없거나 0이면 "비교 불가"(§4.3과 같다) |
| 보고서 | server 보고서(PDF·Excel)도 같은 경로·같은 인자로 부른다 — 화면과 파일의 숫자가 같다(RP-R12). 골든 사례 `alert_summary_*`(report-goldens.json) |
| 드릴다운 | `open`으로 내장 화면 `alerts`만. `pass`·`filter` 없음 |
| 옛 화면·server | 모르는 화면은 "그릴 수 없는 위젯"(§8). 모르는 server는 위젯을 펼치지 못하므로 콘텐츠(A)는 이 원천을 펼치는 server(H)와 함께 나간다(H → A 순서) |

## 5. 검사 규칙

| # | 규칙 | 검사 |
|---|---|---|
| V0 | 모든 파일이 스키마를 통과한다(IR 부분 포함) | Go `spec/verify` `TestContentExamplesValidate`·`TestContentFilesValidate` |
| V1 | 파일 이름 = `<id>.json`, id가 겹치지 않는다 | Go + 생성기 |
| V2 | `scope`·`device_types`의 카테고리·장비 유형·모듈이 사전에 있다. `module`과 `category`가 함께 있으면 모듈의 카테고리와 같다 | 생성기 |
| V3 | 쓰는 필드(조건·집계·지표·정렬·`fields`·`pass.to`)가 **그 범위에서 쓸 수 있는 이름**이다: 공통 필드 + `scope.category`의 카테고리 필드 + `scope.module`에 남은 장비 칸. `from: attacks`면 spec/ir/sources.json `attacks.fields`이고 `scope.category`·`module`은 거절(§4.11). 별칭·`tenant_id`·`site_id`는 거절. 화면의 `filter`는 배치된 **모든** 위젯이 쓸 수 있는 이름만. 화면의 `params`는 §4.10(V8) | 생성기 |
| V4 | `const_ref`가 `constants.json`에 있다. 상수의 필드도 쓰는 위젯의 범위로 다시 본다 | 생성기 |
| — | 조건의 리터럴 타입이 필드 타입과 맞다(IR README §4.3을 먼저) | 생성기 |
| V5 | 그리는 법(`row_filter.column` 포함)·드릴다운 `pass.column`이 원천의 결과 칸에 있다(§3.1 표). `derive`가 있으면 계산한 표(`per` + 계산한 칸)에, 장비 상태 타일이면 + `row_count` | 생성기 |
| V6 | v0 밖의 지표(S7 `min`·`max`·`avg` 등)는 `alias`를 적는다. 결과 칸 이름이 겹치지 않는다 | 생성기 |
| V7 | 드릴다운: 대상 화면이 있다, `pass.to`가 대상 인자(화면) 또는 범위 안 필드(검색)다, 대상의 필수 인자를 모두 넘긴다, `filter`는 검색 대상에만, `clicked_bucket`은 시계열에만, `log_detail`은 검색 원천에만 | 생성기 |
| V8 | 화면: 배치 위젯이 있다, 격자 안·겹치지 않음, `device_selector`는 `device_types`와, 메뉴 자리(`section`+`order`) 유일, 위젯 `scope.device_type`이 화면 `device_types` 안(밖이면 늘 빈 결과), 인자 이름 유일·타입이 필드와 맞다. 인자 적용 범위(§4.10 ①~④): 필드마다 쓰는 위젯이 하나 이상, 적용 필드가 비는 자리는 `ignore_params`에 적는다, `ignore_params`는 화면 인자 이름 | 생성기 |
| V9 | `requires`가 §4.5 목록에 있다 | 생성기 |
| V10 | `line`·`stacked_bar`·`mirror_area` ⇔ `time_series` 원천. 검색 원천은 `list`로만, 장비 상태 원천은 `list` 또는 `stat`(`value.column = row_count`, §4.13), 알람 원천은 `list`·`stat`·`bar`(`value.column = row_count`, §4.35), 기간 알람 요약 원천은 `stat`만(`value.column` = 결과 칸, §4.36). `stat`의 `row_filter`는 장비 상태·알람 원천에만. `compare`는 `stat`에만(원천 `stats`·`alert_summary`). `auto_interval`은 `time_series`에만. `from`이 `records` 밖이면 그 원천의 `aggregation_kinds`(spec/ir/sources.json)만 — `attacks`는 S13부터 `time_series`(버킷 = 공격 시작 시각, spec/ir §3.3), `entities`는 `time_series` 없음(§4.11·§4.30) | 생성기 |
| V11 | 형식 키·값에 제품명이 없다(ADR-0008) | Go `TestContentSchemasHaveNoProductName` |
| V12 | 상수의 필드가 색인에 있고 주입 필드가 아니다(범위는 쓰는 위젯에서 V4로 다시 본다) | 생성기 |
| V13 | `derive`(§4.12): `stats` 원천이고 `top_n`이 아니다. `per`·`numerator`/`denominator.column`·`where.column`이 원천 결과 칸이다. 시계열이면 `per`에 `bucket_start`. 계산한 칸 이름이 원천 칸·`per`·서로와 겹치지 않는다. `where` 칸이 `per`에 없다. `where.const_ref` 상수는 `eq`·`in` 노드 하나이고 리터럴이 문자열·수(`string`·`int64`·`double`·`ip`·`country`)다. 계산한 칸에 `rate`를 쓰지 않는다 | 생성기 |
| V14 | `ref_lines`(§4.14): `column`이 원천 결과 칸이다. `measure`가 `measures[].column` 중 하나다. `side`는 `mirror_area`에만 | 생성기(A17) |
| V15 | `routes`(§4.14): `column`이 그린 표의 칸이다(V5와 같은 표). 값이 경우끼리 겹치지 않는다. 경우마다 V7(대상·`pass`·필수 인자·`filter`는 검색에만). `column`이 `device_type`이면 값이 사전의 장비 유형 이름이고, 대상이 `device_types`가 있는 화면이면 그 목록 안이다(밖이면 늘 빈 화면) | 생성기(A17) |

| V16 | 보기(§4.16): `tabs`·`selector`에 `views`·`page`·`drawer`에 `layout`(스키마). 통합 보기 하나·가장 작은 `order`, 보기 ID·`order` 유일, 보기 `device_types` ⊆ 화면 `device_types`(있을 때)·사전에 있음, 보기마다 V8(배치·격자·겹침·위젯 유형 ⊆ 보기 유형), `badge.widget`이 있고 `stat`, 드릴다운 대상 `view`가 대상 화면의 보기 | Go(모양·예제) + 생성기(A17) |
| V17 | 갈래(§4.17): `scope.device_type` ⇒ `group: device_type`. `integrated` 위젯은 장비 유형 보기에 `global` 자리로만, `device_type` 위젯은 통합 보기에 두지 않는다 | Go(예제) + 생성기(A17) |
| V18 | 동작(§4.18): 종류마다 하나, `default` ∈ 동작(묵시 포함), `filter`·`exclude`의 `columns`·`peek.column`은 그린 표의 필드 칸, `conditions`는 `stat`에만·상수 참조와 `eq`·`in`만, `peek`은 개체를 정할 수 있다(`entity`가 사전에 있거나 칸의 필드가 사전에 있다), 필드 칸에 개체 칸이 있으면 `peek`이 동작에 있고 `default`가 있으며 `filter`·`exclude`가 아니다(G7 — 개체 칸 규칙은 생성기만, J46), `open`은 `target`이 `search`가 아니거나 `routes`가 있을 때, `time_zoom`은 `time_series`에만, `expand`는 레코드 검색에만 | Go(모양·예제) + 생성기(A17) |
| V19 | 개체 사전(§4.19): 필드 하나는 종류 하나에, 필드가 색인(또는 sources.json)에 있고 타입이 `type`과 맞는다, `drawer` 화면이 `presentation: drawer`, `page`가 `page`, 둘 다 인자 하나(필수, 같은 타입) | Go(예제) + 생성기(A17) |
| V20 | `drawer` 화면(§4.19): 메뉴·장비 고르개·보기 없음, 인자 하나 필수(스키마). 다른 위젯의 `open` 대상이 되지 않는다(옆 패널로만 연다) | Go(스키마) + 생성기(A17) |
| V21 | 보조 질의(§4.21): `id`가 위젯 안에서 유일하고 `main`이 아니다. `then.input`·`anchor.input`·`score.columns[].input`·`stages[].input`·`layers[].input`·`row_trend.input`·`shade.input`은 `main` 또는 있는 `id`. 의존 순환 없음·깊이 ≤ 2. 질의마다 V2~V4·V6·V10(그 질의의 `scope`로 — 없으면 위젯 `scope`). `then.column`이 가리키는 질의의 결과 칸, `then.field`가 그 질의 범위의 필드이고 타입이 `then.type`과 맞다. `bind.param`이 놓인 화면의 인자이고 필드 타입이 인자 `type`과 맞으며, 놓인 자리가 그 인자를 `ignore_params`에 적었다. `anchor.input`은 검색 질의이고 `start`·`end`·`open_when.column`이 그 결과 칸 | Go(모양·예제 일치) + 생성기(A17b) |
| V22 | 기준선(§4.22): `stat`·`line`·`mirror_area`에만, 원천 `stats` + `from: records`. `measure`가 그리는 값, `where.column`이 결과 칸. 시계열 원천의 `stat`은 `reduce` 필수(아니면 두지 않음), `reduce: sum`은 `distinct_count` 지표와 쓰지 않는다. `badge.when: outside_baseline`의 위젯은 `baseline`이 있는 `stat`. 기준선 계열 × 점 ≤ 20,000(§4.28) | Go(모양·예제) + 생성기(A17b) |
| V23 | 위험 점수(§4.23): `model`이 `constants.json` `scores`에 있고 `factors[].factor`가 그 모델에 있다. `key`가 원천 결과 칸, 입력의 키 칸(`columns[].key`, 기본 `key` — S14)이 `columns[].input` 질의의 결과 칸, `columns[].column`·`where.column`이 그 질의 결과 칸, 이은 칸 이름이 서로·원천 칸과 겹치지 않는다, 항목 값의 칸이 이은 칸, `name`·`reasons`가 겹치지 않는다. `top_table`에만. 항목 `device_types`가 사전에 있다 | Go(모양·예제) + 생성기(A17b) |
| V24 | 단계 잇기(§4.24): 단계 `id` 유일, 단계 칸(`first`·`last`·`count`·`where.column`)이 그 질의 결과 칸, `per_key`가 참이면 `key`가 그 결과 칸, `window` ≤ 7일 | Go(모양·예제) + 생성기(A17b) |
| V25 | 전중후·겹치기(§4.25): `phase_compare`는 `time_series` 원천 + `time.anchor`(`part: span`), 줄·비율 칸이 결과 칸. `layers` 층의 질의는 `time_series`, 층 그림은 V5·V10·V14를 그 질의로, 층에 `baseline` 없음. `shade.input`은 검색 질의 | Go(모양·예제) + 생성기(A17b) |
| V26 | 히트맵·행 추이(§4.26): `heatmap_week` 원천 = `time_series` `interval: 1h` + `auto_interval` 거짓. `row_trend.input`은 `time_series`이고 `group_by`에 `key`, `then`이 `key ← main`. `rank_change`면 원천 `compare: previous_period`(V10의 "compare는 stat에만"에 순위 표 + `rank_change`를 더한다) | Go(모양·예제) + 생성기(A17b) |
| V27 | 장비 유형 칩(§4.27): 위젯 `device_types`가 사전에 있고, `scope.device_type`이 있으면 그 하나와 같다 | 생성기(A17b) |
| V28 | 질의 예산(§4.28): 원천 + `inputs` + 비교 + 기준선(+ 지난주) ≤ 3. `baseline.last_week`와 `compare: previous_period`를 함께 쓰지 않는다. 기준선 위젯에 `inputs` 없음 | Go(예제) + 생성기(A17b) |
| V29 | 되돌아보기(§4.29): `time.lookback`은 `time_series`·`compare`·기준선 위젯에 쓰지 않는다. `within_range`의 칸이 시각(timestamp 필드 또는 `min`·`max` 시각 지표)이다 | Go(모양·예제) + 생성기(**A 후속**) |
| V30 | 원천 `entities`(§4.30): 이름은 sources.json `entities.fields`, `scope`는 `device_type`만, `time_series` 없음 — V3·V10의 `attacks` 규칙을 그대로 | 생성기(V3·V10이 sources.json으로 이미 본다) |
| V31 | 사건 띠(§4.31): 원천 `time_series` + `group_by`에 `lane`, 계열 `limit` ≤ 8, `value.column`·`where` 칸이 결과 칸, `spans.input`이 검색 질의이고 칸이 그 결과에 있다 | Go(모양·예제) + 생성기(시간 축 부품·`lane` 칸은 이 PR, 나머지 **A 후속**) |
| V32 | 행 꼬리표(§4.32): `name`이 원천·계산한 칸과 겹치지 않는다, `when` 칸이 꼬리표 전의 표에 있다, `value`가 규칙끼리 같은 `label`·`tone`을 쓴다 | Go(모양·예제) + 생성기(`when` 칸·표에 더하기는 이 PR, 나머지 **A 후속**) |

| V33 | 알람 룰(§4.33): 파일 이름 = `<id>.json`, `id`가 `user.`로 시작하지 않는다(사용자 룰 자리), 종류별 칸 조합·`auto_resolve`·위협 룰 `scope`·realtime `group_by` ≤ 2(스키마). `realtime`이면 `threshold.window` ≤ 15분이고 `filter`·`clear_filter`가 alerting.md §4.3.2 범위(정규식 없음 — AL-D21, `wildcard`는 앞 고정 + `*` 하나, 집계 없음). `applies_to`가 사전에 있다. 필드가 `applies_to` 장비 유형에서 쓸 수 있는 이름이다(V3과 같은 방법). `health.check`가 server가 아는 판정이다. `caution`(S30): 로그 룰에만(스키마), `filter` 필드가 `applies_to` 장비 유형에서 쓸 수 있는 이름이다(V3과 같은 방법, realtime 범위 제한은 받지 않는다 — server가 실행한다), `text`의 자리표시가 `{count}`뿐이다. 골든: 룰마다 걸리는·안 걸리는 표본 로그(`log-schema.json` `example`) | Go(스키마·예제 — `s24_contract_test.go`) + 생성기(**A 후속**, alerting.md §5.2 #3) |

| V34 | 탭 보드(§4.34): 모양(`page`만·장비 유형 탭은 `device_types`·`tab_label` 필수·통합 탭은 `tab_label` 없음·`badge`는 탭 보드에만)은 스키마. 같은 `section`·`tab`의 보드끼리 `tab_label`·`device_types`가 같다, 한 탭에 `badge` 하나, `badge.widget`이 있고 `stat`(V16과 같다), 장비 유형 탭에 `global` 자리·`group: integrated` 위젯 없음, 통합 탭에 `group: device_type` 위젯 없음, 구역에 탭 보드가 있으면 `menu`가 있는 콘텐츠 보드는 모두 탭 보드이고 보기 화면(`tabs`·`selector`)이 없다 | Go(스키마 — `tabboards_contract_test.go`) + 생성기(J39 3단계) |

| V35 | 알람 원천(§4.35): 결과 칸이 §4.35 표에 있다(V5), 그리는 법은 V10, `rule_ids`가 `alerts/<id>.json`의 기본 룰이다, 장비 유형 탭 보드에 놓인 위젯에 `rule_ids`가 있으면 룰마다 `applies_to`가 보드 `device_types`와 겹친다(`"*"` 룰 거절 — FC1부터 `rule_ids`는 선택), `scope`·`requires` 없음, 드릴다운은 `open` → `screen: alerts`만(`pass` 없음), 요청 수 ≤ 3(V28) | Go(스키마·예제 — `cc1_contract_test.go`) + 생성기(A27) |

생성기 검사는 `schema/generator` `ContentPack`이고 `./gradlew :schema:generator:generate`·`build`(최신성 검사) 때 돈다. `schema/content/`가 없으면 건너뛴다.
엔진은 콘텐츠를 다시 믿지 않는다 — server는 펼친 질의도 실행 API에서 IR 검증·상한을 똑같이 거친다.

## 6. 결정: 위젯 데이터는 화면이 기존 API를 직접 부른다

`/api/v1/content/widgets/{id}/data`를 **두지 않는다.** 화면은 펼친 `source.request`에 §4.2의 동적 부분을 더해
`POST /api/v1/stats/query`·`POST /api/v1/logs/search`·`GET /api/v1/devices/status`를 부른다.

| 근거 | 내용 |
|---|---|
| 사용자 결정 | SC-D6 "위젯마다 `/api/v1/stats/query`를 부른다. 묶음 실행은 측정에서 느릴 때만" |
| 실행 경로 하나 | 권한·테넌트 주입·본문 상한·행 수 상한·`meta`(`took_ms`, `from_rollup`, 엔진)가 그대로 따라온다. 위젯 경로를 따로 두면 같은 검사를 두 번 구현한다 |
| 권한상 얻는 것 없음 | 위젯 경로는 결국 `stats/query`를 감싼다. `stats/query` 권한이 있는 사용자는 어떤 IR이든 보낼 수 있으므로 "콘텐츠 질의만 허용"이 보안 경계가 되지 못한다 |
| 측정 | 엔진 비교·롤업 적중을 위젯 단위로 그대로 본다(SC-N2 측정은 구현 작업) |
| 대가 | 화면이 조립 규칙(§4.2)을 구현한다. 그래서 정적 부분은 server가 미리 합쳐 주고, 화면은 `and` 하나만 더한다 |

느리면(SC-N4 8개 상한으로도 SC-N2를 못 맞추면) `POST /api/v1/stats/query:batch` 같은 묶음 실행을 **추가**한다 — 같은 IR 배열을 받으므로 이 형식은 바뀌지 않는다.

## 7. 묶음 생성물 (A13이 더한다)

server는 원천 파일 디렉터리를 읽지 않고 **생성물 하나**를 클래스패스 리소스로 읽는다(검색 프리셋 `gen/json/search-presets.json`과 같은 방식, schema/README.md §7).

| 칸 | 내용 |
|---|---|
| `schema_version` | 레지스트리 버전 |
| `pack_version` | 원천 파일 전체의 다이제스트(RFC 8785 정규화 + SHA-256, `sha256:<16진수>`). content.yaml `pack_version`·`ETag`의 원천 |
| `constants`, `widgets`, `boards` | 원천 그대로(키 = id, 정렬). 이름 → 코드 풀이는 넣지 않는다 — 사용자 정의 장비 유형이 실행 중에 생기므로 server가 요청 때 푼다 |
| `entities` | `constants.json`의 개체 사전(§4.19) 그대로(키 = 종류, 정렬). 사전이 없으면 빈 객체. server는 없는 묶음(옛 팩)도 빈 사전으로 읽는다 (A17·H16) |
| `scores` | `constants.json`의 위험 점수 모델(§4.23) 그대로(키 = 모델 이름, 정렬). 모델이 없으면 빈 객체. server가 위젯 `viz.score.model`을 풀 때 읽는다 (A17b·H17) |

A13 몫: 생성기에 이 생성물을 더하고(`Generator.files()`, `GeneratedArtifactsUpToDateTest`), `SchemaResources`에 리소스 상수를 둔다.

## 8. 버전과 변경 규칙

- 형식 버전 **v0**(`"version": "v0"`). IR 버전과 따로 움직인다.
- **FX12 (2026-12-26)** — 추가라 **v0 그대로**: 위젯 원천 `alert_summary`(§4.36, content.yaml `AlertSummaryWidgetSource`, alerting.yaml `summarizeAlerts`)와 보고서 시계열의 버킷 시간대(§4.3 — 보고서 구역 보드는 `time_series.time_zone`에 시스템 시간대, spec/ir §3.8 3.8a). 위젯 정의는 바뀌지 않는다(시간대는 화면·server가 넣는다).
- **FX8 (2026-12-26)** — 형식은 그대로(**v0 그대로**), 뜻 검사만 더했다: 같은 구역의 통합 탭과 장비 유형 탭에 같은 위젯을 두지 않는다(§4.34 V34). 장비 상태 원천(`device_status`·`device_outages`)의 끊김 기준이 장비별(학습한 평소 간격, 없으면 기본 300초 — device-registry.yaml)이 됐다 — 원천 모양은 그대로다.
- **CC1 알람 원천 (2026-12-25, A27)** — 새 `source.kind`·내장 `screen` 값 추가라 **v0 그대로**: 위젯 원천 `alerts`(§4.35, docs/spec/type-content.md §4.7 CC1), 드릴다운 `screen: alerts`, content.yaml `AlertsWidgetSource`·`AlertsWidgetQuery`. 알람 목록 API(alerting.yaml)는 바꾸지 않는다. §4.2 조립 순서도 그대로다(알람 원천에는 적용하지 않는다). 화면은 모르는 원천을 "그릴 수 없는 위젯"으로 둔다. CC2(행 단위 파생 값)는 이 판에 넣지 않았다 — 쓰는 질문(DD11)이 P2라 A27 MVP 밖이다.
- **J39 탭 보드 (2026-12-25)** — 선택 칸 추가라 **v0 그대로**: 화면 `menu.tab`·`menu.tab_label`·`badge`(§4.34), content.yaml `Menu.tab`·`tab_label`·`Board.badge`. §4.2 조립 순서는 그대로이고, 장비 유형 탭 보드의 `device_status` 원천에 `device_type_code`를 넣는 것만 더했다(H37 인자를 그대로 쓴다). 탭 보드를 모르는 server는 `menu.tab`을 버려 화면이 v1 메뉴 줄로 그린다 — 그래서 탭 보드 콘텐츠(A)는 `menu.tab`·`badge`를 옮기는 server(H)와 함께 나간다(H → A 순서, J39 3단계가 한 PR로 한다).
- **H37 (2026-12-23)** — 콘텐츠 형식은 바뀌지 않는다(**v0 그대로**). `device_status` 원천이 §4.2 7번(보기의 장비 유형)을 API 인자 `device_type_code`(device-registry.yaml, 선택·여러 번)로 받는다. 옛 server는 모르는 인자를 무시해 전처럼 모든 유형을 돌려준다 — 그래서 유형 보기에 `device_status` 위젯을 두는 콘텐츠(A)는 인자를 읽는 server(H)와 함께 나간다(H → A 순서, 콘텐츠 팩이 server 안에 함께 배포된다).
- **S30 (2026-12-22)** — 칸 추가라 **v0 그대로**: 알람 룰에 선택 칸 `caution`(§4.33, core-flow CF-D13). 없으면 전과 같다.
- **S24 (2026-12-21)** — 새 파일 종류 추가라 **v0 그대로**: `alert-rule.schema.json`(`alerts/<id>.json`, §4.33). 위젯·화면·상수 형식은 바뀌지 않는다. 묶음 생성물(§7)에 알람 룰을 넣을지는 A(alerting.md §5.2 #3)가 server(H) 적재 방식과 함께 정한다.
- 같은 버전에서 **허용**(추가만): 새 `viz.kind`(예: `geo` — G10), 새 `source.kind`, 새 선택 칸, `requires` 값, 내장 `screen` 값, `derive` `op` 값, 배열 상한 올리기(S10: 장비 상태 `limit` 100 → 1000).
- 화면(J14)은 모르는 선택 칸(`derive`·`ref_lines`·`routes` 등)을 만나면: `derive`·`row_count`를 모르면 그 위젯을 "이 콘솔이 그릴 수 없는 위젯"으로, `ref_lines`를 모르면 선 없이, `routes`를 모르면 기본 대상으로 간다.
- **금지**: 칸 이름·뜻 바꾸기, 필수 칸 추가, `enum` 값 지우기, §4.2 조립 순서 바꾸기.
- **S14 (2026-12-10)** — 선택 칸 하나 추가라 **v0 그대로**: 점수 칸 `score.columns[].key`(입력의 키 칸, 기본 `score.key`), 점수 칸 `where`에서 `within_range`를 화면 기간으로 읽기(§4.23). 예제 RK1의 "허용 연결" 보조 질의 → "처음 봄"(원천 `entities`). 화면이 `key`를 모르면 키 칸을 `score.key`로 찾아 그 항목이 늘 0점이 된다 — 그래서 `key`를 쓰는 점수 위젯은 J(화면)가 `key`·`within_range`를 읽은 뒤 실제 콘텐츠에 넣는다(H는 `viz`를 그대로 옮긴다).
- **S13 (2026-12-10)** — 콘텐츠 형식은 바뀌지 않는다. `source.aggregation`이 IR을 그대로 `$ref`하므로 IR S13 추가(`group_by.having`, 지표 `percentile`, 원천 `attacks`의 `time_series`)를
  콘텐츠가 바로 쓸 수 있다(server·엔진이 실행한 뒤 — H). 규칙: `percentile`도 V6대로 `alias`를 적는다. 받은 행 조건(`row_filter`, §4.9)은 limit에 잘린 뒤의 거르기라
  "조건에 맞는 것 전부가 후보"여야 하면 `having`을 쓴다(느린 스캔, 장비를 가로지른 처음 본 것 — spec/ir §3.6). 생성기는 `having.key`가 지표 칸인지(4.16) 본다(A 후속).
- **S12 (2026-12-10)** — 모두 선택 칸·`enum` 값 추가라 **v0 그대로**: 질의 `time.lookback`(`time`은 `anchor` 또는 `lookback` 하나 — `required: [anchor]`를 "둘 중 하나"로 **풀었을** 뿐 옛 파일은 그대로 유효),
  `RowFilter.within_range`, `viz.kind` `event_strip`, `top_table`·`list`의 `tags`, IR 원천 `entities`(spec/ir §3.4)를 `from`으로. 화면은 모르는 칸을 만나면 — `tags`는 꼬리표 칸을 비우고,
  `within_range`·`lookback`·`event_strip`·`from: entities`를 모르면 그 위젯을 "이 콘솔이 그릴 수 없는 위젯"으로 둔다(거르지 않은 행·짧은 기간으로 "처음"을 잘못 보이지 않게).
- **S11 (2026-12-10)** — 모두 선택 칸·`enum` 값 추가라 **v0 그대로**: 위젯 `device_types`, 원천 `inputs`·`then`·`bind`·`time`, `viz.kind` 4개(`heatmap_week`·`chain`·`phase_compare`·`layers`),
  `stat`의 `reduce`·`spark`, `stat`·`line`·`mirror_area`의 `baseline`·`delta_polarity`, `top_table`의 `score`·`row_trend`·`rank_change`, `RowFilter`의 `gt`·`gte`·`lt`·`lte`, 보기 `badge.when`, 상수 파일 `scores`.
  뜻이 넓어진 옛 규칙 둘: V10에 "시계열 원천의 `stat`(+`reduce`)"과 "`compare`를 쓰는 순위 표(+`rank_change`)"를 더했다(옛 파일은 그대로 유효). 화면은 모르는 칸을 만나면 — `baseline`·`spark`·`delta_polarity`·`row_trend`·`rank_change`는 없이 그리고,
  `score`·`reduce`·`inputs`를 모르면 그 위젯을 "이 콘솔이 그릴 수 없는 위젯"으로 둔다(값이 틀리게 보이는 것보다 낫다). server(H)는 `inputs`·`score` 모델·`device_types`·`input_fields`를 펼치기 전까지 이 칸을 모른다 — 그동안 S11 위젯을 실제 콘텐츠(A)에 넣지 않는다(H → A 순서).
- **S11-IA (2026-12-09)** — 모두 선택 칸 추가라 **v0 그대로**: 화면 `presentation`·`views`·자리 `global`, 위젯 `group`, 드릴다운 `default`·`actions`, 대상 `view`, 상수 파일 `entities`, §4.2 7·8번(끝에 더함).
  화면 `layout`은 `tabs`·`selector`에서는 두지 않는다 — 필수에서 "모양에 따라"로 **풀었을** 뿐 옛 파일은 모두 그대로 유효하다. 콘텐츠 팩은 server 안에 함께 배포되므로
  보기 화면(A18)은 보기를 펼치는 server(H16)와 함께 나가야 한다(H16 → A18 순서). 옛 화면(J14)은 응답의 `layout`(= 기본 보기)과 `drilldown`으로 v1처럼 그린다.
  v1에서 바뀐 뜻은 하나다: 드릴다운이 있는 위젯을 누르면 **이동하지 않고 거른다**(SC-R5 → SC2-R13, 사용자 결정). 이동은 메뉴의 `open`·`search`로 남는다.
- 화면(J14)은 모르는 `viz.kind`를 만나면 "이 콘솔이 그릴 수 없는 위젯"으로 자리만 그린다(새 부품이 콘솔보다 먼저 배포될 수 있다).
- IR이 커지면(S7 `min`·`max`·`avg`) 이 형식은 바꾸지 않아도 된다 — `aggregation`이 IR을 그대로 `$ref`한다.

## 9. 미결정

| # | 질문 | 선택지 | 추천 |
|---|---|---|---|
| ~~CT-Q1~~ | **결정됨 (S8, 2026-12-09): (c)** — F11 공격 단위 표 + IR 원천 `attacks`(§4.11), 조건 `attack_state = open`. 아래는 원래 질문. **"진행 중인 공격만" 고르기.** M-DD2(진행 중 공격 표)·D4("진행 중 N")·D12(띠)는 "시작은 있고 끝이 없는 `attack_id`"만 남겨야 한다. 집계 **뒤** 조건(SQL `HAVING`, 예: `distinct_count(attack_phase) = 1`)이 IR v0·S7에 없다. M-DD1(간트)은 모든 공격을 그리므로 `open_when`(§4.8)으로 된다 | (a) IR `group_by`에 집계 뒤 조건 `having`(지표 칸 비교)을 추가(spec 후속, 엔진 3개 구현) (b) 화면이 받은 행을 걸러낸다 — `limit`에 잘린 행 때문에 틀릴 수 있다 (c) F11에서 공격 단위 행 테이블(SC-R8)을 두고 `attack_state` 필드로 거른다 | **(c) 뒤 (a).** SC-R8이 이미 "공격 단위 한 행"을 요구하고, 공격 수는 작아 원본 두 번(시작·종료)보다 싸다. 그전까지 (b)를 `limit` 1,000으로 임시 사용 — 표기는 `row_filter`(§4.9) |
| CT-Q3 | **다른 질의의 값을 기준선으로**(S10, §4.14). M-DD8 "회선 용량 대비"는 `physicalPort.speed`(metrics, 매핑 전)라 공격 속도 질의(threat)와 원천이 다르다 | (a) 기준선에 `source`(단일 값 집계)를 더해 위젯이 질의 둘을 갖게 한다 (b) 용량을 장비 등록 정보(device-registry)의 칸으로 두고 기준선 `device_attr`로 읽는다 (c) 용량 대비는 별도 위젯(포트 사용률 %)으로 | **(c) 먼저, 필요하면 (a).** `physicalPort` 매핑(A) 뒤 포트 사용률은 트래픽과 `speed`가 같은 레코드에 있어 질의 하나로 닿는다(계산 모양은 그때 정한다). (a)는 펼치기·동시 질의·사용 가능 여부가 모두 둘이 된다 |
| CT-Q2 | 콘텐츠 API 권한 문자열 | `content:board:read`(제안) / 화면 메뉴 권한과 묶기 | **`content:board:read`.** 위젯 데이터는 각 실행 API 권한이 따로 지킨다(§6) |

## 10. 검증

```bash
go test ./spec/verify/...                         # V0·V1·V11, 예제·실제 콘텐츠 모양, 거절 사례
./gradlew :schema:generator:test                  # V1~V28 (ContentPackTest·ContentPackComputeTest — 예제 + 규칙별 거절, A17·A17b). V29~V32 일부는 A 후속(Go s12_contract_test.go가 모양·예제 일치를 먼저 본다)
```
