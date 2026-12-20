# schema — clips-schema

로그 스키마의 **단일 원천**이다. 장비별 지식은 전부 여기의 **선언형 콘텐츠**로 표현한다.
엔진 코드(ingest, journal, realtime, forwarder, data-\*)에는 장비별 분기를 두지 않는다 (ADR-0009).

작업 문서: [docs/plan/tasks/A1.md](../docs/plan/tasks/A1.md) · 계약: `registry.json`의 `contract: v0`

---

## 1. 디렉터리

| 경로 | 내용 | 손으로 고치는가 |
|---|---|---|
| `log-schema.json` | 장비별 로그 정의 **원본** (130개 모듈, 3,909개 칸. A8에서 TG 29개 모듈을 지웠다, §13) | 원칙적으로 아니다 (§3) |
| `registry.json` | 최상위 메타데이터. `schema_version`, PoC 모듈 39개 목록(A11에서 카운터·상태 10개, A18에서 22개를 더했다) | 예 |
| `types.json` | 표준 타입 집합 + 원천 타입 표기 → 표준 타입 매핑표 | 예 |
| `type-overrides.json` | 표기만으로 타입을 정할 수 없는 (모듈, 필드)의 개별 결정 | 예 |
| `model/common-fields.json` | 1계층: 공통 필드 32개 (23~29가 OCSF 분류 필드(A6), 30~32가 `src_mac`·`dst_mac`·`threat_intel_type`(A18)) | 예 |
| `model/categories.json` | 2계층: 카테고리와 카테고리 필드 | 예 |
| `model/aliases.json` | 손으로 쓴 별칭 65개(A11에서 `total_*` 4개를 뺐다 — `rejected_aliases`) (`sip` → `src_ip` 등). OCSF 경로 자동 별칭 41개는 생성기가 더한다(§12) | 예 |
| `model/ocsf-names.json` | 평탄화 이름 규칙: 객체 약어 표, 기존 이름 예외, 자동 별칭 제외 (A6, §12) | 예 |
| `model/transforms.json` | 변환 종류 정의 (copy, time, dict, ip, …) | 예 |
| `model/mappings/<모듈>.json` | 모듈별 칸 → 공통·카테고리 필드 매핑 | 예 |
| `model/field-ids.json` | **field_id 할당 대장** | **아니다 — 생성물** |
| `model/field-index.json` | 질의에 쓸 수 있는 이름 색인 648개 | **아니다 — 생성물** |
| `parsers/<파서>.json` | 파서 정의 3개 (선택 키, 구분자, 칸 순서, 상한) | 예 |
| `parsers/parse-rules.json` | 파서 공통 규칙 (상한 기본값, 제어문자, 거절 이유) | 예 |
| `dictionaries/*.json` | 코드값 사전 10개(A11: `summary.json` — 값이 bool인 첫 사전, `stat-direction.json`, `stat-ip-version.json`) + `action-ocsf.json`(action → OCSF `action_id`·`disposition_id` 대응표 초안, A6) | 예 (`module-id.json`은 생성물) |
| `ocsf/1.10.0/` | OCSF 1.10.0 사전 스냅샷(`snapshot.json`) + 원본 `LICENSE`·`NOTICE`(Apache-2.0) (A6, §12) | **아니다 — `ocsfSnapshot` 도구로 만든 입력** |
| `ocsf/extension/` | 자체 OCSF 확장(이름 임시, uid 내부 전용) — OCSF 확장 형식 (A6, §12) | 예 |
| `dictionaries/display.json` | 표시용 사전 목록 — API로 내줄 사전과 원천 모양 (A3, §10) | 예 |
| `presets/search-presets.json` | 검색 프리셋 — 범위별 기본 컬럼·자주 쓰는 필드·히스토그램 분할 (A3, §10) | 예 |
| `gen/json/dictionaries.json` | 표시용 사전을 spec `Dictionary` 모양으로 편 것 | **아니다 — 생성물** |
| `gen/json/search-presets.json` | 검색 프리셋의 범위 키를 코드값으로 바꾼 것 | **아니다 — 생성물** |
| `content/` | 보안 콘텐츠 팩 — 상수·위젯·화면 (A13, [spec/content](../spec/content/README.md), [content/README.md](content/README.md)) | 예 |
| `gen/json/content-pack.json` | 콘텐츠 팩 묶음(원천 그대로 + `pack_version`) — 콘텐츠 API(H14)가 읽는다 | **아니다 — 생성물** |
| `golden/<모듈>/` | 골든 테스트 입력·기대값 (39개 모듈. 펼치기 모듈 18개는 `expanded.json`만, §14) | **아니다 — 생성물** (§6) |
| `generator/` | 코드 생성기 (Java) | 예 |
| `gen/go/` | **생성된 Go 코드** | **아니다 — 생성물** |
| `gen/java/` | **생성된 Java 코드** — Gradle 모듈 `:schema:model` (외부 의존성 0) | **아니다 — 생성물** (`build.gradle.kts`·`spotbugs-exclude.xml`·`src/test`만 손으로 고친다) |

`schema/ddl`(ClickHouse DDL)은 **F 흐름**이 만든다(생성기는 `services/server/data-store-clickhouse`). A1 범위 밖이다. 장비 유형 일 단위 요약(A8)도 거기 있다(§13).

---

## 2. 생성 방법

```bash
./gradlew :schema:generator:generate   # 콘텐츠 → 생성물 20개를 다시 쓴다
./gradlew :schema:generator:test       # 67개 테스트. 생성물이 콘텐츠와 맞는지, 프리셋·사전이 spec 모양인지, 매핑 표만으로 골든이 재현되는지도 본다
./gradlew :schema:model:build          # 생성 Java 컴파일 + 리소스 검사. 생성물이 깨지면 여기서 실패한다
```

생성기는 **파일에 바로 쓰지 않고** '경로 → 내용' 지도를 먼저 만든다. 그래서
`GeneratedArtifactsUpToDateTest`가 같은 지도를 커밋된 파일과 **바이트 단위로** 비교할 수 있다.
콘텐츠를 고치고 `generate`를 돌리지 않으면 CI가 그 자리에서 깨진다.

### 생성물을 커밋하는 이유

커밋한다. 빌드 시 생성하지 않는다.

1. **다른 흐름이 Java 없이 쓴다.** `services/ingest/go`, `journal/go`, `tools`는 Go 모듈이다. 생성물을
   커밋하지 않으면 Go 개발자가 JDK와 Gradle을 깔고 생성기를 돌려야 import가 된다.
2. **리뷰할 수 있다.** `field_id`가 밀렸는지, 사전 값이 바뀌었는지는 diff로 봐야 보인다.
   콘텐츠 한 줄이 생성물 수백 줄을 바꾸는 일이 실제로 있다.
3. **결정성을 검사할 수 있다.** 커밋된 파일이 있어야 "다시 만든 것과 같은가"를 물을 수 있다.

값은 최신성 검사로 치른다 — 생성물과 콘텐츠가 어긋나면 테스트가 실패한다.

### 결정성

같은 콘텐츠로 두 번 돌리면 **바이트 단위로 같은 결과**가 나온다. 지키는 방법:

- 반복 순서가 생성물 순서를 정하는 `Map`에는 `Map.copyOf`를 **쓰지 않는다.** java의 불변 Map은
  반복 순서를 보장하지 않고 JVM 실행마다 섞는다. 순서를 지키는 불변 Map으로 감싼다.
- 줄바꿈은 `\n`으로 고정한다(`%n` 금지 — 플랫폼마다 달라진다).
- `field_id`는 **콘텐츠 선언 순서**로 부여하고 대장에 적어 둔다.

---

## 3. 타입 표준화

원천의 타입 표기는 13가지로 섞여 있다. 표준 타입은 10가지다.

| 원천 표기 | 건수 | 표준 타입 |
|---|---|---|
| `string` | 1,567 | `string` |
| `숫자` | 841 | `int64` |
| `long` | 693 | `int64` |
| `문자열` | 535 | `string` |
| `ip` | 67 | `ip` |
| `country` | 57 | `country` |
| `ip 타입` | 77 | `ip` |
| `double` | 39 | `double` |
| `datetime` | 22 | `timestamp` |
| `int` | 6 | `int32` |
| `number[]` | 2 | `int64[]` |
| `object[]` | 1 | `string[]` |
| `유형` | 2 | **매핑 불가 — 개별 결정 필수** |

표준 타입 10가지: `string`, `int32`, `int64`, `double`, `bool`, `ip`, `country`, `timestamp`,
`string[]`, `int64[]`. 각 타입의 Journal `Field` oneof 대응은 `types.json`의 `journal_oneof`에 있다.

**매핑할 수 없는 표기는 빌드를 실패시킨다.** 조용히 `string`으로 떨어뜨리지 않는다.
`유형` 표기 2건은 `type-overrides.json`에 근거와 함께 개별 결정을 적었고, 적지 않은 모듈에서
같은 표기를 만나면 정규화가 예외를 던진다.

원천을 직접 고치는 대신 **정규화 단계**를 거친다. 원천 수정은 범위를 좁혀 별도 커밋으로 한다
(v0에서 한 번: `dpxIps.real_sip`의 example `0.0.0.ㅣ0` → `0.0.0.0`, 점 대신 한글 낱자 ㅣ가 든 오타).

### 원천에는 문서용 주소와 일반 이름만 둔다 (A2)

원천은 장비 문서에서 온 것이라 공인 IP, 실제 도메인, 실명 메일 주소가 섞여 있었다. 골든 샘플과 loggen이
example로 로그를 만들고 description·detail도 저장소에 남으므로, **모든 문자열 값**에서 걷어냈다
(1차 example 153개: IPv4 120곳·도메인 39곳 / 2차 전체 문자열: 메일 17곳·IPv4 11곳·도메인 2곳·호스트 이름 2곳·오타 1곳).

| 종류 | 허용 | 바꾸는 규칙 |
|---|---|---|
| IPv4 | RFC 5737(`192.0.2.0/24`, `198.51.100.0/24`, `203.0.113.0/24`), 사설(`10/8`, `172.16/12`, `192.168/16`), `0.0.0.0` | 같은 원래 값은 파일 전체에서 같은 새 값으로 — 칸끼리의 관계를 지킨다 |
| IPv6 | RFC 3849(`2001:db8::/32`), 루프백·링크 로컬·ULA | (원천에 없음) |
| 도메인 | RFC 2606(`example.com`·`.net`·`.org`와 하위 이름) | 등록 도메인만 바꾸고 하위 라벨은 둔다. URL 안의 호스트도 같다 |
| 메일 주소 | 도메인은 위와 같고, 로컬 부분은 `user<숫자>`·`admin`·`sender`·`receiver` | 실명처럼 보이는 로컬 부분은 `user<숫자>`로. 같은 이름은 같은 새 이름으로 |

