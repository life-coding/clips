# 펼치기(expand) — 원문 한 줄 → 레코드 여러 개 (S7)

> 상태: **v0** (작업 S7, 2026-12-09). Journal 계약 v0에 **추가**만 한다(README §1.2).
> 근거: [보안 콘텐츠 명세 v1](../../docs/spec/security-content.md) SC-D2(카운터 로그는 펼친다)·§5.3(카운터 모듈)·SC-Q10(합계 행, lead 잠정)
> 쓰는 쪽: A(매핑 콘텐츠, 생성기 검사 — A11), D(ingest 펼치기 — D5), C(writer·reader — 필드 반영), F·G(저장 — F11), 아카이브·forward(단계 2)

> 쉬운 요약: DDoS 장비의 트래픽 통계 로그(`bridgePort`)는 한 줄에 "들어온 TCP 바이트, 들어온 UDP 바이트, … 나간 ICMPv6 차단 패킷"처럼
> 칸이 72개 있다. 이대로 저장하면 "방향별·프로토콜별 합"을 구할 때 칸 이름마다 질의를 따로 써야 한다.
> 그래서 줄 하나를 **(방향, 결과, 프로토콜)마다 레코드 하나**로 펼친다. 각 레코드는 `bytes`·`pkts` 두 값만 가진다.
> 그러면 `group_by(stat_direction, proto)` + `sum(bytes)` 하나로 답이 나온다.

## 1. 무엇을 정하나

| 절 | 정하는 것 | 주로 쓰는 쪽 |
|---|---|---|
| §2 | 매핑 파일의 `expand` 블록 모양과 생성기 검사 | A(콘텐츠·생성기) |
| §3 | ingest가 줄 하나를 레코드 N개로 만드는 규칙(각 레코드에 무엇이 담기나) | D |
| §4 | Journal: offset·멱등 키·원문 연결·부분 실패·격리 | C, D, F, G |
| §5 | 상한(적대적 입력 방어) | A, D |
| §6 | 저장·질의에 미치는 영향 | F, H, J |

변환 목록의 원천은 [schema/model/transforms.json](../../schema/model/transforms.json)이고, `expand`는 거기 **여섯 번째 변환**으로 올라 있다.
다른 다섯 변환(`copy`·`const`·`dict`·`time`·`sum`)은 칸 → 필드 하나이고, `expand`만 **줄 → 레코드 여러 개**다.

---

## 2. 매핑 규칙 — `expand` 블록

### 2.1 모양

모듈 매핑 파일(`schema/model/mappings/<모듈>.json`)의 최상위에 `expand`를 하나 둔다(없으면 펼치지 않는다 — 지금과 같다).

```json
{
  "module": "bridgePort",
  "category": "metrics",
  "common":          [ { "target": "event_time", "transform": "time", "from": ["date", "time"], "format": "yyyymmdd_hhmmss" } ],
  "category_fields": [
    { "target": "stat_zone",      "transform": "copy", "from": "zone_name" },
    { "target": "interface_name", "transform": "copy", "from": "nif_name" },
    { "target": "interval_ms",    "transform": "copy", "from": "delta_time" },
    { "target": "summary",        "transform": "dict", "from": "summary_type", "table": "summary_flag", "on_unknown": "keep_raw" }
  ],
  "expand": {
    "$comment": "방향 2 × 결과 3 × 프로토콜 5 = 30줄. *_total_* 칸은 다른 칸의 합이라 펼치지 않는다(두 번 센다)",
    "dimensions": ["stat_direction", "outcome", "proto"],
    "values": ["bytes", "pkts"],
    "rows": [
      { "set": { "stat_direction": "inbound",  "outcome": "rx",   "proto": 6 },  "from": { "bytes": "in_rx_tcp_bytes",      "pkts": "in_rx_tcp_pkts" } },
      { "set": { "stat_direction": "inbound",  "outcome": "rx",   "proto": 17 }, "from": { "bytes": "in_rx_udp_bytes",      "pkts": "in_rx_udp_pkts" } },
      "… 27줄 …",
      { "set": { "stat_direction": "outbound", "outcome": "drop", "proto": 58 }, "from": { "bytes": "out_drop_icmpv6_bytes", "pkts": "out_drop_icmp6_pkts" } },
      { "set": { "stat_direction": "outbound", "outcome": "drop", "proto": -1 }, "from": { "bytes": "out_drop_etc_bytes",    "pkts": "out_drop_etc_pkts" } }
    ]
  }
}
```

