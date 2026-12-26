# spec/journal — Journal 계약 v0

> 상태: **v0** (작업 F4). 구현은 C 흐름(`journal/go`, `journal/java`), 생산자는 D·E 흐름(`services/ingest/`).
> 기준 문서: docs/architecture.md §3.4, §4.3, §4.7 · ADR-0008(이름) · ADR-0009(장비 중립성)

Journal은 ingest와 소비자(store, archive, realtime, forward-\*)를 잇는 **로컬 버스**다.
이 디렉터리는 **흐름 사이에서 주고받는 바이트**를 정의한다. Go writer가 쓴 파일을 Java
reader가 읽으므로, 모든 값의 크기·순서·부호가 여기서 고정되어야 한다.

| 파일 | 정의하는 것 |
|---|---|
| [record.proto](record.proto) | 레코드 하나의 내용(헤더 + raw + 필드) |
| [segment-format.md](segment-format.md) | 세그먼트·블록·`.idx`·`head`·`written`·`generation`·소비자 offset 파일의 바이트 레이아웃, 복구 규칙 |
| [streams.md](streams.md) | 스트림 이름, 소비자 이름, 읽기 한도(`head`/`written`), 삭제 조건(필수·보류 소비자), 잃은 구간 |
| [expand.md](expand.md) | 원문 한 줄 → 레코드 여러 개(펼치기, S7): 매핑 `expand` 블록, 묶음 필드 `expand_index`·`expand_count`, 원문 연결, 부분 실패, 상한 |
| [buf.yaml](buf.yaml) | proto lint·build 설정 |

검증:

```bash
buf lint  spec/journal
buf build spec/journal -o /dev/null
```

---

## 1. 버전과 변경 규칙

### 1.1 세 가지 버전을 구분한다

| 버전 | 어디에 있나 | 지금 값 | 뜻 |
|---|---|---|---|
| **계약 버전** | 이 디렉터리 전체 | `v0` | 아직 안정되지 않았다. 단계 1(PoC) 동안 유효 |
| **proto 패키지 버전** | `record.proto`의 `package` | `data.journal.v1alpha1` | 계약 v0에 대응하는 proto 패키지 이름 |
| **파일 형식 버전** | 세그먼트·`.idx`·`head`·offset 파일 헤더의 `format_version` | `1` | 디스크 바이트 레이아웃의 버전 |

proto 패키지 접미어가 `v0`가 아닌 이유: buf의 `PACKAGE_VERSION_SUFFIX` 규칙은 `v0`를
올바른 버전 접미어로 보지 않는다. 대응은 아래와 같다.

| 계약 버전 | proto 패키지 |
|---|---|
| v0 (현재, 불안정) | `data.journal.v1alpha1` |
| v1 (안정화 후) | `data.journal.v1` |

### 1.2 같은 메이저 버전에서 허용하는 변경 (ADR-0008: 추가만)

- `record.proto`: **새 필드 번호 추가**, 새 `Flag` 비트 추가, 새 `oneof` 값 추가.
- 파일 형식: 예약 바이트에 새 값 넣기, 새 `compression` 값, 새 `segment_flags`·`block_flags` 비트.
- `streams.md`: 선택 소비자 추가, 경고·메트릭 추가.

### 1.3 금지하는 변경

- 필드 번호·타입·의미 변경, 필드 삭제, `Flag` 비트 재사용.
- 헤더 길이·필드 위치·CRC 알고리즘·magic 변경.
- 스트림 이름 변경·삭제, 필수 소비자 목록에서 제거, 삭제 조건을 느슨하게 하는 변경.

금지 변경이 필요하면 **구현을 멈추고** `spec/` 단독 PR로 먼저 제안한다(AGENTS.md §5.4,
docs/plan.md §6.2). proto는 새 메이저 패키지로, 파일 형식은 `format_version`을 올려서 바꾼다.
`format_version`이 모르는 값이면 reader는 **읽기를 거부**한다. 하위 호환을 추측하지 않는다.

---

## 2. 필드 값 타입

`Field.value`의 `oneof` 값은 **A1(스키마 레지스트리)의 표준 타입**에 1:1로 대응한다.
A1이 표준 타입을 확정하면 이 표가 양쪽을 잇는 유일한 기준이다.

| A1 표준 타입 | `Field` oneof | 표현 |
|---|---|---|
| `string` | `str` | UTF-8 문자열 |
| `int32` | `i64` | 부호 있는 정수. 별도 32비트 칸을 두지 않는다 |
| `int64` | `i64` | 부호 있는 정수 |
| `double` | `f64` | IEEE 754 배정도 |
| `bool` | `b` | |
| `ip` | `ip` | IPv4 4바이트 / IPv6 16바이트, 네트워크 바이트 순서. 다른 길이는 형식 위반 |
| `country` | `str` | ISO 3166-1 alpha-2 **대문자** 2글자 |
| `timestamp` | `ts_us` | epoch 기준 마이크로초(UTC) |
| `string[]` | `str_list` | |
| `int64[]` | `i64_list` | |

규칙:

- **값이 없는 필드는 `Field` 자체를 담지 않는다.** 빈 문자열이나 0으로 채우지 않는다.
  `spec/ir`의 `exists`가 이 구분을 그대로 쓴다.
- 같은 `field_id`를 한 레코드에 두 번 담지 않는다. 다중 값은 `str_list`·`i64_list`를 쓴다.
- `field_id`는 **A1의 할당 대장이 소유한다.** 한 번 부여한 번호는 재사용·변경하지 않는다(추가만).
  `0`은 "미지정"이므로 쓰지 않는다.