`version`이 이름에 든 칸(`1.0.0.15(Build 15)` 등)은 주소가 아니라서 IP 검사를 하지 않는다.
`SourceAddressTest`가 원천의 모든 문자열을 검사한다. 원천을 더하거나 고칠 때 이 규칙을 따른다.
메일이 아닌 곳의 이름(사용자 ID, 호스트 이름)이 실명인지는 기계가 판별하지 않는다 — 리뷰에서 본다.

### `searchIndex`가 빈 칸 414개

원천의 `searchIndex`는 옛 검색 화면의 질의 키다. 전체 3,909개 칸 중 **414개가 비어 있다**(A8 전에는 4,803개 중 585개).

**빈 `searchIndex`를 "검색 대상이 아니다"로 읽지 않는다.** 이름은 `fieldName`에서 가져온다.

- 이름 우선순위: `searchIndex`가 있으면 그것을, 비어 있으면 `fieldName`을 쓴다.
- 빈 칸도 **`field_id`를 받고** 장비 고유 필드로 저장·질의할 수 있다.
- 한 모듈에 같은 이름이 둘 이상이면 `section`을 붙여 가른다(`header`/`data`).
- 이 수가 바뀌면 `TypeNormalizationTest`가 실패한다 — 이 문서도 함께 고쳐야 한다는 뜻이다.

---

## 4. 공통 모델 3계층

`docs/architecture.md` §4.2를 따른다.

| 계층 | 수 | `field_id` 블록 | 이름 |
|---|---|---|---|
| 1. 공통 필드 | 32 | 1 ~ 999 | 고정 이름 (`src_ip`, `dst_port`, …) |
| 2. 카테고리 필드 | traffic 21, threat 25, ddos 8, auth_vpn 7, file_malware 6, system 4, metrics 24 | 1000 ~ 99999 (카테고리마다 블록) | 고정 이름 |
| 3. 장비 고유 필드 | 1,038 | 100000 + 모듈마다 1000칸 | **원래 칸 이름 유지** (겹치면 `dev.<이름>`, 아래) |

- 공통 필드는 `docs/architecture.md` §4.2의 21개 + `session_id`(미결정 I4의 결정) = 22개, 여기에 A6의 OCSF 분류 필드 7개(`class_uid`, `category_uid`, `activity_id`, `type_uid`, `status_id`, `action_id`, `disposition_id`, field_id 23~29)를 끝에 더해 29개. A18에서 `src_mac`·`dst_mac`·`threat_intel_type`(30~32)을 끝에 더해 32개.
- `journal: header:<칸>`인 공통 필드는 `JournalRecord` **헤더에 있고 `Field`로 중복 저장하지 않는다.**
  `event_time`, `recv_time`, `tenant_id`, `site_id`, `device_id`, `device_type`, `module_id` 7개다.
- OCSF 경로와 평탄화 컬럼명의 대응은 각 필드의 `ocsf_path`에 적혀 있다
  (`src_ip` ↔ `src_endpoint.ip`). OCSF에 대응이 없으면 `unmapped.<이름>`으로 둔다.
- 변환에 실패하거나 사전에 없는 코드를 만나면 **값을 버리지 않는다.** 원래 값을
  `raw.<칸 이름>`(`device_raw` 계층)으로 보존하고 `FLAG_PARSE_PARTIAL`을 세운다.

### 겹치는 장비 칸 이름 — `dev.<원래 이름>` (A5)

장비 고유 칸의 원래 이름이 **공통 필드, 어느 카테고리의 필드, JournalRecord 최상위 필드**
(`event_time_us`, `recv_time_us`, `schema_version`, `flags`, `raw`, `fields`. 나머지 헤더는 공통 필드와 이름이 같다)와
같으면, 저장·질의 이름(**질의 이름**)을 `dev.<원래 이름>`으로 바꾼다. 겹치지 않으면 원래 이름 그대로다.

- **왜 필요한가.** 같은 이름이면 한 레코드에 두 번 나와 Lucene이 레코드를 거절하고(AIPS `device_id`),
  ClickHouse는 이름 질의가 컬럼으로 풀려 장비 값을 이름으로 찾을 수 없다(traffic `tx_bytes` 등).
- **카테고리를 가리지 않는다.** field-index는 이름 공간이 하나라 traffic 모듈의 `direction`(threat 필드 이름)도
  예전에는 카테고리 항목에 섞였다. 그래서 모든 카테고리의 필드 이름을 예약한다.
- **원래 이름은 남는다.** 파싱 키(LEEF `key=`)와 표시에 쓰므로 생성 표의 `Name`/`name()`은 그대로이고,
  질의 이름은 `QueryName`/`queryName()`에, field-index에는 `source_name`으로 원래 이름을 적는다.
  보존 필드 `raw.<원래 이름>`은 접두어가 이미 갈라 주므로 바꾸지 않는다.
- **field_id는 바뀌지 않는다.** 대장 키는 원래 이름(`<모듈>.<원래 이름>`)이다.
- 별칭은 예약하지 않는다 — 별칭과 겹치는 장비 칸은 전처럼 빌드를 실패시킨다(별칭 쪽을 고친다).
- `dev.<이름>`이 같은 모듈의 다른 칸 이름과 겹치거나, 남은 장비 이름이 공통·카테고리 이름과 겹치면 생성기가
  실패한다. `ShadowedNamesTest`가 규칙, 커밋된 field-index, `record.proto`의 필드 목록을 함께 본다.

**고른 이유.** 대안은 (1) 모든 장비 칸에 접두어 — 일관되지만 이미 쓰이는 230여 개 이름을 다 바꾼다,
(2) 모듈·장비 이름을 붙인다(`aips_device_id`) — 이름이 모듈마다 갈라지고 장비 중립(ADR-0009)에 어긋난다,
(3) 뒤에 붙인다(`device_id_dev`) — 원래 이름에 `_dev`로 끝나는 것이 생기면 겹친다.
`dev.`는 이미 쓰는 `raw.` 접두어와 모양이 같고, IR `FieldName`이 점을 허용하며, 원천 이름에는 점이
`section.` 꼴로만 나와(`header`/`data`) 겹칠 일이 없다.

### `field_id` 규칙

**한 번 부여한 번호는 재사용·변경하지 않는다. 추가는 항상 끝에.**

- 대장은 `model/field-ids.json`(생성물, 3,734개). 콘텐츠에서 사라진 키는 `retired`로 남겨
  번호를 묶어 둔다.
- 콘텐츠 선언 순서가 번호 순서다. **중간에 끼워 넣으면 뒤의 번호가 전부 밀린다** —
  `FieldIdLedgerTest`가 커밋된 대장과 비교해서 그 자리에서 실패시킨다.
- 같은 번호로 타입을 바꾸려 하면 실패한다.
- `0`은 '미지정'이라 쓰지 않는다 (`spec/journal/record.proto`).

---

## 5. 파서 정의

선언형 정의만 쓴다. 코드로 장비를 분기하지 않는다.

| 파서 | 장비 | 포맷 |
|---|---|---|
| `xtg-syslog-csv-v1` | NGFW (제품 XTG) | Syslog(RFC 5424) 헤더 + 백틱 CSV |
| `dpx-csv-v3` | DDOS (제품 DPX) | 백틱 CSV |
| `aips-leef2-v1` | IPS (제품 AIPS) | LEEF 2.0, Tab 구분 `key=value` |
| `mds-csv-v3` | ATP (제품 MDS) | 백틱 CSV(탐지 1001) — 형식 묶음 `mds`의 기본 |
| `mds-leef2-v1` | ATP (제품 MDS) | LEEF 2.0(VM 콜백) — 형식 묶음 `mds`, 앞 512바이트 안에 `LEEF:` |

**형식 묶음 `select.shape`** (S16·D6, [ingest-config.md §4.3.1](../docs/spec/ingest-config.md)): 한 장비가 형식 여럿을 보내면 같은 장비 유형의 정의들을
`group`으로 묶는다. ingest는 장비의 로그 유형이 가리키는 정의가 묶음이면, 원문 줄 머리를 `order` 순으로 `when`(`starts_with` 1~32바이트 ·
`contains` + `within` ≤ 1024, 모두 AND)과 비교해 첫 맞는 정의를, 없으면 `when` 없는 기본 정의를 고른다. 기본도 없으면 거절 `shape_unmatched`.
생성기(`ParserDef.readShape`·`checkShapeGroups`)와 ingest `mapcompile`이 같은 규칙(묶음 2~8개, 같은 `device_types`, `order` 유일, 기본 ≤ 1)으로 거절한다.

파서 id에는 제품 포맷 이름이 남아 있다 — 포맷은 제품이 정하는 장비 지식이라 콘텐츠 안에서는 괜찮다(ADR-0009). `tg-csv-v3`는 A8에서 지웠다.

### 봉투와 본문 (A10)

정의는 **봉투**(`framing`)와 **본문**(`body`) 두 층이고 아무렇게나 조합된다(사용자 결정 2026-12-06: 표준 형식을 모두 받는다).
설계와 근거는 [A10](../docs/plan/tasks/A10.md).

| `framing.kind` | 뜻 |
|---|---|
| `none` | 줄 전체가 본문 |
| `syslog_rfc5424` | RFC 5424 헤더(STRUCTURED-DATA 이스케이프, MSG 앞 BOM 포함)를 읽고 MSG가 본문 |
| `syslog_rfc3164` | BSD syslog: PRI, 시각(`Mmm dd hh:mm:ss`·공백 채움·연도·소수 초·RFC 3339), HOSTNAME, `TAG[PID]:` 뒤가 본문 |
| `syslog` | 자동: `<PRI>` 뒤가 `숫자 SP`면 5424, 아니면 3164 |

`framing.required`가 false면 봉투가 없거나 깨진 줄도 줄 전체를 본문으로 받는다.

| `body.kind` | 본문 | 칸 이름 | 키 |
|---|---|---|---|
| `delimited` | 구분자 1바이트. `quote: "\""`면 RFC 4180 따옴표 | 칸 **번호**(원천 fields 순서) | `delimiter`, `quote` |
| `leef` | LEEF 1.0(헤더 5칸)·2.0(6번째 칸이 속성 구분자: 글자 1개 또는 `x09`·`0x09`) | 헤더는 `header_columns`, 속성은 키 | `header_delimiter`, `header_columns`, `pair_delimiter(_source)`, `kv_separator` |
| `cef` | `CEF:` 헤더 7칸(`\|`·`\\`) + 확장 `key=value`(`\=`·`\\`·`\n`·`\r`, 값은 다음 ` key=`에서 끝난다) | 헤더는 `header_columns`(7개), 확장은 키 | `header_delimiter`, `header_columns` |
| `kv` | `key=value` 나열. 맨값 또는 `"…"`·`'…'`(백슬래시 이스케이프) | 키(앞뒤 공백 제거) | `pair_delimiter`(기본 공백), `kv_separator`(기본 `=`), `quote`(기본 `"'`, `none`), `escape` |
| `json` | 한 줄에 객체 하나. 중첩은 점 경로, 배열은 `a.0.b` 또는 건너뜀, `null`은 값 없음 | 점 경로 | `arrays`(`index`·`skip`), `max_depth`(기본 8, 상한 32) |