(예시의 `"… 27줄 …"`은 설명용이다. 실제 파일에는 줄 30개를 모두 적는다. 매핑 파일 자체는 A11이 만든다.)

| 칸 | 필수 | 뜻 |
|---|---|---|
| `dimensions` | 예, 1~4개 | 줄마다 **고정값**을 넣을 대상 필드 이름. 공통 필드 또는 그 모듈 카테고리의 필드 |
| `values` | 예, 1~4개 | 줄마다 **원천 칸에서 읽을** 대상 필드 이름. `int64` 또는 `double` 타입 필드 |
| `rows` | 예, 1~64개(§5) | 펼칠 줄 목록. 순서가 `expand_index` 순서의 기준이다(§3.2) |
| `rows[].set` | 예 | `dimensions`의 **모든** 이름 → 고정값(JSON 수 또는 문자열). 값은 대상 필드 타입이어야 한다 |
| `rows[].from` | 예 | `values`의 이름 → 원천 칸 이름. `values`의 이름을 **모두** 적는다(그 칸이 원천에 없는 장비도 있으면 §2.3) |
| `$comment` | 아니오 | 사람이 읽는 설명. 엔진은 무시한다 |

**카운터 차원의 이름.** 존·방향은 이미 `ddos.zone`·`threat.direction`이 쓰는 이름이고 공통·카테고리 필드의 이름 공간은 하나다(생성기 `OcsfNames`, field-index).
그래서 `metrics` 카테고리는 같은 뜻을 **`stat_zone`·`stat_direction`**으로 둔다(라벨 집합은 `threat.direction`과 같다). 인터페이스는 기존 `interface_name`을 쓰고 새 이름을 두지 않는다.
값은 공통 필드 `bytes`·`pkts`, 프로토콜은 공통 필드 `proto`다.

**왜 칸 이름 패턴이 아니라 명시 목록인가.** 원천의 칸 이름은 규칙을 벗어난다 — `bridgePort`의 72칸 중 `out_drop_icmp6_pkts` 하나만
`icmpv6`가 아니라 `icmp6`다(log-schema.json). `{dir}_{outcome}_{proto}_{unit}` 같은 패턴으로 만들면 이 칸을 조용히 놓친다.
명시 목록이면 생성기가 칸마다 존재를 검사해서 빌드에서 바로 실패한다. 장비마다 패턴 문법을 따로 둘 필요도 없다(ADR-0009 — 장비 지식은 콘텐츠에만).

### 2.2 프로토콜 "기타"

`proto`는 IANA 프로토콜 번호(공통 필드)다. 장비가 "TCP·UDP·ICMP·ICMPv6를 뺀 나머지"를 한 칸(`*_etc_*`)으로 묶어 보내면 해당 번호가 없다.
이 묶음은 **`proto = -1`** 로 적는다.

| 후보 | 버린 이유 / 고른 이유 |
|---|---|
| `proto`를 비운다 | "프로토콜 구분이 없는 레코드"(예: `physicalPort`)와 "기타"가 구분되지 않는다. 값이 없는 차원의 묶기 규칙도 엔진마다 다르다 |
| IANA 255(Reserved) 등 실제 번호 | 진짜 프로토콜 번호와 섞인다 |
| 카운터 전용 문자열 필드(`proto_group`) | 같은 뜻의 필드가 둘이 되고, 위젯이 이벤트·카운터를 같은 이름으로 가르지 못한다 |
| **`-1`** | IANA 번호는 0~255라 겹치지 않는다. `int32`라 저장·IR(`int64` 리터럴) 변경이 없다. 표시 라벨은 사전(`proto.json` `names`)에 `"-1": "Other"`를 더하면 된다(A11) |