- `field_id`를 오름차순으로 담는 것을 권고한다(reader의 이진 탐색).

### 2.1 시간 단위

| 자리 | 단위 |
|---|---|
| Journal 레코드(`event_time_us`, `recv_time_us`, `ts_us`), 파일 헤더 | **epoch 마이크로초(UTC), `int64`** |
| 외부 API와 IR | **RFC 3339 UTC 문자열** (ADR-0008) |

변환은 server(`data-query`)가 한다. 데이터 경로에는 문자열 시간을 두지 않는다(AGENTS.md §5.6).

### 2.2 발생 시각을 알 수 없거나 믿을 수 없는 레코드 (S3, FX2)

`event_time_us`는 항상 채운다. 장비가 기록한 발생 시각을 얻지 못하거나, 얻었지만 수신 시각에서 너무 벗어나 믿을 수 없으면
ingest는 **`event_time_us = recv_time_us`** 로 채운다.

이유: `0`으로 두면 저장소의 1970년 파티션에 쌓이고, 보관 기간(TTL)에 즉시 걸려 사라진다. 장비 시계가 틀려 아주 옛날이나 먼
미래로 찍힌 시각도 같다 — 받자마자 TTL에 지워지거나, 엉뚱한 날짜 파티션이 많이 생기거나, 검색 기간에 걸리지 않는다.
수신 시각은 실제 발생 시각에 가장 가까운 값이고, 시간 범위 검색에도 걸린다.

이 경우를 가리키는 **새 플래그는 두지 않는다.** 기존 플래그로 구분한다.

| 경우 | 플래그 | 원래 시각 값 |
|---|---|---|
| 줄 전체 파싱 실패 | `FLAG_PARSE_FAILED` | `raw`에만 있다 |
| 시각 칸 변환 실패(형식 오류, 없는 날짜 등) | `FLAG_PARSE_PARTIAL` | `raw.<시각 칸>` 필드(문자열)로 보존한다(A1 `keep_raw`) |
| 시각이 수신 시각에서 너무 벗어남(장비 시계 오류). 수신 시각보다 `data.ingest.event_time.max_past`(기본 90일 = 트래픽 로그 보관 기간) 넘게 이전이거나 `data.ingest.event_time.max_future`(기본 1일) 넘게 이후 | `FLAG_PARSE_PARTIAL` | `raw.<시각 칸>` 필드(문자열)로 보존한다. 변환 실패와 달리 이 값은 시각으로 읽힌다 |

- 세 경우 모두 `event_time_us == recv_time_us`이지만, 그 등식만으로 판정하지 않는다
  (정상 레코드도 우연히 같을 수 있다). 판정은 위 플래그와 `raw.<시각 칸>` 유무로 한다.
- 소비자(store, forward-\* 등)는 이 레코드의 `event_time_us`를 장비 시각으로 표시·보정하지 않는다.
- `FLAG_PARSE_PARTIAL`은 시각 외의 칸 변환 실패에도 선다. 시각 실패만 가려내려면 `raw.<시각 칸>`이
  있는지 본다.
- 시계가 틀려 바꾼 줄 수는 ingest 지표 `event_time_out_of_range_total`로 센다(ops-metrics.yaml). 이 줄은
  `parse_partial_total`에도 센다. 펼친 줄(expand.md)은 머리와 행 모두 같은 `event_time_us`를 갖고 모두
  `FLAG_PARSE_PARTIAL`이 선다. `raw.<시각 칸>`은 머리에만 있다(바탕 필드 변환 실패와 같다, expand.md §3.3).
- 범위는 수신 시각 기준이다. 늦게 도착한 정상 로그(장비가 쌓아 뒀다 보낸 것)도 `max_past`보다 오래되면 바뀐다 — 그런 로그는
  어차피 보관 기간 밖이라 저장하자마자 지워진다.
- 이 규칙은 필드·값을 바꾸지 않는 의미 명확화다(§1.2). 이전에 `0`이 기록된 레코드는 그대로 둔다.

---

## 3. 누가 무엇을 쓰나

| 흐름 | 쓰는 쪽 |
|---|---|
| D, E (`services/ingest/`) | `JournalRecord`를 만들어 `received` 스트림에 append |
| C (`journal/go`, `journal/java`) | 세그먼트 writer·reader, `.idx`, `head`, 소비자 offset, 복구, `journal-cli` |
| F (`store-clickhouse`), G (`store-lucene`) | `store` 소비자. `spec/interfaces/store-writer.md` |
| 단계 2 (`services/realtime/`, `services/forwarder/`) | `realtime`, `forward-*` 소비자, `event` 스트림 |
| A (`schema/`) | `field_id` 할당 대장, `device_type`·`module_id` 코드값 사전, `schema_version` |

---

## 4. 펼친 레코드 (S7)

카운터 로그처럼 원문 한 줄을 여러 레코드로 펼치면 레코드마다 `expand_index`·`expand_count`(record.proto 12·13)가 선다.
멱등 키는 레코드마다 그대로 `(stream, generation, offset)`이고, 원문 줄은 `(stream, generation, offset − expand_index)`로 찾는다.
원문(`raw`)은 묶음 머리(`expand_index = 0`)에만 있다. 자세한 규칙은 [expand.md](expand.md).

## 5. 미결정

개별 미결정 항목은 [segment-format.md §11](segment-format.md), [streams.md §5](streams.md)에 있다.