봉투가 읽은 값도 이름 있는 칸이다: `syslog.pri`, `syslog.facility`, `syslog.severity`, `syslog.version`, `syslog.timestamp`,
`syslog.hostname`, `syslog.app_name`, `syslog.procid`, `syslog.msgid`, RFC 5424 구조화 데이터는 `syslog.sd.<SD-ID>.<PARAM>`.
모듈 칸 이름이 이 이름이면 매핑이 본문 칸처럼 쓴다. 이 목록은 생성물 `EnvelopeFields`(Go)·`Parsers.ENVELOPE_FIELDS`(Java)이고
순서가 스캐너의 정적 번호다.

**로그 종류 고르기** — `module_id_source` 하나로 적는다(선택 키 (장비 종류, 포맷 버전, module_id), docs/architecture.md §4.1).

| 값 | 뜻 | 쓰는 본문 |
|---|---|---|
| `column:N` | N번 칸 | delimited (`min_fields` 안이어야 한다) |
| `header:<이름>` | 정적 이름 칸: 봉투(`syslog.app_name` 등) 또는 `header_columns` | 전부 |
| `key:<이름>` | 본문 키(kv 키, CEF 확장 키, LEEF 속성, JSON 경로) | delimited 빼고 |
| `const:<logId>` | 정의가 다루는 로그 종류가 하나뿐 | 전부 |

**공통 키**: `min_fields`(delimited 칸, leef·cef 헤더 칸, kv·json 쌍), `duplicate_key`(`last` 기본·`first`·`reject` — 같은 모듈 칸에
값이 두 번 올 때. 모듈 칸에 대응하는 이름만 본다). 생성기(`ParserDef`)가 형식과 맞지 않는 조합을 빌드 때 거절한다(`ParserDefTest`).

매핑 표(`Mapping.From`)는 칸 **번호**만 쓴다. 형식이 늘어도 매핑 형식·변환은 그대로이고, 칸 이름 → 칸 번호가 형식 차이를 흡수한다.

### 정규식을 쓰지 않는다

정의 형식 자체가 **byte 단위로만** 구현되게 설계했다 (AGENTS.md §5.6). 구분자는 1바이트이고, 따옴표·이스케이프·JSON은 앞으로만
가는 상태 기계다. 이스케이프가 없는 값은 줄을 그대로 가리키고, 푼 값만 파서가 재사용하는 작업 버퍼에 쓴다 — 이벤트마다 할당이 없다
(Go `AllocsPerRun`, Java 스레드 할당 바이트로 시험한다).

칸 순서는 정의에 다시 적지 않고 `column_source: log_schema_field_order`로 **원천에서 가져온다** —
같은 목록을 두 곳에 적으면 반드시 어긋난다.

### 입력은 적대적이다

파서가 신뢰 경계다 (docs/coding-rules.md §3.1). 정의마다 상한을 둔다:
`max_line_bytes` 65536, `max_fields` 512(이름 칸은 쌍·잎·SD 파라미터를 합친 수), `max_field_bytes` 8192. 동적 이름(키·JSON 경로)은
256바이트, JSON 깊이는 `max_depth`. 상한을 넘거나 칸이 모자라면 **그 한 건만 거절하고 센다.** 거절 이유는
`parsers/parse-rules.json`의 `reject_reasons`에 있다(`too_few_fields`, `unknown_module`, A10에서 `syntax_invalid`·`nesting_too_deep`·
`duplicate_key`를 끝에 더했다 — 번호는 배열 순서라 기존 이유의 번호는 그대로다).

---

## 6. 골든 테스트

### 형식 골든 — `golden/formats/` (A10)

모듈과 무관하게 **형식이 가른 칸**만 본다. `specs.txt`(형식 정의, 파서 정의와 같은 키), `input.txt`(사례: RFC 3164·5424 본문 예,
CEF·LEEF 문서 모양을 본뜬 줄(벤더 `Clips`), 생성한 kv·JSON, 적대적 사례), `expected.txt`(기대 결과), `parity.txt`(사례를 같은
의사난수로 변형한 3천여 줄의 결과 해시). ingest Go(`internal/parse/scan`)와 Java(`parse.scan`)가 **같은 파일과 바이트 단위로**
같아야 한다 — 두 구현이 같은 결과를 낸다는 증명이다.

```bash
# 기대값을 다시 만든다(Go가 쓴다). 사람이 diff를 읽고 커밋한 뒤 Java 테스트로 대조한다.
go test ./services/ingest/go/internal/parse/scan/ -run TestFormatGolden -update
./gradlew :services:ingest:java:test --tests '*FormatGoldenTest*'
```

### 모듈 골든

PoC 39개 모듈 전부를 덮는다. `golden/<모듈>/input.txt`(샘플 원문)와
`expected.json`(파싱 결과 + 공통 모델 매핑 결과)을 비교한다.

샘플은 **원천 `log-schema.json`의 `example` 값에서 만든다.** 실제 고객 로그를 넣지 않는다
(AGENTS.md §6, docs/coding-rules.md §3.5). 그래서 `input.txt`도 생성물이다 —
example이 바뀌면 다시 만들어야 한다.

```bash
# 기대값을 다시 만든다. 사람이 diff를 읽고 커밋한다.
./gradlew :schema:generator:test -Dclips.writeGolden=true
./gradlew :schema:generator:test        # 다시 돌려서 통과를 확인한다
```

`-Dclips.writeGolden=true`는 파일을 쓴 뒤 **일부러 실패한다.** 자동으로 덮어쓰게 두면
골든 테스트의 뜻이 없어진다.

---

## 7. 다른 흐름이 쓰는 방법

### Go (D·E ingest, C journal, B·I tools)

```go
import "github.com/life-coding/clips/schema/gen/go/generated/schemagen"

schemagen.SchemaVersion            // JournalRecord.schema_version에 담는다
schemagen.Parsers                  // []Parser — 구분자, 프레이밍, 상한
schemagen.ModuleColumns[moduleID]  // []Column — 그 모듈의 칸 순서와 field_id
schemagen.Modules                  // []Module, 찾기는 ModuleByID(id)
schemagen.ModelFields              // []FieldMeta, 찾기는 FieldMetaByID(id)
schemagen.FieldIDByName(name)      // 질의 이름 → field_id
schemagen.StringDicts["aips_block"] // 라벨 키 사전 (IntDicts는 숫자 키)
schemagen.CommonModel              // 공통 모델 구조체 (가변 — 재사용한다)
```

생성 코드에는 **데이터 표와 조회 함수만** 있다. 파싱 실행 코드는 없다 — D·E가 이 표를 보고
구현한다. 외부 의존성이 없고 panic하지 않는다.

`CommonModel`은 **일부러 public 가변 필드**다. 데이터 경로에서 이벤트마다 객체를 만들지 않도록
한 개를 재사용하면서 덮어쓴다 (AGENTS.md §5.6). 포인터·맵을 쓰지 않고 "값이 담겼는가"는
`Present` 비트마스크로 나타낸다 — `m.Has(schemagen.BitSrcIP)`로 묻고, 레코드마다 `m.Reset()`을
부른 뒤 재사용한다. 시각은 epoch 마이크로초(UTC)다.

> **열려 있는 문제:** `schema/gen/go`는 아직 루트 `go.work`에 없다. `go.work`와 CI의 Go 경로
> 목록은 흐름 A의 담당 디렉터리 밖이라 손대지 않았다. 그래서 지금은
> `GOWORK=off go build -C schema/gen/go ./...`로만 빌드된다.
> **D·E가 import하려면 `go.work`의 `use`에 `./schema/gen/go`를, `.github/workflows/ci.yml`의
> Go 경로 세 줄(build·test·vet)과 golangci-lint 줄에 `./schema/gen/go/...`를 넣어야 한다.**
> 한 줄짜리 변경이지만 공유 파일이라 lead 또는 F 흐름이 해야 한다.

### Java (F data-\*, H data-query·app-visibility-search, E ingest/java)

```kotlin
// build.gradle.kts
dependencies {
    implementation(project(":schema:model"))
}
```

```java
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import dev.clipsplatform.data.schema.Dicts;
import dev.clipsplatform.data.schema.CommonModel;
```

`:schema:model`(디렉터리 `schema/gen/java`)은 **생성 Java만 담고 외부 의존성이 0**이다. 데이터 경로에
들어가는 코드라 생성기 의존성(Jackson)을 끌고 가지 않도록 `schema:generator`에서 분리했다(A2).
`schema:generator`에 의존하지 않는다. 생성 코드가 깨지면 `:schema:model` 컴파일이 실패한다.

#### 클래스패스 리소스 (`field-index.json` 등)

`:schema:model` jar에는 콘텐츠 JSON 6개가 **클래스패스 리소스**로 들어 있다. 경로 상수는
`SchemaResources` 한 곳에 있다(생성물. 목록의 출처는 생성기의 `JavaEmitter.CLASSPATH_RESOURCES`).

| 상수 | 클래스패스 경로 | 원본 |
|---|---|---|
| `SchemaResources.FIELD_INDEX` | `schema/model/field-index.json` | `schema/model/field-index.json` |
| `SchemaResources.MODULE_ID` | `schema/dictionaries/module-id.json` | `schema/dictionaries/module-id.json` |
| `SchemaResources.DEVICE_TYPE` | `schema/dictionaries/device-type.json` | `schema/dictionaries/device-type.json` |
| `SchemaResources.DISPLAY_DICTIONARIES` | `schema/gen/json/dictionaries.json` | 같은 경로 (생성물, A3) |
| `SchemaResources.SEARCH_PRESETS` | `schema/gen/json/search-presets.json` | 같은 경로 (생성물, A3) |
| `SchemaResources.CONTENT_PACK` | `schema/gen/json/content-pack.json` | 같은 경로 (생성물, A13) |

```java
try (InputStream in = SchemaResources.open(SchemaResources.FIELD_INDEX)) {
    // JSON 파싱은 쓰는 쪽 몫이다 — :schema:model은 외부 의존성이 0이다.
}
```

- 빌드(`processResources`)가 **원본 경로에서** 가져와 넣는다. 모듈 안에 복사본을 두지 않는다.
- `open`은 상수가 아닌 경로를 거절한다. 임의 경로를 읽는 통로로 쓰지 않는다.
- `SchemaResourcesTest`가 상수 전부가 클래스패스에 있고 원본과 바이트 단위로 같은지 본다.
  리소스를 더하려면 `JavaEmitter.CLASSPATH_RESOURCES`와 `schema/gen/java/build.gradle.kts`를 함께 고친다.