- `-1`은 **펼치기의 `set`에서만** 쓴다. 장비가 칸으로 보낸 값이 음수면 지금처럼 변환 실패다(`raw.<칸>`).
- OCSF로 내보낼 때(forwarder, 단계 2) 음수 `proto`는 `connection_info.protocol_num`에 넣지 않는다.

### 2.3 생성기 검사 (빌드 실패 조건)

생성기(`schema/generator`)는 아래를 모두 검사한다. 하나라도 어기면 빌드가 실패한다 — 매핑·프리셋과 같은 방식이다. **구현은 A11**(첫 `expand` 매핑과 함께).

| # | 검사 |
|---|---|
| E1 | `dimensions`·`values`의 이름이 공통 필드이거나 **그 모듈 카테고리**의 필드다. JournalRecord 헤더 칸(`event_time` 등 `journal: header:*`)과 `category`는 안 된다 — 줄마다 헤더가 달라지면 안 된다 |
| E2 | 한 이름이 `dimensions`·`values`·`common`·`category_fields` 중 두 곳에 나오지 않는다(같은 필드를 두 번 담지 않는다, README §2) |
| E3 | `values` 필드 타입은 `int64` 또는 `double`이다 |
| E4 | `rows[].set`의 키 집합 = `dimensions`, `rows[].from`의 키 집합 = `values`. 값은 대상 타입에 맞는다(`string` 필드에 `enum`이 있으면 그 안의 값, `int32`는 범위 안) |
| E5 | `rows[].from`의 모든 칸이 그 모듈 원천(log-schema.json)에 있다. 한 칸을 두 줄에서 읽지 않는다(두 번 센다) |
| E6 | `rows[].set`의 조합이 줄마다 다르다(같은 조합 두 줄 = 두 번 센다) |
| E7 | `rows` 1~64개, `dimensions`·`values` 각 1~4개(§5) |
| E8 | `expand`를 쓰는 모듈의 카테고리가 `metrics`이면 `summary`(§3.4)를 `common`/`category_fields`/`dimensions` 중 한 곳에서 반드시 채운다 |

`rows[].from`이 읽은 칸은 **매핑된 칸**이 된다 — 장비 고유 필드(3계층)로 따로 담지 않는다(값이 이미 펼친 레코드에 있다. 지금의 `copy`가 읽은 칸과 같은 규칙).
`*_total_*`처럼 펼치지 않은 칸은 지금처럼 장비 고유 필드로 남는다(머리 레코드에만, §3.1).

---

## 3. ingest가 만드는 레코드

### 3.1 줄 하나에서 레코드 N개

파싱이 성공한 줄 하나에 대해 ingest(D5)는:

1. **줄 단위 처리를 한 번** 한다 — 지금과 같다. 헤더(`event_time_us` … `schema_version`), `common`·`category_fields` 매핑, 장비 고유 필드, 실패한 칸의 `raw.<칸>`.
   이 결과를 **바탕 필드**라 부른다.
2. `rows`를 순서대로 보고 **낼 줄**을 고른다(§3.3). 낼 줄 수를 N이라 한다.
3. 낼 줄마다 레코드 하나를 만든다.

| 레코드의 부분 | 머리(`expand_index` = 0) | 나머지(`expand_index` ≥ 1) |
|---|---|---|
| 헤더 9칸(`event_time_us` … `flags`) | 줄과 같다 | 줄과 같다(`flags`는 §3.3) |
| `raw` | 원문 그대로(상한·`FLAG_RAW_TRUNCATED`는 지금 규칙) | **비운다** — 원문은 머리에 있다(§4.2) |
| 공통·카테고리 바탕 필드(`stat_zone`, `interface_name`, `interval_ms`, `summary` …) | 담는다 | 담는다(위젯이 `stat_zone`별로 묶으려면 모든 레코드에 있어야 한다) |
| 장비 고유 필드(3계층), 바탕 필드의 `raw.<칸>` | 담는다 | **담지 않는다** — 줄당 한 번만 저장한다 |
| 그 줄의 `set` 값(`stat_direction`·`outcome`·`proto`) | 담는다 | 담는다 |
| 그 줄의 `values`(`bytes`·`pkts`)와 실패 칸의 `raw.<칸>` | 담는다 | 담는다 |
| `expand_index` / `expand_count` | 0 / N | k / N |