### F (ClickHouse DDL)

`schema/ddl`을 F가 추가한다. 입력으로 쓸 것:

- `model/common-fields.json`, `model/categories.json` — 평탄화 컬럼 이름과 타입
- `model/field-ids.json` — 컬럼 ↔ `field_id` 대응
- `types.json`의 `journal_oneof` — 저장 타입 결정의 근거
- `dictionaries/*.json` — ClickHouse Dictionary로 올릴 코드값 표 (`proto.json`의 `names`가
  번호 → 라벨 방향이다)

### H (질의) · J (web)

- `model/field-index.json`이 **질의에 쓸 수 있는 이름 전체**(648개, A18 기준)다. `kind`로 가른다:
  `common` 32, `category` 95, `alias` 111(손으로 쓴 별칭 + OCSF 경로 자동 별칭, §12), `device` 410.
  (`device`는 **이름** 수다. 모듈마다 세면 더 많고 같은 이름이 여러 모듈에 나온다.)
  IR 규칙 4.6("이 이름이 존재하는가")과 4.3("리터럴 타입이 맞는가")의 근거다.
- 이름 해석 순서: **공통·카테고리 필드 > 별칭 > 장비 고유 필드.**
- `types`가 둘 이상이면 모듈마다 타입이 달라서, 질의 검증은 **그중 하나와 맞으면 통과**시켜야 한다.
- 별칭이 장비 고유 필드 이름과 겹치면 생성기가 **빌드를 실패시킨다** — 그 이름으로 검색한
  사용자가 엉뚱한 결과를 받기 때문이다.
- A3에서 키 두 개를 **더했다**(기존 키는 그대로). `description`: 화면 툴팁용 설명 — 공통·카테고리 필드는
  모델의 `description`, 장비 고유 필드는 원천의 `displayName — description`(모듈마다 다르면 `registry.json`의
  모듈 순서로 처음 비지 않은 값). `label_dictionary`: 코드값 → 라벨 사전 이름(`device_type`, `module_id`,
  `severity`, `proto`). 둘 다 없으면 키를 두지 않는다. 별칭에는 두지 않는다 — 원 필드의 것을 쓴다.
- A5에서 키 셋을 **더했다**(기존 키는 그대로). `collation`(모든 항목): eq·in의 문자열 비교 규칙 `ci`|`cs`|`n/a`
  (§8 I3. 공통·카테고리는 필드 값, 장비 고유는 타입 기본값, 별칭은 원 필드의 것. 타입이 여럿이면 `n/a`가 아닌 쪽 —
  `ci`와 `cs`가 섞이면 생성기가 실패한다). `normalize`: 저장 전 정규화(`upper_ascii`), 있을 때만.
  `source_name`: 질의 이름이 `dev.<이름>`으로 바뀐 장비 항목에만, 원래 칸 이름(§4).
  같은 정보가 생성 표에도 있다 — Go `FieldMeta.Normalize`, `Column.QueryName`/`Collation`/`Normalize`,
  Java `FieldMeta.normalize()`, `Parsers.Column.queryName()`/`collation()`/`normalize()`, `FieldType.defaultCollation()`/`normalize()`.
  **장비 고유 필드를 저장·질의하는 쪽은 `name` 대신 `queryName`을 쓴다.**
- 사전 API(H3)는 `gen/json/dictionaries.json`을, 프리셋 API(H3)는 `gen/json/search-presets.json`을 그대로 내보낸다 (§10).

---

## 8. F4가 남긴 미결정의 결정 (I3·I4·I5·J4)

`spec/ir/examples/`의 필드 이름이 이 모델에 있는지는 `IrExampleFieldNamesTest`가 검사한다.
`spec/`은 F4 담당이라 **읽기만 한다.**

### I3 — `eq`·`in`의 대소문자 구분. 타입에 `collation`을 둘지

**둔다.** `types.json`의 표준 타입마다 `default_collation`이 있고, 필드가 필요하면 덮어쓴다.

| collation | 뜻 | 기본으로 쓰는 곳 |
|---|---|---|
| `ci` | 대소문자 구분 **안 함** | `string`, `string[]` |
| `cs` | 대소문자 구분 **함** | `country`, 그리고 `session_id`·`attack_id` |
| `n/a` | 해당 없음 | 숫자·`ip`·`timestamp`·`bool` |

**왜 `string`의 기본이 `ci`인가:** 장비가 같은 값을 `TCP`/`tcp`, `Allow`/`ALLOW`로 섞어 보낸다.
사용자가 `action eq "allow"`로 못 찾으면 그것이 버그로 보인다.
**왜 `session_id`·`attack_id`는 `cs`인가:** 식별자다. 대소문자가 다르면 다른 세션이고,
`ci`로 두면 서로 다른 식별자가 같은 것으로 묶인다.
`country`는 `cs`이면서 `normalize: upper_ascii`다 — 저장 전에 대문자로 올리므로 구분이 무해하다.

### I4 — `url`, `session_id`를 공통·카테고리 필드로 올릴지

**둘 다 올린다. 계층은 다르다.**

- `session_id` → **공통 필드** (22번째). traffic·threat·ddos 모두 세션을 가진다.
  카테고리마다 같은 필드를 따로 두는 것이 더 나쁘다.
- `url` → **`threat` 카테고리 필드.** traffic 로그(2101·2102·1020·1021)에는 URL 칸이 없다.
  공통으로 올리면 트래픽 로그 전부에서 빈 컬럼이 된다.

### I5 — `action`·`proto`·`category`·`severity`의 값이 코드값인지 라벨인지

**필드마다 다르다. 섞지 않고 하나씩 정했다.**

| 필드 | 타입 | 값 | 이유 |
|---|---|---|---|
| `action` | `string` | **라벨** (`allow`, `deny`, `detect`, `reset`, `rate_limit`, `quarantine`) | 장비마다 코드 번호가 달라서(같은 `3003`이 XTG는 '탐지', DPX·TG는 '허용') 번호를 그대로 두면 장비 중립이 깨진다 |
| `category` | `string` | **라벨** (`traffic`, `threat`, `ddos`) | 스키마가 소유하는 닫힌 목록이다. 번호를 둘 이유가 없다 |
| `proto` | `int32` | **코드값** (IANA 번호) | 표준 번호가 이미 있다. 번호를 주는 장비가 대부분이고 라벨을 주는 장비(AIPS)만 표로 바꾼다 |
| `severity` | `int32` | **코드값** (0~6, OCSF `severity_id`) | 순서가 있어야 `gte`로 범위 질의를 한다. 원천은 1이 가장 높은 **역방향**이라 그대로 쓸 수 없어 변환한다 |

라벨 → 표시 문자열은 web(J)이 한다. 스키마는 라벨까지만 소유한다.
`proto`의 번호 → 라벨 방향은 `dictionaries/proto.json`의 `names`에 있다.

**사전에 없는 코드는 조용히 버리지 않는다.** 그 필드를 담지 않고 원래 값을 `raw.<칸 이름>`으로
보존하며 `FLAG_PARSE_PARTIAL`을 세운다.

### J4 — `device_type`·`module_id` 코드값 사전

**둘 다 만들었다.** 코드는 재사용·변경하지 않고 끝에만 추가한다. `0`은 '미지정'이라 쓰지 않는다.

- `dictionaries/device-type.json` — 6개(A8, 사용자 결정 2026-12-06). 장비 유형은 **한 단계**이고 이름은 제품명이 아니라 종류다:
  1 NGFW(XTG), 4 DDOS(DPX), 5 IPS(AIPS), 7 SYSTEM(자체 로그), 8 ATP(MDS), 9 EPP. 폐기 코드 2(NGFW_C)·3(TG)·6(옛 IPS)은
  `retired_codes`에 이유와 함께 영원히 남는다(§13). 처음(v0~v3)에는 원천 `device`의 제품마다 코드를 줬다.
  장비 한 대의 `device_type`은 device-registry(장비 계층)가 정한다. 스키마는 코드값만 소유한다.
- `dictionaries/module-id.json` — **생성물** 겸 할당 대장. 원천 `logId`가 숫자면 그 숫자를 그대로
  쓴다(`traffic_allow` → 2101). 숫자가 아니면 `assigned_block_from`(1,000,000)부터 코드를 부여한다
  (`Aips_Event`의 `logId`는 `event`라 1000004를 받았다). `assigned: true`가 부여받은 쪽이다.

---

## 9. 바꿀 때

1. 콘텐츠(`types.json`, `model/`, `parsers/`, `dictionaries/`)를 고친다.
2. `registry.json`의 `schema_version`을 1 올린다 (ADR-0009 §4). 이 값이 Journal 레코드에 들어간다.
3. `./gradlew :schema:generator:generate`
4. `./gradlew :schema:generator:test` — 생성물 최신성, `field_id` 대장, 골든, IR 예제 대조를 함께 본다
5. 생성물 diff를 **읽고** 커밋한다. 특히 `field-ids.json`에서 번호가 밀리지 않았는지 본다.

`field_id`를 중간에 끼워 넣거나, 공통·카테고리 필드의 선언 순서를 바꾸거나,
별칭을 장비 고유 필드 이름과 겹치게 두면 테스트가 실패한다. 전부 **일부러** 실패시키는 것이다.

---

## 10. 검색 프리셋과 표시용 사전 (A3)

`GET /api/v1/logs/presets`와 `GET /api/v1/dictionaries{,/{name}}`(spec/openapi/data-query.yaml, S1)의
**내용**이다. server(H3)는 생성물을 그대로 내보내기만 한다. 범위·장비별 차이는 전부 여기 콘텐츠로 표현한다 (ADR-0009).

### 검색 프리셋 추가 방법

원천은 `presets/search-presets.json` 하나다. 범위 축마다 객체가 있고, 키는 사람이 읽는 이름이다.

| 축 | 키 | 예 |
|---|---|---|
| `common` | (하나뿐) — **세 항목을 모두 적는다.** 마지막 단계라서 따를 넓은 범위가 없다 | |
| `categories` | 카테고리 이름 (`model/categories.json`) | `"traffic": {...}` |
| `device_types` | 장비 유형 `name` (`dictionaries/device-type.json`) — 코드가 아니다 | `"NGFW": {...}` |
| `modules` | 모듈 키 (`log-schema.json`의 moduleId) — 코드가 아니다 | `"security_ips": {...}` |

프리셋 하나의 항목은 셋이고 모두 선택이다.

| 항목 | 뜻 | 생략하면 | `null`이면 |
|---|---|---|---|
| `default_columns` | 결과 표 기본 컬럼. 순서 = 표시 순서. 1~64개 | 넓은 범위를 따른다 | (쓰지 않는다) |
| `popular_fields` | 필드 패널 "자주 쓰는" 기본 세트. 1~64개 | 넓은 범위를 따른다 | (쓰지 않는다) |
| `histogram_split` | 히스토그램 쌓기 분할 기본 필드 | 넓은 범위를 따른다 | 분할하지 않는다 |

서버는 **항목마다** `modules` → `categories` → `device_types` → `common` 순서로 처음 정의한 것을 쓴다.

**필드 이름은 그 범위에서 쓸 수 있는 `model/field-index.json` 이름만 된다.** 생성기가 아니면 실패한다.

| 범위 | 쓸 수 있는 이름 |
|---|---|
| common | 공통 필드 |
| 카테고리 C | 공통 필드 + C의 카테고리 필드 |
| 장비 유형 D | 공통 필드 + D가 내는 모듈에 남은 장비 고유 필드. 한 장비 유형이 여러 카테고리를 내므로 카테고리 필드는 안 된다 |
| 모듈 M | 공통 필드 + M 카테고리의 필드 + M에 남은 장비 고유 필드 |

별칭(`sip` 등)은 어느 범위에서도 안 된다 — 화면이 받는 필드 목록의 `name`은 원 필드 이름이다.
모르는 범위 키, 모르는 항목 이름, 한 목록 안의 중복 이름도 실패한다. 오류 메시지가 거절한 이름이 무엇인지
(별칭이면 원 필드, 다른 카테고리 필드면 그 카테고리) 알려 준다.

순서:

1. `presets/search-presets.json`을 고친다. 고친 뒤 파일의 `version`을 1 올린다 — H3의 `ETag`가 이 값을 쓴다.
2. `./gradlew :schema:generator:generate` — `gen/json/search-presets.json`이 바뀐다(범위 키가 코드값으로 바뀐 사본).
3. `./gradlew :schema:generator:test` — `SearchPresetsTest`가 범위 검증과 spec `SearchPreset` 모양을 본다.

### 표시용 사전

`dictionaries/display.json`이 API로 내줄 사전을 고른다. 원천 파일 모양은 바꾸지 않고 `shape`로 읽는 법을 정한다.

| `shape` | 원천 | 항목 |
|---|---|---|
| `device_types` | `device-type.json`의 `device_types[]` | `code`, `label`=`name`, `display_name`, `sort_order`(G6 칩 순서, 필수) |
| `modules` | module-id 대장 + `model/categories.json`의 `module_categories` + 원천 `device` | `code`, `label`=모듈 키, `display_name`=`log_name`, `category`(v0 범위 밖은 `null`), `device_types`, `source_key`=원천 logId |
| `code_map` | `entries`가 가리키는 `"코드": "라벨"` 객체 (`severity.json`의 `scale`, `proto.json`의 `names`) | `code`, `label` |
| `label_map` | `dictionaries/labels/<source>`의 `entries`가 가리키는 `"저장값": "표시 이름"` 객체 (A18 — `operator.json`의 `action`·`category`, `country.json`의 `names`) | `code`=`label`=저장값(문자열, `key_type: string`), `display_name`=한국어, `sort_order`=선언 순서. `values_of`가 있으면 키 집합이 그 필드의 값 집합(`category`는 카테고리 이름 전부)과 같아야 생성이 통과한다 |
| `ocsf` | `source: "ocsf"`(예약어) — OCSF 스냅샷과 자체 확장. `entries`: `class_uid`·`category_uid`·`type_uid`·`status_id`·`action_id`·`disposition_id` (A6, §12) | `code`, `label`=기계 이름, `display_name`=OCSF caption. `version`은 `display.json`의 `version` |

- 파서용 변환표(`tables`)는 내보내지 않는다. 화면은 저장된 값만 본다(S1 결정). 값이 라벨인 `action`·`category`와 국가
  코드(`src_country`·`dst_country`)에는 A18에서 **운영자 말 사전**(`label_map`)을 더했다 — 화면(J14)이 칸 이름과 같은 이름의 사전을 찾아
  `deny` → 차단, `traffic` → 트래픽, `KR` → 대한민국으로 보인다. 원천은 `dictionaries/labels/`에 둔다: 수집 쪽(생성기 `Dictionaries`,
  ingest `mapcompile`)은 `dictionaries/` 바로 아래 파일만 변환표로 읽으므로 표시 전용 파일이 섞이지 않는다. 국가 이름은 Unicode CLDR 한국어
  이름(JDK가 싣는 자료, Unicode License v3)에서 뽑았다(`country.json`의 `source`·`license`). 공통 필드의 `dictionary`(field-index
  `label_dictionary`)는 달지 않았다 — 화면이 칸 이름으로 찾으므로 필요 없고, 다른 사전의 필드 계약을 바꾸지 않으려는 것이다.
  `direction`·`session_state`에는 아직 사전이 없다.
- 공통 모델 필드의 `dictionary`(severity는 `scale`)가 사전 이름이고, 그 값이 `field-index.json`의
  `label_dictionary`가 된다. 목록에 없는 사전을 가리키면 생성이 실패한다.
- 원천 `device`는 장비 유형 `name`이다(A8부터. 전에는 `XTG, NGFW C` 같은 제품 표기였다). 쉼표로 여럿 적을 수 있고, 조각마다 공백을 `_`로 바꿔 맞춘다. 사전에 없는 이름이면 실패한다.
- 사전 `version`은 원천 파일의 `version`이다(module_id는 대장의 `version`). 내용을 바꾸면 사람이 올린다.
  `code_map` 사전을 하나 더하는 일은 콘텐츠만으로 된다 — `display.json`에 한 줄 더하고 `generate`.
- `DisplayDictionariesTest`가 생성물을 spec `Dictionary`·`DictionarySummary`로 검사한다. spec YAML을 직접 읽으므로
  spec이 바뀌면 이 테스트가 따라 바뀐다. 설명·표시 이름도 §3의 주소·실명 규칙으로 검사한다.

### `schema_version`을 올리지 않은 이유

`schema_version`은 Journal 레코드를 **해석하는 규칙**(파서·매핑·`field_id` 대장)의 버전이다(spec/journal/record.proto).
프리셋과 표시용 사전은 레코드 해석을 바꾸지 않으므로 각자의 `version`(`presets/search-presets.json`,
`dictionaries/display.json`, 원천 사전 파일)으로 바뀜을 알린다. §9의 "콘텐츠를 고치면 올린다"는 해석 규칙 콘텐츠에 대한 것이다.

---

## 11. 정규화 매핑 표 (A4) — 엔진 구현자가 할 일

ingest(Go·Java)는 `model/mappings/*.json`을 기동 시 해석하지 **않는다.** 생성물의 표만 쓴다 — 두 언어가 같은 계약을 본다 (ADR-0009).

| 무엇 | Go (`schemagen`) | Java (`dev.clipsplatform.data.schema`) |
|---|---|---|
| 모듈별 매핑 표 | `ModuleMappings[moduleID] []Mapping` | `Mappings.of(moduleId)` |
| 칸 표 (칸 번호 = 인덱스) | `ModuleColumns[moduleID]` | `Parsers.columnsOf(moduleId)` |
| 원천 logId → module_id | `ModuleIDBySourceLogID`, `Module.SourceLogID` | `Modules.moduleIdBySourceLogId`, `Module.sourceLogId()` |
| 장비 종류 이름 → 코드 | `DeviceTypeByName` | `Modules.deviceTypeCode` |
| LEEF 헤더 칸 번호 | `Parser.LEEFModuleHeader`·`LEEFPairDelimHeader` (해당 없으면 -1) | `Parser.leefModuleHeader()`·`leefPairDelimiterHeader()` |

`Mapping` 한 줄: `Target`(field_id), `TargetType`, `InHeader`(true면 `event_time` → `JournalRecord.event_time_us`),
`Transform`, `From`(칸 번호), `RawFieldIDs`(`From`과 같은 자리의 `raw.<칸>` field_id), `ConstInt`/`ConstString`
(대상 타입으로 미리 바꾼 상수), `Dict`(사전 이름), `TimeFormat`, `TZ`(파서 기본값까지 채운 값).

### 레코드 하나를 정규화하는 순서

1. **모듈을 고른다.** 구분자 형식은 `Parser.ModuleIDColumn` 칸, LEEF는 헤더의 `LEEFModuleHeader` 칸 토막을
   `ModuleIDBySourceLogID`로 바꾼다. 없으면 `unknown_module`로 거절한다. LEEF 속성 구분자는 헤더의
   `LEEFPairDelimHeader` 칸이 있으면 그 값, 없으면 `LEEFPairSep`.
2. **매핑 표를 위에서부터 실행한다.** 변환은 다섯 가지뿐이다.

| 변환 | 할 일 | 실패 |
|---|---|---|
| `copy` | `From[0]` 값을 `TargetType`으로 바꾼다(규칙은 `types.json`, country는 대문자) | 바뀌지 않으면 실패 |
| `const` | `ConstInt`(정수·시각 대상) 또는 `ConstString`을 담는다 | 없음 |
| `dict` | `From[0]`을 사전 `Dict`로 찾고(`CaseInsensitive`면 대문자로) 결과를 `TargetType`으로 바꾼다. 정수 대상은 `IntDicts`, 나머지는 `StringDicts` | 사전에 없으면 실패 |
| `time` | `From`을 `TimeFormat`으로 읽어 epoch 마이크로초(UTC). `yyyymmdd_hhmmss`는 `From[1]`이 시각, `From[2]`(있으면)가 밀리초 | 읽지 못하면(날짜 범위 밖 포함) `From[0]` 자리 실패 |
| `sum` | `From`의 정수 칸을 더한다. 빈 칸은 건너뛰고, 전부 비면 대상도 비운다 | 정수가 아니거나 int64를 넘으면 그 칸 자리 실패 |

3. **보존 규칙(keep_raw).** 실패하면 대상 필드를 비우고, 실패한 자리 `i`의 원래 문자열을 `RawFieldIDs[i]`에
   string으로 담고 `FLAG_PARSE_PARTIAL`을 세운다. 칸이 **비어 있으면** 실패가 아니다 — 대상을 비울 뿐이다
   (`time`의 `From[1]`이 비면 예외로 실패).
4. **`category`** 공통 필드는 표가 아니라 `Module.Category`로 채운다.
5. **장비 고유 필드.** `Column.Mapped`가 false이고 값이 있는 칸은 `Column.FieldID`로 담는다(timestamp는
   `Column.TimeFormat`). 바뀌지 않으면 `Column.RawFieldID`로 보존하고 `FLAG_PARSE_PARTIAL`.