- 필드는 `field_id` 오름차순(README §2 권고). 같은 `field_id`를 두 번 담지 않는다 — E2가 보장한다.
- 카테고리 필드 `category`는 바탕 필드라 모든 레코드에 있다.

### 3.2 순번

`expand_index`는 **낸 줄**에 0부터 빈틈없이 붙인다(`rows`의 순서대로). 내지 않은 줄(§3.3)은 번호를 받지 않는다. 그래서 언제나 `0 ≤ expand_index < expand_count = N`이다.
`rows`의 몇 번째 줄이었는지는 레코드의 `set` 값이 알려 준다(E6으로 조합이 유일하다).

### 3.3 칸 값과 부분 실패

장비에서 오는 줄은 적대적이다(AGENTS.md §5.7). `values` 칸 하나를 읽는 규칙:

| 칸 상태 | 그 값 필드 | 그 레코드 |
|---|---|---|
| 정상 수, **0 이상** | 담는다(0도 담는다 — "0이 흘렀다"는 데이터다) | |
| 칸이 비었거나 줄에 없다 | 담지 않는다 | |
| 수로 바뀌지 않는다 / **음수** / `double`의 NaN·무한대 | 담지 않는다. 원래 문자열을 `raw.<칸>`으로 담는다 | `FLAG_PARSE_PARTIAL` |

음수를 실패로 보는 이유: `values`는 구간 양(바이트·패킷 수)이다. 음수 하나가 `sum`을 조용히 깎는다.

줄을 낼지:

| 경우 | 처리 |
|---|---|
| 그 줄의 `values` 칸이 **모두 비었다** | 내지 않는다(데이터가 없다). 번호를 받지 않는다 |
| 하나라도 값이 있거나 실패했다 | 낸다 |
| 낼 줄이 **하나도 없다**(N = 0) | **펼치지 않은 레코드 하나**를 낸다: 바탕 필드 + 원문, `expand_index = expand_count = 0`, `FLAG_PARSE_PARTIAL`. 원문을 잃지 않는다 |
| 바탕 필드 변환이 실패했다(예: `stat_zone`의 원천 칸이 깨짐) | 지금 규칙대로 그 필드를 비우고 `raw.<칸>`을 **머리에만** 담는다. 그 필드는 모든 레코드에서 빠졌으므로 **N개 레코드 모두** `FLAG_PARSE_PARTIAL` |
| 줄 전체 파싱 실패(파서가 거절) | 지금과 같다: `FLAG_PARSE_FAILED` 레코드 하나, 펼치지 않는다 |

### 3.4 합계 행 — `summary` (SC-Q10, **lead 잠정 (a), 사용자 확인 전**)

장비는 개별 존 행과 함께 **합계 행**(`bridgePort`·`physicalPort`의 `summary_type` = 1 "Total Zone·IPv4 Total·IPv6 Total")을 보낸다.
둘을 그냥 더하면 두 번 센다. 잠정 규칙:

- 합계 행도 **저장한다.** `metrics` 레코드는 모두 `summary`(bool)를 가진다 — 합계 행이면 `true`, 아니면 `false`(E8).
  장비에 합계 표시 칸이 없는 모듈은 `const false`(근거를 `reason`에 적는다).
  `summary_type`(정수) → `summary`(bool)는 `dict` 변환에 **bool 값 사전**이 필요하다. 지금 생성기·ingest의 사전은 문자열·정수 값만 다룬다 — A11(생성기·사전 `summary_flag`)과 D5(ingest)가 bool 값 사전을 더한다(`dict`의 뜻은 그대로, 값 타입만 늘어난다).