표가 충분하다는 증명은 `MappingTableTest`다. 생성된 Java 표만 쓰는 `TableMapper`(테스트 코드)가 골든 17개를 그대로
재현하고, 매핑 칸을 깨거나 비운 변형 수백 건에서도 기준 구현(`ReferenceMapper`)과 같은 결과를 낸다.
매핑 표는 기존 콘텐츠를 다른 모양으로 옮긴 것이라 레코드 해석 규칙이 바뀌지 않았다 — `schema_version`을 올리지 않았다.

---

## 12. OCSF 준수 (A6, [ADR-0011](../docs/adr/0011-ocsf-conformance.md))

저장·질의 이름은 평탄화 이름 그대로다. OCSF와의 대응은 필드의 `ocsf_path`와 분류 필드 7개로 나타내고, 생성기가 **고정 버전의
OCSF 사전 스냅샷**으로 검사한다. 어기면 `generate`·테스트가 실패한다.

### 스냅샷 — `ocsf/<버전>/snapshot.json`

- 버전은 `registry.json`의 `ocsf_version`(지금 `1.10.0`). 디렉터리 이름과 스냅샷 안의 `ocsf_version`이 같아야 한다.
- 라이선스: OCSF 스키마는 **Apache License 2.0**이다(2026-12-03 확인). 원본 `LICENSE`·`NOTICE`를 같은 디렉터리에 둔다.
- 형식(생성기 입력용으로 줄인 것, 설명 문장은 뺐다): `categories[]`(uid·name·caption), `enums`(사전의 분류 enum),
  `classes[]`(uid = category_uid * 1000 + 번호, `deprecated`, 상속·profile include를 푼 최상위 `attributes` 이름 → 타입,
  분류 `enums`, `deprecated_attributes`), `base_event`(자체 확장이 상속하는 속성·기본 enum), `objects[]`(속성 → 타입).
  타입은 `ip_t` 같은 기본 타입, 객체면 객체 이름, 배열이면 뒤에 `[]`.
- **빌드는 오프라인이다.** 스냅샷은 사람이 OCSF 저장소를 받아 도구로 만들고 커밋한다. `generate`는 내려받지 않는다.

```bash
git clone --depth 1 --branch v1.10.0 https://github.com/ocsf/ocsf-schema /tmp/ocsf-schema
./gradlew :schema:generator:ocsfSnapshot -PocsfDir=/tmp/ocsf-schema -PocsfTag=v1.10.0 -PocsfCommit=<sha>
cp /tmp/ocsf-schema/LICENSE /tmp/ocsf-schema/NOTICE schema/ocsf/1.10.0/
```

업그레이드는 한 번에 한 버전, 별도 PR이다(ADR-0011 §2): 새 디렉터리에 스냅샷 → `ocsf_version` 변경 → `generate`가 깨진 경로·폐기 클래스를
알려 준다 → `ocsf_path`만 고친다(이름·`field_id`는 그대로) → `schema_version` +1.

### 생성기 검사

| 검사 | 실패 예 |
|---|---|
| `ocsf_path`가 스냅샷에 있다. 첫 조각은 그 필드의 클래스(공통 필드는 폐기되지 않은 모든 클래스 + base_event, 카테고리 필드는 카테고리의 `ocsf_classes`)의 속성이거나 자체 확장 사전의 속성, 나머지는 객체를 따라 내려간다. 잎까지 적는다 | `connection_info.session.state`(session에 state 없음), Detection Finding의 `connection_info.direction`(→ `evidences.connection_info.direction`) |
| `unmapped.<이름>`은 한 단계만, 이름은 `[a-z0-9_]+` | `unmapped.a.b` |
| 폐기 클래스·폐기 속성을 쓰지 않는다 | `ocsf_classes: [5002]`(Device Config State, 1.5.0 폐기) |
| 카테고리의 `ocsf_classes`는 스냅샷 또는 자체 확장에 있고, 모듈 매핑의 `ocsf.class_uid`는 그 안에 있다 | threat 모듈에 4001 |
| 이름 규칙(아래)과 다르면 예외 목록에 있다. 쓰이지 않는 예외·제외 항목도 실패한다(목록이 낡지 않게) | 새 필드 `src_svc`(규칙이면 `src_svc_name`) |
| 공통·카테고리 필드 이름은 전체에서 하나, Journal 헤더 이름과 겹치지 않는다 | 두 카테고리에 `user_name` |
| 자동 별칭이 손으로 쓴 별칭·필드 이름과 겹치지 않는다. 남은 장비 칸 이름과 겹치면(기존 별칭 검사) `auto_alias_exclusions`에 이유를 적는다 | `duration`(PoC 장비 칸) |

`OcsfConformanceTest`가 이 검사들이 **실제로 거절하는지** 본다.

### 평탄화 이름 규칙 — `model/ocsf-names.json`

- 최상위 스칼라(`class_uid`, `message` …)는 OCSF 이름 그대로, 그 밖은 `객체 약어 + _ + 잎`. 약어가 빈 문자열이면 그 조각을 뺀다
  (`src_endpoint.location.country` → `src_country`). 약어 표에 없는 객체를 지나면 실패한다 — 사람이 약어를 먼저 정한다.
- 기존 이름은 바꾸지 않는다. 규칙과 다른 기존 이름은 `name_exceptions`에 이유와 함께 있다.
- **새 필드가 PoC 장비 칸 이름과 겹치면 그 칸의 질의 이름이 `dev.<이름>`으로 바뀐다**(§4 A5 규칙). 이미 저장된 장비 칸의 이름이
  바뀌므로 피한다: `file` 약어를 `target_file`로 둔 것(장비 칸 `file_name`·`file_size`), system의 `event_message`(장비 칸 `message`)가 그 예다.
- **자동 별칭**: 1:1 대응인 `ocsf_path`(배열을 지나지 않고, 한 필드만 가리키고, 이름과 다른 것)를 별칭으로 등록한다 — `src_endpoint.ip` → `src_ip`,
  `severity_id` → `severity`. field-index의 `alias`와 생성 코드의 이름 → field_id 표(`FieldIDByName`)에 들어간다. IR `FieldName`은 점을 허용한다.

### 분류 필드와 매핑의 `ocsf` 블록

모듈 매핑에 쓰는 것은 셋뿐이다:

```json
"ocsf": { "class_uid": 4001, "activity_id": 6, "status_id": { "from": "<칸>", "table": "<사전>" } }
```

`activity_id`·`status_id`는 정수(고정값) 또는 `{"from", "table"}`(사전, `target_field`가 그 필드인 표). `status_id`는 선택이다.
생성기가 이것을 **일반 매핑 줄(const·dict)로 풀어** `common` 끝에 붙인다 — ingest는 새 변환을 몰라도 된다.

| 필드 | 생성기가 만드는 줄 |
|---|---|
| `class_uid`, `category_uid` | const. `category_uid`는 클래스의 카테고리 |
| `activity_id` | const 또는 dict(그 사전) |
| `type_uid` | `activity_id`가 const면 const(`class_uid * 100 + activity_id`), dict면 파생 사전 `<사전>.type_uid`(값을 미리 계산) — **이벤트마다 계산하지 않고 표 조회 한 번** |
| `status_id` | const 또는 dict. 값 집합이 기본(0·1·2·99)과 다른 클래스(Finding 등)에는 아직 채우지 못한다 — 표시용 사전이 하나라서 |
| `action_id`, `disposition_id` | 매핑의 `action` 줄에서: const면 const, dict면 파생 사전 `<action 사전>.action_id`·`.disposition_id`(`dictionaries/action-ocsf.json`으로 합성). `action`이 copy면 실패 |

분류 필드를 `common`에 직접 쓰면 실패한다. 값은 클래스의 enum 안이어야 한다. 파생 사전 이름의 점(`.`)은 콘텐츠 사전 이름에 쓰지 않으므로 겹치지 않는다.

라벨은 저장하지 않는다. 표시용 사전(`display.json`의 `shape: ocsf`)이 스냅샷에서 `class_uid`·`category_uid`·`type_uid`(활동 라벨 — `activity_id`는
클래스마다 뜻이 달라 사전을 달지 않는다)·`status_id`·`action_id`·`disposition_id` 사전을 만든다(`gen/json/dictionaries.json`).

### 출처 사전

- `dictionaries/device-type.json`에 `vendor_name`·`product_name`(전송 시 `metadata.product`)을 더했다. 표시용 사전에는 나가지 않는다(spec `DictionaryEntry`에 칸이 없다).
  `vendor_name`은 `Clips, Inc.`다(사용자 결정 2026-12-06, A9). 이 값은 **이 사전 한 곳에만** 둔다 — 코드·생성기에 적지 않는다.
- `module-id.json`의 `log_name`(원천 logName)이 `metadata.log_name`이다. `module_id`의 `ocsf_path`는 `metadata.event_code`.

### 자체 확장 — `ocsf/extension/`

OCSF 확장 형식(`extension.json`, `dictionary.json`, `events/`)이다. **이름은 `secdev`**(security device, 사용자 결정 2026-12-06, A9)이고
`extension.json`의 `name` 한 곳에만 있다. 생성기가 OCSF 메타스키마 규칙(`^[a-z0-9_]+$`)으로 검사한다. OCSF 1.10.0 레지스트리의 이름
(linux, win, macos, 벤더 확장, dev)과 겹치지 않는다.
**uid는 null**이다(사용자 결정 2026-12-03: 레지스트리 등록 없이 내부 전용으로 시작). 확장 클래스 `device_metrics`(metrics 카테고리)의
`class_uid`는 내부 값 5999이고 생성기가 코어 클래스와 겹치지 않는지, 확장 속성이 코어에 이미 있지 않은지 본다. forwarder는 확장 클래스를
OCSF로 내보내지 않거나 `unmapped`로 내보낸다(ADR-0011 §6).

### 알려진 한계

- 공통 필드의 `ocsf_path`(`src_endpoint.ip` 등)는 Network 계열 클래스의 자리다. Detection Finding은 같은 값을 `evidences[]` 안에 둔다 —
  클래스별 전송 위치는 forwarder OCSF 전송(단계 2)에서 정한다.
- `status_id`: Finding 클래스의 값 집합(New, In Progress …)용 사전이 없다. 생성기가 막는다.

---

## 13. 장비 유형 정리와 일 단위 요약 (A8)

작업 문서: [docs/plan/tasks/A8.md](../docs/plan/tasks/A8.md). 사용자 결정(2026-12-06): 장비 유형은 한 단계, 지원 장비만 남긴다.

### 장비 유형 사전 v4 — 코드는 그대로, 이름만 종류로

| 코드 | 전 이름 | 새 이름 | 표시 이름 | 비고 |
|---|---|---|---|---|
| 1 | XTG | NGFW | 방화벽 | `product_name` XTG (OCSF `metadata.product`) |
| 4 | DPX | DDOS | DDoS 방어 | 제품 DPX |
| 5 | AIPS | IPS | 침입방지 | 제품 AIPS |
| 7 | TMS | SYSTEM | 시스템 | 플랫폼 자체 로그. 제품명을 두지 않는다(ADR-0008) |
| 8 | MDS | ATP | 지능형 위협 대응 | 제품 MDS |
| 9 | EPP | EPP | 엔드포인트 보호 | 그대로 |
| 2·3·6 | NGFW_C·TG·IPS(옛 제품) | — | — | **폐기.** `retired_codes`에 남는다. 이름 IPS는 코드 5가 이어받았다 |

- **코드가 그대로라 저장된 레코드는 그대로 읽힌다.** 코드 2·3·6으로 저장된 지난 레코드는 사전에 없는 코드로 보인다(화면은 코드를 그대로 보인다).
- **재사용 금지를 생성기가 지킨다.** "1부터 가장 큰 코드까지 모든 코드가 `device_types`와 `retired_codes`를 합친 곳에 정확히 한 번 있다"를
  검사한다(`DeviceTypes`). 폐기 기록을 지우면 빈 자리가 생겨, 폐기 코드를 다시 쓰면 두 번 나와서 실패한다. 새 코드는 끝에만 붙는다.
  폐기 코드에는 `reason`이 있어야 한다. `DeviceTypesTest`가 이 규칙들이 실제로 거절하는지 본다.
- 이름(ID) 규칙(사용자 확정 2026-12-06, A9): 대문자·숫자·`_`·`-`, 글자로 시작하고 글자·숫자로 끝나며 구분자가 이어지지 않는다
  (`^[A-Z][A-Z0-9]*(?:[-_][A-Z0-9]+)*$`), 2~32자. 대문자로 저장한다(`DeviceTypes.normalizeName`이 소문자 입력을 올린다).
  유일성은 대소문자를 무시하고 `-`와 `_`를 같은 글자로 본다(`DeviceTypes.uniquenessKey`: MAIL-GW와 MAIL_GW는 겹친다).
  `OTHER` 예약, 표시 이름 자유 글자 32자 이하, 내장 코드 1~999(사용자 정의는 1000부터, 시스템이 발급하고 재사용하지 않는다) — spec
  `DeviceTypeDefinition`과 같은 규칙이다.
- 생성 코드에 폐기 코드 목록을 낸다: Go `schemagen.RetiredDeviceTypeCodes`, Java `Modules.RETIRED_DEVICE_TYPE_CODES`.
  장비 유형 상수 이름이 바뀌었다(`DeviceTypeXTG` → `DeviceTypeNGFW`, `DEVICE_TYPE_XTG` → `DEVICE_TYPE_NGFW` …). **`DeviceTypeIPS`·`DEVICE_TYPE_IPS`는 이름이 같지만 값이 6 → 5로 바뀌었다** — 저장소 안에는 쓰는 곳이 없다.

### 지운 것과 대장

- 원천의 TG 모듈 29개, 파서 `tg-csv-v3`, 매핑·골든 3개(`tgFirewallAllow`·`tgFirewallBlock`·`tgIps`), TG 전용 사전 표
  (`action.json`의 `tg_ips_action`, `session-state.json`의 `tg_fw_session`). 원천 `device` 표기는 새 이름으로 바꿨다.
- **module-id 대장은 지운 모듈을 `retired: true`로 남긴다**(`ModuleIdLedger`). 코드(예: 1020)가 계속 묶여 있어, 같은 숫자 logId의
  새 모듈이 오면 겹침으로 실패한다. field_id 대장도 TG 칸 381개를 `retired`로 남기고 블록(106000~108999)을 묶어 둔다.
- `session_state`의 값 `expired`·`allowed_by_policy`(TG 표에서만 나오던 라벨)는 enum에 남겼다 — 이미 저장된 값이다.
- `sum` 변환을 쓰는 PoC 모듈이 없어졌다. 변환은 엔진 기능으로 남기고, ingest 테스트가 테스트 안에서 만든 규칙으로 경로를 지킨다.
- 레코드 해석 규칙(파서·매핑·대장)이 바뀌었으므로 `schema_version`을 3으로 올렸다.

### 일 단위 요약 — `rollup_device_types_1d`

검색 화면의 장비 유형 필터가 **범위 안에 로그가 있는 장비 유형만** 보이게 하려는 표다(spec `GET /api/v1/logs/device-types`).
`schema/ddl/clickhouse/storage.properties`의 롤업 `device_types`(차원 `device_type`, `device_id`, 간격 `1d`만)에서 생성된다.

- 키 `(tenant_id, bucket=날짜, site_id, device_type, device_id)` + `event_count`. 원본 세 테이블마다 MV(`mv_device_types_1d_<카테고리>`)가
  수집할 때 함께 채운다. 표는 장비 수 × 날짜만큼만 커진다.
- 서버 구현은 H7, 화면은 J9(후보)다. 장비 관리(등록 장비)가 생기면 그 목록과 합친다(spec README §5 O10).

---

## 14. 카운터 펼치기 (A11, [spec/journal/expand.md](../spec/journal/expand.md))

카운터·상태 로그 10개를 `metrics` 카테고리로 매핑했다. 줄 하나를 (방향, 결과, 프로토콜)마다 레코드 하나로 펴는 모듈이 6개다.

| 모듈 (logId) | 펼치기 | 레코드/줄 | `summary` |
|---|---|---|---|
| `bridgePort` (3014) | `stat_direction` × `outcome`(rx·tx·drop) × `proto`(6·17·1·58·-1) | 30 | `summary_type` → `summary_flag`, + `stat_ip_version` |
| `physicalPort` (3013) | `outcome`(rx·tx) | 2 | `summary_type` → `summary_flag`, + `stat_ip_version` |
| `stat_interface` (2503) | `outcome`(rx·tx) × `proto`(6·17·1·-1) | 8 | 없음 → `const false` |
| `stat_allow_deny_traffic` (2506) | `outcome`(allow·drop) | 2 | 없음 → `const false` |
| `Aips_Interface` | `outcome`(rx·detect·drop·allow·tx) | 5 | 없음 → `const false` |
| `Aips_Securityzone` | `outcome`(rx·detect·drop·allow) | 4 | 없음 → `const false` |
| `dpxStatus` (3011), `NMS_Performance_Data` (3501), `stat_system` (2501), `Aips_System_Resource` | 펼치지 않는다(자원 칸 copy) | 1 | 없음 → `const false` |

### 생성기 검사 (E1~E8)

`ExpandRules`가 expand.md §2.3의 E1~E8을 모두 본다. 어기면 `generate`가 실패한다(`ExpandRulesTest`가 규칙마다 실패 사례를 둔다).
E5는 계약보다 하나 더 막는다 — 펼치기가 읽는 칸을 `common`·`category_fields`도 읽으면 실패(같은 양이 두 필드에 저장된다).
E8은 펼치기가 없는 metrics 모듈에도 건다(expand.md §3.4 "metrics 레코드는 모두"). 상한은 `transforms.json` `expand.limits`에서 읽는다.

### 생성물 — 엔진(D5)이 쓰는 것

| 무엇 | Go (`schemagen`) | Java (`dev.clipsplatform.data.schema`) |
|---|---|---|
| 모듈별 펼치기 표 | `ModuleExpands[moduleID] Expand` (없으면 펼치지 않는다) | `Expands.of(moduleId)` |
| 상한 | `ExpandMaxRows`·`ExpandMaxDims`·`ExpandMaxValues` | `Expands.MAX_ROWS`·`MAX_DIMENSIONS`·`MAX_VALUES` |

`Expand{Dims, Values []ExpandField{Field, Name, Type}, Rows []ExpandRow}`. `ExpandRow`의 `SetInt`·`SetString`은 `Dims`와 같은 자리
(정수·bool 차원은 `SetInt` — bool은 1·0, 문자열 차원은 `SetString`), `From`·`RawFieldIDs`는 `Values`와 같은 자리(칸 번호, 실패 때 원문을 담을 `raw.<칸>`).

실행 순서(expand.md §3, Go ingest `internal/parse/expand.go`): ① 지금처럼 줄 단위 처리(바탕 필드) — `Rows[].From`의 칸은
`Column.Mapped`라 장비 고유 필드로 담지 않는다 ② `Rows` 순서로 값 칸을 읽는다(0 이상 정수·유한 실수만. 빈 칸은 없음, 수가 아님·음수·NaN·무한대는
`raw.<칸>` + 그 레코드 PARTIAL) ③ 값 칸이 모두 빈 줄은 내지 않는다 ④ 낸 줄마다 레코드: 공통·카테고리 바탕 필드 + 차원 + 값. 머리(0번)만
원문·장비 고유 필드·바탕 `raw.*`(`FLAG_RAW_TRUNCATED`도 머리에만) ⑤ `expand_index`·`expand_count`, 줄의 레코드를 끊지 않고 이어 append(연속 offset)
⑥ 낼 줄이 0개면 펼치지 않은 레코드 하나(원문 포함, PARTIAL, 0/0).

**칸 표.** 펼치기가 읽는 칸은 매핑된 칸이다 — `ModuleMapping.consumedColumns()`가 `expandColumns()`를 포함하고 생성물 `Column.Mapped`(Go)·
`mapped()`(Java)가 true다(A11의 과도기 규칙을 D5에서 끝냈다). 실행 중 매핑 컴파일러(`mapcompile`)도 `expand`를 읽고 같은 검사(E1~E8, 상한
`ExpandMax*` — 사용자 등록 묶음 포함)를 해서 생성물과 같은 칸 표·펼치기 표를 낸다(`TestContentMatchesGenerated`). 그래서 **펼치기를 모르는 엔진은
펼치기 모듈의 값 칸을 잃는다** — Java ingest(스파이크, D4부터 Go만 진행)는 펼치기를 구현하지 않았고 골든에서 펼치기 모듈을 뺀다.

### 합계 행 규칙 — `summary` + `stat_ip_version` (lead 결정 2026-12-09)

`bridgePort`·`physicalPort`의 `summary_type` = 1은 Total Zone·IPv4 Total·IPv6 Total **셋 모두**다. 그래서 `zone_type`을
`stat_ip_version`(0 → `all`, 1 → `ipv4`, 2 → `ipv6`, 사전 `dpx_zone_type`)으로 함께 담는다.

| 위젯 | 필터 | 왜 겹치지 않나 |
|---|---|---|
| 장비 전체 (M-DD5) | `summary = true` AND `stat_ip_version = all` | 전체 존 합계 행은 하나(`zone_type` 0은 Total Zone뿐) |
| 존별 (M-DD6) | `summary = false` | 개별 존은 IP 버전 하나에 속한다(`zone_type` 1 또는 2) — IPv4 존과 IPv6 존을 더해도 같은 양을 두 번 세지 않는다 |
| (IPv4·IPv6 합계) | `summary = true` AND `stat_ip_version = ipv4·ipv6` | 위 두 위젯 어디에도 섞이지 않는다 |