- **존별·개별 위젯은 `summary = false`만, 전체 합계 위젯은 `summary = true`만** 쓴다. 이 거르기는 위젯 정의(콘텐츠 `query`)의 필터에 적는다 — 엔진 분기가 아니다(ADR-0009).
- 합계 행을 펼친 레코드도 `stat_zone`을 가진다(장비가 주는 이름, 예: `TotalZone`). 존 고르개(화면)는 `summary = false`인 값만 목록으로 쓴다.
- `nif_total`(인터페이스 합계 여부)은 이 규칙에 넣지 않았다 — 원천 설명("0 bridge 전체")과 예시(`nif_total = 1`, `nif_name = bridgeall`)가 서로 어긋나 뜻이 **추정**이다. 장비 고유 필드로 남기고 어플라이언스 시험에서 확인한다.
- 사용자가 (b)·(c)를 고르면: (b)는 `summary = true` 행을 ingest가 버리는 규칙 한 줄, (c)는 `false` 행을 버리는 규칙 한 줄로 바뀐다. 필드는 그대로라 계약 변경이 작다.

---

## 4. Journal 계약

### 4.1 append

- 한 줄의 레코드 N개는 **append 고루틴 하나가 `expand_index` 순서대로 끊지 않고 이어서** 쓴다 — 줄마다 `AppendRaw`를 N번 연달아 부른다
  (lead 결정 2026-12-09, D5). 그 사이에 다른 줄의 레코드를 끼우지 않는다.
  한 번의 `AppendBatch`로 묶지 않는 이유: `AppendBatch(*Record)`는 레코드마다 proto 객체를 만들어 데이터 경로 할당 규칙(AGENTS.md §5.6)에 어긋나고,
  raw 바이트 배치 API는 아직 없다(C 후속 후보 `AppendRawBatch`).
- 그 writer에 append하는 것은 이 고루틴 하나뿐이라 묶음의 offset은 **언제나 연속**이다: `o, o+1, …, o+N-1`. 원문 줄 키(§4.2)가 이 성질에 기댄다.
- 블록 경계는 묶음 중간에 올 수 있다. writer에 묶음 개념을 더하지 않는다(세그먼트 형식 변경 없음).

**충돌·실패 때의 뜻(묶음은 원자적이지 않다).**

| 경우 | 남는 것 |
|---|---|
| 묶음 중간에 프로세스가 죽거나 `AppendRaw`가 실패 | 묶음의 **앞부분만** 남을 수 있다(부분 묶음). 머리(`expand_index` = 0)를 가장 먼저 쓰므로 무엇이든 남았다면 원문도 남았다 |
| 복구가 꼬리 블록을 버림(segment-format.md §6) | 같다 — 뒤쪽이 사라지고 앞쪽이 남는다 |
| 레코드 하나가 상한을 넘어 거절(`ErrRecordTooLarge`) | 그 레코드만 빠진다. 같은 묶음의 앞뒤 레코드는 남고 offset은 빈틈없이 이어진다(거절된 레코드는 offset을 받지 않는다) — 이때 `offset − expand_index`가 머리를 가리키지 않을 수 있으므로 소비자는 X1·X2대로 레코드를 독립적으로 다룬다 |

- 멱등성은 **레코드마다** `(stream, generation, offset)`이다(§4.2). 묶음 단위의 멱등 키나 "묶음 완성" 표시는 없다.
  소비자는 부분 묶음을 그대로 저장한다(X1) — 빠진 레코드를 기다리거나 묶음을 버리지 않는다.

### 4.2 식별자와 원문 연결

| 무엇 | 키 | 비고 |
|---|---|---|
| 레코드 하나(멱등 키) | **`(stream, generation, offset)`** — 지금과 같다 | C7 세대 ID(segment-format.md §8.1, store-writer.md §4.1). 펼친 레코드도 각자 offset을 가지므로 따로 키를 만들 필요가 없다 |
| 원문 줄 하나 | `(stream, generation, offset − expand_index)` = 머리 레코드의 멱등 키 | 같은 줄의 레코드는 모두 같은 값을 갖는다. 펼치지 않은 레코드는 `expand_index = 0`이라 자기 자신이다 |
| 줄 안의 자리 | `(원문 줄 키, expand_index)` | `(stream, generation, offset)`과 1:1로 바뀐다 |

- 세대가 들어가는 이유는 C7과 같다: Journal을 새로 만들면 offset이 0부터 다시 시작하므로, 세대 없이 `offset − expand_index`만으로는 다른 Journal의 줄과 섞인다.
- 원문이 필요한 소비자(검색 상세의 "원문 보기", 아카이브)는 `expand_index > 0`인 레코드의 원문을 **머리**에서 찾는다. 저장소는 이를 위해 레코드마다 `expand_index`를 보관한다(§6).
- 아카이브(단계 2)는 `expand_index > 0`인 레코드를 원문 없이 건너뛰어도 원문을 잃지 않는다 — 머리가 원문을 가진다.

### 4.3 부분 쓰기와 복구

- 묶음을 쓰는 도중의 실패(§4.1 표)와 복구의 꼬리 버림(segment-format.md §6) 모두 **앞쪽이 남고 뒤쪽이 사라진다** — 머리가 가장 앞이라, 묶음의 일부가 남으면 머리(원문)도 남는다.
- 예외: 블록이 통과한 뒤 레코드 CRC가 틀린 레코드 하나만 건너뛰는 경우(§6 끝 문단). 이때 머리가 빠질 수 있다 — 소비자는 원문 없이 그 레코드를 처리한다(원문 보기만 "원문 없음").
- ingest가 다시 보낼 때(역압 뒤 재시도) 이미 쓴 묶음 앞부분을 다시 쓰면 같은 줄이 두 번 들어간다 — 지금의 "최소 1회" 전달과 같은 성질이다(README, streams.md). 새 규칙을 더하지 않는다.

### 4.4 소비자 규칙

| # | 규칙 |
|---|---|
| X1 | 소비자는 **묶음의 레코드가 모두 있다고 가정하지 않는다.** 레코드를 하나씩 독립적으로 처리한다(저장·집계·전송) |
| X2 | `expand_count` 값으로 메모리를 미리 잡지 않는다(적대적·손상 값일 수 있다). `expand_index ≥ expand_count`이거나 `expand_count > 64`인 레코드는 형식 위반으로 경고하고, 두 값은 없는 것처럼(0) 처리한다 — 레코드 자체는 버리지 않는다 |
| X3 | 이 필드를 모르는 옛 소비자는 proto3 규칙대로 두 값을 무시한다. 펼친 레코드는 그대로 보통 레코드처럼 저장된다 — 원문이 머리에만 있다는 것만 모른다 |

### 4.5 격리 보관과의 관계

- [수신 설정 명세](../../docs/spec/ingest-config.md) §4.10의 **격리 보관**(처음 보는 로그 종류의 원문)은 매핑 **전** 단계다. 펼치기는 매핑 단계라서 격리와 겹치지 않는다.
  매핑할 수 없는 줄이 격리로 가는 규칙은 지금 그대로이고, 펼치기의 부분 실패(§3.3)는 **격리하지 않고** Journal에 `FLAG_PARSE_PARTIAL`로 쓴다.
- 격리분을 재처리하면(새 로그 유형을 붙인 뒤) 그 로그 유형의 매핑에 `expand`가 있으면 이 문서대로 펼친다.

---

## 5. 상한 (적대적 입력 방어)

| 상한 | 값 | 어디서 지키나 | 이유 |
|---|---|---|---|
| 줄 하나에서 나오는 레코드 수 | **64** (`rows` 수 상한) | 생성기 E7, ingest 매핑 컴파일(`mapcompile`의 사용자 등록 묶음 포함) | 레코드 수는 **콘텐츠가 정하고 줄 내용이 정하지 않는다**(낼 줄 ≤ `rows`). 그래서 공격자가 칸을 늘려도 증폭은 최대 64배로 묶인다. `bridgePort` 30, `Threshold-based_*_Status` 10, `stat_interface` 8이 가장 크다 |
| `dimensions`·`values` | 각 4개 | 생성기 E7, `mapcompile` | 레코드 하나의 크기를 묶는다 |
| 묶음의 원문 | 머리 하나에만 | ingest | 원문 N벌 복사를 막는다. 펼친 레코드 하나는 원문 없이 수십~수백 바이트다 |
| 레코드 하나 | `max_record_bytes`(1 MiB, segment-format.md §7) | writer | 지금과 같다 |
| `expand_count` 읽기 | 64 넘으면 형식 위반(X2) | 소비자 | 손상 값으로 큰 메모리를 잡지 않는다 |