합계 칸이 없는 모듈은 모두 `summary = false`이고 `stat_ip_version`을 담지 않는다.

### bool 사전과 `summary`

`summary.json`이 값이 bool인 첫 사전이다. 생성물에는 문자열 사전으로 `"true"`/`"false"`를 담고, ingest가 대상 타입(bool)으로 바꾼다
(Go·Java ingest가 이미 그렇게 한다). 합계 칸이 없는 모듈은 `const false`다 — bool `const`는 생성물 `ConstInt` 1(true)·0(false)로 담는다(D5.
그 전의 임시 표 `summary_none`은 지웠다).

**대소문자 무시 사전의 키는 대문자로 적는다.** 엔진은 입력을 ASCII 대문자로 올려 찾으므로 소문자가 섞인 키는 어떤 줄과도 맞지 않는다
(A12 `aips_pkt_dir`의 `Inbound` 사례). 생성기 `Dictionaries`와 `mapcompile`이 그런 키를 거절한다.

### 골든

펼치기 모듈의 기대값은 `golden/<모듈>/expanded.json` **하나**다(`expected.json`은 D5에서 지웠다 — 값 칸이 빠진 레코드라 어느 엔진의 목표도
아니다). `expanded.json`이 펼친 레코드 N개의 기대값이다(`ReferenceMapper.expand`가 만든다). 레코드마다 `journal_header`(+ `expand_index`·
`expand_count`), `has_raw`(머리만 true), `fields`. `MappingTableTest`가 생성된 표(`Expands`)만으로 같은 결과를 내는지, 값 칸을 깨뜨린
변형(수가 아님·음수·NaN·넘침·빈 칸·전부 빔)에서도 같은지 본다.

### 저장·질의 (lead 결정 2026-12-09)

- `schema/ddl/clickhouse/storage.properties` `table.categories`에 `metrics`를 더했다(`log_metrics`, 보관 90일). 롤업 원천에는 넣지 않았다.
  `expand_index` 보관과 `counter` 롤업은 F11.
- 카테고리를 고르지 않은 질의는 `metrics`를 보지 않는다(`data-query` `engine.DefaultScope` — 기준 구현·ClickHouse·Lucene 공통).
  카운터 위젯은 `category = "metrics"`를 필터에 적는다.

### D5에서 바뀐 것 (`schema_version` 5 → 6)

- 펼치기 칸을 칸 표의 매핑된 칸으로 합쳤다(위 "칸 표"), 펼치기 모듈의 `expected.json`을 지웠다.
- bool `const`(합계 칸 없는 metrics 모듈 8개 `summary`), `summary_none` 삭제.
- `direction.json` `aips_pkt_dir`의 `Inbound`·`Outbound` 키를 `INBOUND`·`OUTBOUND`로 고쳤다(A12 버그 — 낱말 방향이 늘 `raw.pkt_dir`로 떨어졌다).

### A14b에서 바뀐 것 (`schema_version` 6 → 7)

- threat 카테고리 필드 `threat_rate`(int64, field_id 2010, `unmapped.attack_rate`) — dpxIps `attack_rate`를 매핑한다. 장비 칸 `attack_rate`(질의 이름 `attack_rate`)는 없어졌다.
  공격 시작·종료 로그(3170·3171)에는 속도 칸이 없어 ddos `rate`는 여전히 채우는 모듈이 없다. 공격 하나의 최고치는 같은 `threat_attack_id`의 `max(threat_rate)`다(공격 행 `attack_peak_rate`는 spec 후속).
- dpxIps `threshold_packets`·`threshold_bytes`는 장비 칸 그대로 — 원천 설명에 기준 기간이 없어 ddos `threshold_*`와 같은 뜻인지 정할 수 없다.

### A18에서 바뀐 것 (`schema_version` 7 → 8)

v2 §9.2 "유형 1 매핑만"(로그 정의에 칸·예시값이 있는데 매핑하지 않은 것)을 지금 PoC 모듈 범위에서 채웠다. 작업 문서 [A18](../docs/plan/tasks/A18.md).

| 필드 | 계층 | OCSF | 원천 |
|---|---|---|---|
| `src_mac`·`dst_mac` | 공통(30·31) | `src_endpoint.mac`·`dst_endpoint.mac` | 2101·2102 `source_mac`·`destination_mac`, 2201 `source_mac`, 3020 `smac`, Aips_Event `src_mac` |
| `src_hostname`·`dst_hostname`·`tcp_flag_history` | traffic | `*_endpoint.hostname`, `connection_info.flag_history` | 2101·2102 `source_domain_name`·`destination_domain_name`·`tcp_flag` |
| `cve_uid`·`finding_kill_chain_phase`·`threat_try_count`·`threat_vuln_id` | threat | `vulnerabilities.cve.uid`, `finding_info.kill_chain.phase`, `count`, `unmapped.vulnerability_id` | Aips_Event `cve`·`kill_chain`·`attack_try_cnt`·`vulnerability_id` |
| `src_os_name`·`dst_os_name`·`src_browser`·`dst_browser` | threat | `evidences.*_endpoint.os.name`, `unmapped.*_browser` | Aips_Event `src/dst_asset_os`·`src/dst_asset_app` |
| `src_user_full_name`·`src_user_ou_name`·`dst_user_uid`·`dst_user_full_name`·`dst_user_ou_name` | threat | `evidences.*_endpoint.owner.{full_name,uid,org.ou_name}` | Aips_Event `suser_name`·`suser_team`·`duser_*` |
| `attack_duration_ms`·`attack_ip_version` | ddos | `duration`, `unmapped.attack_ip_version` | 3170·3171 `duration`(밀리초로 봄 — 어플라이언스 확인)·`zone_type`(사전 `attack-ip-version.json`) |
| `link_speed_mbps` | metrics | `unmapped.link_speed_mbps` | 3013 `speed`(펼친 rx·tx 두 레코드에 같은 값) |

- **장비 칸 이름이 사라진 것.** 위 원천 칸은 이제 매핑된 칸이라 장비 고유 필드(`cve`, `src_mac`, `duration`(3170·3171), `speed` …)로 저장되지 않는다.
  저장된 지난 레코드는 옛 이름으로 남는다. `duration`은 security_ips·dpxIps에 장비 칸으로 남는다.
- **올리지 않은 것.** Aips_Event `cwe`·`capec`(수 목록)·`mitre_attack`(문자열 목록)은 장비 고유 목록 필드로 둔다 — 스키마에서 목록 타입인
  유일한 칸이라 저장소(Lucene·ClickHouse)의 목록 경로 시험이 이 칸에 기대고, 이미 같은 이름으로 검색된다. `mitre_attack` 값 모양
  (`1562003:5`)도 OCSF `attacks[].technique.uid`(`T1562.003`)와 달라 뜻 확인이 먼저다.
- 이름 규칙 예외 3개(`tcp_flag_history`·`threat_try_count`·`attack_duration_ms`)와 자동 별칭 제외 `count`는 `model/ocsf-names.json`에 이유가 있다.
  `duration` 자동 별칭 제외는 지웠다 — `duration_s`와 `attack_duration_ms`가 같은 경로라 별칭 후보가 아니다.

### A18 PR 2에서 바뀐 것 (`schema_version` 8 → 9) — 새 모듈 22개

| 묶음 | 모듈 | 카테고리 · 매핑 |
|---|---|---|
| 위협 정보·목록 일치 (v2 RK1·WF3) | `security_cnc`(2209)·`security_siteguard`(2208)·`security_dns`(2204)·`security_webfilter`(2207) | threat, Detection Finding. 조치 사전 `xtg_content_action`(xtg_ips_action + 3005 redirect). 공통 `threat_intel_type` = cnc·malicious_site·dns·web_category. DNS 도메인은 threat `query_hostname`(`evidences.query.hostname`) |
| | `traffic_blacklist`(2103) | **traffic**(Network Activity) — 칸이 차단 로그(2102)와 같은 세션 로그다. threat로 두면 트래픽 별칭(`source_zone` 등)이 장비 칸과 겹친다. 조치는 `blacklist_action`(사전 `xtg_blacklist_action`), `threat_intel_type` = blacklist |
| | `Aips_Blacklist` | threat — Aips_Event와 같은 매핑 + `threat_intel_type` = blacklist |
| 장비 건강 (v2 D10·DH1·DH2·R-W4) | `stat_monitor`(2500)·`Aips_System_Monitor` | metrics, 펼치지 않음: 자원·세션 + `uptime_s`·`ha_state` |
| | `stat_ha_traffic`(2505) | metrics, `ha_link`(ctsp·divert) × `outcome`(rx·tx) 4레코드 |
| | `NMS_Alarm`(3500) | metrics: `alarm_uid`·`alarm_message`. 원천 severity는 눈금 정의가 없어 장비 칸 |
| 정책 (v2 PE3·M-FW5) | `stat_policy_traffic`(2504) | metrics, 펼치지 않음(적중 수가 복제되면 합이 두 배): `stat_policy`·`stat_policy_uid`·`policy_hit_count`, `bytes`·`pkts` = 송신+수신 `sum` |
| DDoS 방어 기능 상태 (v2 DL5) | `GeoIP_Filter_Status`, `Threshold-based_Protection_{DDoS,DoS,Anomaly,Scan,DrDoS}_Status`, `Signature-based_Protection_Status`, `TCP_Session_Limit`, `Anti-Spoofing_Protection_{DNS,DNS_NXDomain,UDP}_Status` | metrics, `outcome`(drop·allow) × `proto` 펼치기(값은 원천에 있는 것만 — Anti-Spoofing은 `pkts`만), `stat_zone`·`summary`·`stat_ip_version`(bridgePort 규칙)·`filter_status`(사전 `dpx_filter_status`). 기능은 `module_id`가 가른다 |

- **넣지 않은 것.** `Anti-Spoofing_Protection_TCP_Status`·`HTTP_Access_Authentication_Status`(세션 수 `block_session`·`allow_session` — 바이트·패킷 카운터가 아니라
  `counter` 롤업의 합과 뜻이 다르다), `*_Block`·`*_Accept` 개별 이벤트 모듈(이벤트라 threat 매핑을 따로 정해야 한다).
- **`duration`(방어 기능 상태)** 은 원천 TCP_Session_Limit 설명이 µs라 `interval_ms`(ms)에 넣지 않고 장비 칸으로 둔다.
- GeoIP_Filter_Status 원천 설명은 카운터를 "누적값"이라 한다 — 지금 규칙(구간 증가량, v2 §9.4 #3)과 다를 수 있다. 어플라이언스 확인.
- `filter_status`·`ha_link`·`threat_intel_type`은 롤업 차원에 넣지 않았다(`storage.properties`는 그대로) — 위젯이 정해지면 측정 뒤 F가 정한다.