- 수신 지표: 펼치기는 **줄 수와 레코드 수를 가른다.** ingest는 "받은 줄"(지금의 수신 EPS)과 "Journal에 쓴 레코드"를 따로 센다(D5가 ops 지표 이름을 제안한다 — `spec/openapi/ops-metrics.yaml` 변경은 그때 spec PR).
  역압·속도 상한은 **레코드 수**(Journal에 쓰는 양)로 잰다 — 카운터 모듈 줄을 많이 보내 Journal을 64배로 채우는 공격을 수신 측 상한이 막게 한다.

---

## 6. 저장·질의에 미치는 영향

| 대상 | 규칙 | 작업 |
|---|---|---|
| 저장소 행 | 펼친 레코드 하나 = 행 하나. 멱등 키 `(stream, generation, offset)`는 그대로(store-writer.md §4). **`expand_index`를 행과 함께 보관한다**(원문 찾기, §4.2). 펼친 레코드를 받는 테이블(`log_metrics`)에는 반드시, 그 밖의 테이블은 선택 | F11(ClickHouse), G(Lucene, 엔진 비교를 이어 가면) |
| 원문 칸 | `expand_index > 0` 행은 원문이 비어 있다. 저장소가 원문을 복사해 채우지 않는다 | F11 |
| `count` | `count`는 **레코드** 수다. 카운터 레코드는 "이벤트"가 아니므로 이벤트 건수 위젯(Dashboard D1~D5, `stats` 롤업)에 섞지 않는다 — `metrics`를 `stats` 롤업의 원천에 넣지 않고 `counter` 롤업을 따로 둔다 | F11 |
| 양 | `bytes`·`pkts`는 `sum`으로 모은다. `interval_ms`로 나누지 않는다 — bps는 `sum(bytes) × 8 ÷ 버킷 초`(spec/ir/README.md §3.2 3.27). 레코드는 구간 증가량이다(누적값이 아니다 — 어플라이언스에서 확인, 보안 콘텐츠 §5.3) | J(위젯) |
| 검색 화면 | 카운터 줄 하나가 검색 결과 30행으로 보인다. 화면은 `metrics` 카테고리를 기본 검색 범위에서 빼거나 묶어 보이는 것을 고른다 | J(후속, 이 계약 밖) |

## 7. 변경 기록

- **F11 (2026-12-09):** §4.1 문구를 구현(D5)에 맞췄다 — "한 번의 `AppendBatch`" → "append 고루틴 하나가 `AppendRaw`로 끊지 않고 잇는다"(lead 결정). 충돌 때 부분 묶음·레코드별 멱등을 적었다. 바이트·필드 변경 없음.
- **S7 (2026-12-09):** 처음 정했다. `record.proto`에 `expand_index`(12)·`expand_count`(13)를 더했다(새 필드 번호 추가 — README §1.2 허용). 세그먼트·`.idx`·`head`·offset 파일 바이트는 바뀌지 않는다.

## 8. 미결정

| # | 항목 | 결정 시점 |
|---|---|---|
| X-Q1 | SC-Q10 합계 행 규칙(§3.4)은 **lead 잠정 (a)**다. 사용자 확인 뒤 확정하거나 (b)·(c)로 바꾼다 | 사용자 |
| X-Q2 | `delta_time`의 단위. 원천 설명의 공식은 밀리초(`bytes/deltatime*1000*8`)이고 `physicalPort` 예시 `10008`도 밀리초로 맞지만 `bridgePort` 예시는 `10`이다. 필드는 `interval_ms`로 두고 단위는 어플라이언스에서 확인한다 | 어플라이언스 시험 |
| X-Q3 | `bridgePort`의 `tx`가 "통과"인지(보안 콘텐츠 §5.3 **추정**). `outcome = tx`는 칸 이름 그대로의 뜻("장비가 내보낸 양")만 가진다. 통과 = tx로 읽을지는 위젯(M-DD7)이 정한다 | 어플라이언스 시험 |
