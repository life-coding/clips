# ADR-0011: OCSF 준수 방식 (평탄화 저장, 분류 필드, 버전·확장 규칙)

- 상태: 승인 (2026-12-06)
- 날짜: 2026-12-03
- 변경 이력: 2026-12-06 결정 8 변경 — 처음 보는 로그 종류의 원본 미저장 → 7일 격리 보관·재처리, 후보 카운터는 ingest가 세고 server가 합산 (사용자 결정, [docs/spec/ingest-config.md](../spec/ingest-config.md) IC-D1·IC-D5)
- 관련: ADR-0009, ADR-0008, ADR-0002, docs/architecture.md §4.2

## 배경

사용자 제안(2026-12-03): "모든 수신 로그를 내부에서 OCSF 기준으로 변환해 필드 이름을 통일하고 관리하자."

이 방향은 이미 설계에 있다(architecture.md R8·§4.2, ADR-0009). `schema/`에 일부 구현돼 있다.

| 구현됨 | 비어 있음 |
|---|---|
| OCSF 기반 공통 모델 3계층(공통 22개, 카테고리, 장비 고유 + 원본) | 매핑된 모듈이 159개 중 **10개** |
| 평탄화 이름(`src_ip`) + 필드마다 `ocsf_path`(`src_endpoint.ip`) | 장비 고유 필드 **640개**가 원래 이름 그대로다 |
| 형식별 파서 4개, 선언형 매핑 JSON, 생성기·골든 | 카테고리 필드는 traffic·threat·ddos **3개만** 정의됐다 |
| `severity`가 OCSF `severity_id` 눈금(0~6) | OCSF 분류 필드(`class_uid`, `category_uid`, `activity_id`, `type_uid`, `status_id` 등)가 **없다** |

그래서 필요한 것은 "OCSF를 쓸지"가 아니라 **어떻게 맞출지의 규칙**이다. 정하지 않으면 159개 모듈 매핑을 넓힐 때 사람마다 이름·경로·버전을 다르게 붙인다.

제약:
- ingest·journal의 데이터 경로는 이벤트마다 객체·문자열을 만들지 않는다(AGENTS.md §5-6).
- 엔진에는 장비 분기가 없고 장비 지식은 `schema/` 콘텐츠로만 둔다(ADR-0009).
- `field_id`는 재사용·변경하지 않는다(`schema/model/field-ids.json`).

### 확인한 OCSF 사실 (2026-12-03, schema.ocsf.io·github.com/ocsf)

| 항목 | 값 | 출처 |
|---|---|---|
| 최신 안정 버전 | **1.10.0** (2026-11-20). schema.ocsf.io 기본값도 1.10.0. 1.11.0-dev는 개발판 | github.com/ocsf/ocsf-schema/releases |
| `class_uid` | 필수 정수. `category_uid * 1000 + 클래스 번호` | schema.ocsf.io/classes/base_event, CONTRIBUTING.md |
| `type_uid` | 필수 Long. `class_uid * 100 + activity_id` | base_event |
| `activity_id` | 필수. 클래스마다 값이 다르다. 0 Unknown, 99 Other는 공통 | base_event |
| `severity_id` | 0 Unknown, 1 Informational, 2 Low, 3 Medium, 4 High, 5 Critical, 6 Fatal, 99 Other | base_event |
| `status_id` | 기본: 0 Unknown, 1 Success, 2 Failure, 99 Other. Finding 클래스는 자기 값(New, In Progress …)으로 바꾼다 | base_event, detection_finding |
| `action_id` | 0 Unknown, 1 Allowed, 2 Denied, 3 Observed, 4 Modified, 99 Other (Security Control profile. 사전 dictionary.json에는 0·1·2·99만 있고 profile이 3·4를 더한다) | profiles/security_control |
| `disposition_id` | 0~27, 99 (1 Allowed, 2 Blocked, 3 Quarantined, 15 Detected, 21 Reset …) (Security Control profile) | profiles/security_control |
| 카테고리 | 1 System Activity, 2 Findings, 3 IAM, 4 Network Activity, 5 Discovery, 6 Application Activity, 7 Remediation, 8 Unmanned Systems | schema.ocsf.io/categories |
| 클래스 | Network Activity 4001, Detection Finding 2004, Incident Finding 2005, Authentication 3002, File System Activity 1001, API Activity 6003, Entity Management 3004, User Management 3007. **Device Config State 5002는 1.5.0부터 폐기**, **Account Change 3001은 1.9.0부터 폐기**, "Admin Activity"라는 클래스는 **없다** | 각 클래스 페이지 |
| `unmapped` | OCSF에 대응이 없는 원천 속성. 구조가 안정적이라고 기대하면 안 된다. 권장은 확장(extension) | base_event |
| 확장 uid | 공식 확장 레지스트리: 플랫폼 확장 linux 1·win 2·macos 3, 벤더 확장 984~999(998부터 아래로 배정). 등록은 레지스트리 PR | ocsf-schema extensions.md, CONTRIBUTING.md(요약으로만 확인) |
| 확장 클래스의 `class_uid` 범위 | **확인 필요** — 읽은 문서에서 찾지 못했다 | – |
| profile | 클래스·객체에 섞어 넣는 속성 묶음. `profiles/<name>.json`, 속성은 dictionary에 있어야 한다. 이벤트의 `metadata.profiles`에 이름을 적는다(확장 profile은 `확장/이름`) | CONTRIBUTING.md, objects/metadata |
| `metadata` (출처) | 필수 `product`(Product), `version`. 권장 `log_name`(로그 이름), `tenant_uid`. 선택 `event_code`(원천 이벤트 식별자, 예: Windows Event Code), `log_format`, `log_version`, `log_source`, `log_provider`, `original_event_uid` 등. 모두 문자열 | schema.ocsf.io/1.10.0/objects/metadata |
| `metadata.product` | 필수 없음. 권장 `name`·`uid`(둘 중 하나는 있어야 한다), `vendor_name`, `version`. 선택 `uid_numeric`, `cpe_name`, `feature` 등 | schema.ocsf.io/1.10.0/objects/product |
| OCSF 스키마 라이선스 | **Apache License 2.0** (2026-12-03 확인, 태그 v1.10.0 커밋 2d20903의 LICENSE·NOTICE). 스냅샷을 저장소에 넣을 수 있다 — `schema/ocsf/1.10.0/`에 LICENSE·NOTICE를 함께 둔다 | github.com/ocsf/ocsf-schema LICENSE |

`categories.json`의 `ocsf_class` 표기 중 "File Activity"(실제 이름 File System Activity), "Device Config State"(폐기), "Admin Activity"(없음)는 위 사실과 맞지 않는다. A6에서 고친다.

## 결정

### 1. 저장·질의는 평탄화 이름, OCSF 원형은 경계에서만

- 저장·질의·화면·IR은 지금처럼 **평탄화 이름**(`src_ip`)을 쓴다. 각 필드의 OCSF 경로는 레지스트리의 `ocsf_path`에 둔다.
- OCSF 원형(중첩 JSON)은 **저장하지 않는다.** OCSF JSON ↔ 평탄화 변환은 **수신 경계(HTTP 수집에서 OCSF JSON을 받을 때)와 전송 경계(forwarder가 OCSF로 내보낼 때)에서만** 한다.
- 이 작업은 별도 프로젝트가 아니라 이 저장소의 `schema/` 작업(흐름 A)으로 한다.

### 2. OCSF 버전 고정과 업그레이드

- 고정 버전: **OCSF 1.10.0.** `schema/registry.json`에 `ocsf_version: "1.10.0"`을 둔다. 전송 시 `metadata.version`에 이 값을 쓴다.
- 생성기는 고정 버전의 OCSF 사전 스냅샷(클래스·속성·enum)을 입력으로 받아 모든 `ocsf_path`가 그 버전에 **실제로 있는지** 검사하고, 없으면 빌드를 실패시킨다(`unmapped.*`와 자체 확장 경로는 확장 정의로 검사). 스냅샷 위치·형식은 A6이 정한다.
- 업그레이드는 **한 번에 한 버전씩, 별도 PR**로 한다: 스냅샷 교체 → 생성기 검사로 깨진 경로·폐기 클래스 목록 확인 → 매핑 수정 → `schema_version` +1. 저장 이름(평탄화 이름)과 `field_id`는 바꾸지 않고 `ocsf_path`만 바꾼다. 그래서 OCSF 버전이 바뀌어도 저장 데이터와 질의는 그대로다.
- 이미 저장된 레코드는 Journal의 `schema_version`(ADR-0009 §4)으로 당시 매핑을 알 수 있다. 전송은 **현재** 매핑으로 한다.

### 3. 공통 계층에 OCSF 분류 필드를 추가

| 평탄화 이름 | OCSF 경로 | 타입 | 채우는 방법 |
|---|---|---|---|
| `class_uid` | `class_uid` | int32 | 모듈 매핑에 고정값(또는 칸 값에 따른 사전) |
| `category_uid` | `category_uid` | int32 | `class_uid / 1000` — 생성기가 매핑에서 계산 |
| `activity_id` | `activity_id` | int32 | 매핑(고정값 또는 사전). 모르면 0 |
| `type_uid` | `type_uid` | int64 | `class_uid * 100 + activity_id` — ingest가 정수 계산 |
| `status_id` | `status_id` | int32 | 매핑(사전). 클래스별 값 집합은 클래스 사전으로 |
| `action_id` | `action_id` | int32 | `action` 라벨에서 사전으로 |
| `disposition_id` | `disposition_id` | int32 | `action` 라벨 또는 장비 칸에서 사전으로 |

- **저장은 정수 코드만** 한다. 라벨(`class_name`, `activity_name`, `status`, `disposition` …)은 저장하지 않고 **코드값 사전**으로 붙인다(ClickHouse Dictionary, 표시용 사전 API). 사전은 OCSF 스냅샷에서 생성한다.
- 새 필드는 `common-fields.json` **끝에 추가**한다. 기존 `field_id`는 그대로다.

**기존 공통 필드와의 관계: 병행한다(대체하지 않는다).**

| 기존 필드 | 관계 | 근거 |
|---|---|---|
| `severity` (int32, 0~6) | **그대로 둔다.** 이미 `severity_id` 눈금이다. 별칭 `severity_id` → `severity`를 추가하고 사전에 99 Other를 더한다 | 같은 값을 두 칸에 두면 어긋날 수 있다. 이름 변경은 저장소·질의·화면·골든을 모두 건드린다 |
| `action` (string 라벨 8개) | **병행.** `action_id`·`disposition_id`를 `action`에서 사전으로 유도한다. `action`의 `ocsf_path`(현재 `disposition`)는 A6에서 정리한다 | `action`은 제품 화면·통계·프리셋이 이미 쓰는 단순 라벨이다. OCSF는 같은 뜻을 두 축(`action_id` 5값, `disposition_id` 29값)으로 나눠 1:1이 아니다. 둘 다 있어야 화면은 단순하고 전송은 정확하다 |
| `category` (string, clips 카테고리) | **병행.** `category`는 clips의 저장 단위(카테고리 테이블, field_id 블록)이고 `class_uid`는 OCSF 클래스다. 한 카테고리가 여러 클래스를 가질 수 있다(예: `file_malware` = File System Activity + Detection Finding). `category`의 `ocsf_path`(현재 `class_name`)는 틀린 대응이라 A6에서 대응 없음으로 바꾼다 | 1:1이 아니므로 대체할 수 없다 |

### 4. 평탄화 이름 규칙

1. **분류 필드와 최상위 스칼라**(`class_uid`, `activity_id`, `status_id` …)는 OCSF 이름을 **그대로** 쓴다.
2. 그 밖의 경로는 `객체 약어 + "_" + 잎 이름`으로 만든다. 객체 약어는 **표 하나**(`schema/model/`의 새 콘텐츠, A6)로 관리한다. 예: `src_endpoint` → `src`, `dst_endpoint` → `dst`, `connection_info` → (생략), `traffic` → (생략), `firewall_rule` → `rule`/`policy`(기존 이름 유지).
3. **기존 이름은 바꾸지 않는다.** 규칙과 다른 기존 이름(`proto` ↔ `connection_info.protocol_num`, `pkts` ↔ `traffic.packets` 등)은 예외 목록으로 둔다. 규칙은 새 필드에만 적용한다.
4. **충돌**: 규칙으로 만든 이름이 기존 공통·카테고리 필드, Journal 헤더 이름, 별칭과 겹치면 **빌드 실패**다. 사람이 콘텐츠에 `name`을 직접 적어 해결한다(자동으로 접미어를 붙이지 않는다). 장비 고유 칸이 겹칠 때는 기존 A5 규칙(`dev.<원래 이름>`)을 그대로 쓴다.
5. **별칭(aliases.json)과의 관계**: 별칭은 "다른 이름으로도 찾기"다. 생성기가 **1:1 대응인 `ocsf_path`를 별칭으로 자동 등록**한다(`src_endpoint.ip` → `src_ip`). 그래서 OCSF 경로로도 검색할 수 있다. 배열·`unmapped.*`·여러 필드가 같은 경로를 가리키는 경우는 등록하지 않는다. 손으로 쓴 별칭(`sip` 등)과 자동 별칭이 겹치면 빌드 실패다. IR `FieldName`은 점을 허용한다(spec/ir/common.schema.json).

### 5. 장비 고유 필드: 승격, 경로만 매핑, `unmapped`

장비 고유 칸마다 셋 중 하나로 정한다.

| 처리 | 기준 | 저장 | OCSF 전송 |
|---|---|---|---|
| **승격** (공통·카테고리 필드로) | ① 같은 뜻·같은 타입의 OCSF 속성이 있다 **그리고** ② 둘 이상의 모듈(또는 장비 종류)에 나오거나, 통계·알람 룰·장비별 분석·모니터링·전송 템플릿이 쓴다 | 타입 있는 컬럼, 평탄화 이름 | 해당 OCSF 경로 |
| **경로만 매핑** | ①만 맞다(한 모듈에만 있고 아무 기능도 쓰지 않는다) | 장비 고유 필드 그대로(원래 이름, `dev_*` Map) | 해당 OCSF 경로. 칸의 `ocsf_path`에 적는다 |
| **`unmapped`** | OCSF에 같은 뜻의 속성이 없다, 또는 뜻이 원천 문서로 확인되지 않는다 | 장비 고유 필드 그대로 | `unmapped.<원래 이름>` |

- 뜻이 불분명한 칸은 추측해서 승격하지 않는다(예: `tgIps`의 `count`는 무엇의 개수인지 원천에 없어 남겼다). 확신도가 낮으면 `unmapped`로 두고 검토 목록에 올린다(A7 보고서).
- 승격은 **추가**다. 원래 칸은 원본(raw)에 남고, 승격 뒤에도 원래 이름은 별칭 또는 `dev.*`로 찾을 수 있다.

### 6. OCSF에 맞지 않는 로그: 자체 확장

- 상태·통계(metrics: 2501~2514, 1011, 3011, 3013/3014 등)는 OCSF 클래스에 맞지 않는다. **자체 확장 클래스**를 정의한다. 다른 카테고리에서 OCSF에 없는 속성(site, DDoS 단계 등)은 **자체 확장 profile**로 묶는다.
- 확장 정의는 OCSF 확장 형식(`extension.json`, `events/`, `objects/`, `profiles/`, `dictionary.json`)을 따라 `schema/` 안에 둔다. 확장 이름에 제품명을 쓰지 않는다(ADR-0008). 이름은 **`secdev`**(security device)다(미결정 1의 결정, 2026-12-06).
- 확장 uid는 등록하지 않고 내부 전용으로 쓴다(아래 미결정 1의 결정). 그래서 자체 확장 클래스의 `class_uid`는 내부 값(`category_uid * 1000 + 999`)으로만 쓰고, 전송 시에는 OCSF로 내보내지 않거나 `unmapped`로 내보낸다.
- 규칙: 자체 확장 클래스·profile·속성은 **OCSF 코어에 같은 뜻이 없을 때만** 만든다. OCSF 다음 버전에 같은 뜻이 생기면 업그레이드 PR에서 코어로 옮긴다(평탄화 이름은 그대로).

### 7. 성능 원칙

- 수집 시점의 매핑은 **생성 코드로 하는 필드 번호 치환**이다. 파서가 낸 칸 번호 → 공통·카테고리 `field_id`로 바꾸고, 사전 변환은 생성된 배열·정수 표 조회다. 이벤트마다 JSON·Map·문자열 객체를 만들지 않는다(AGENTS.md §5-6).
- 분류 필드는 정수 몇 개다. 대부분 모듈마다 고정값이라 생성 코드의 상수로 들어간다.
- OCSF JSON 만들기·풀기는 **HTTP 수신 경계와 forwarder 전송 경계에서만** 한다. 저장·질의 경로에는 OCSF JSON이 없다.
- 매핑을 넓힌 뒤 수집 성능을 전후 비교한다(I2).

### 8. 로그 유형 식별: `module_id`는 내부 키로 유지

OCSF는 로그 유형을 두 축으로 나타낸다.

| 축 | OCSF 속성 | clips 대응 |
|---|---|---|
| **출처** (누가 어떤 로그를 냈나) | `metadata.product.vendor_name`·`metadata.product.name`(·`version`), `metadata.log_name`, `metadata.event_code` | `device_type`(제품) + `module_id`(그 제품의 로그 종류). 전송할 때 사전으로 채운다: `device_type` → `product.vendor_name`·`product.name`, `module_id` → `log_name`(모듈 이름), `event_code`(원천 logId 문자열) |
| **종류** (무슨 일인가) | `class_uid`, `activity_id`, `type_uid` | §3의 분류 필드. `module_id` → `class_uid`는 다대일(모듈마다 하나), `activity_id`는 이벤트마다 정해진다 |

**결정: `module_id`를 내부 키로 계속 쓴다.** 근거:
- `module_id`는 "어떤 파서·매핑·`field_id` 블록을 쓸지"를 정하는 **정수 하나**다. ingest는 이 값으로 배열 조회만 한다. OCSF 출처 속성은 모두 자유 문자열이라 유일하다는 보장이 없고, 이벤트마다 문자열 비교가 생긴다.
- 종류(`class_uid`)는 출처를 구분하지 못한다. 서로 다른 장비의 Network Activity 로그는 칸 구성이 달라 매핑이 달라야 한다.
- `module_id`는 Journal 헤더(`uint32`, spec/journal/record.proto), 저장소, `field_id` 블록, 사전에 이미 쓰인다. 바꾸면 모든 흐름과 저장 데이터가 영향을 받는다.

`product.vendor_name` 값은 `device_type` 사전(`schema/dictionaries/device-type.json`) 한 곳에만 두고 코드에 적지 않는다. 지금 값은 `Clips, Inc.`다(사용자 결정 2026-12-06, A9 — 제조사 표기를 Clips로 바꿨다).

공통 필드 `module_id`의 `ocsf_path`는 `metadata.event_code`로 둔다. `device_type`·`module_id` 사전에 `vendor_name`·`product_name`·`log_name` 열을 더하는 일은 A6에 넣는다.

### 9. 화면에서 새 로그 등록: 실행 중 매핑 적용

사용자 요청(2026-12-03): 관리자가 화면에서 새 로그를 OCSF로 등록한다. 흐름은 **미등록 로그 bypass 수신 → 샘플 선택 → 자동 매핑 제안 → 관리자 편집 → 적용**이다. 화면·API 초안은 J5(`docs/log-onboarding-spec`)가 만든다. 여기서는 엔진 쪽 규칙만 정한다.

1. **매핑은 콘텐츠이고, 실행 중에 정수 표로 컴파일한다.** 사용자가 등록한 파서 정의·매핑은 `schema/`의 것과 **같은 형식**이다. 엔진(ingest)은 적용 시점에 이것을 읽어 **불변 표**(칸 번호 → `field_id`, 변환 종류 코드, 사전 표 번호의 정수 배열, 사전은 미리 만든 정수·바이트열 조회 표)로 컴파일한다. 장비 분기는 여전히 없다(ADR-0009).
2. **생성 코드와 같은 성능.** 이벤트 처리는 표의 배열 인덱스와 변환 종류에 대한 `switch`뿐이다. 이벤트마다 객체·문자열·Map을 만들지 않는다(AGENTS.md §5-6). 할당 없음은 테스트로 지킨다(Go `testing.AllocsPerRun`, Java는 할당률 측정). 같은 컴파일러를 빌드 때도 써서 생성 코드와 실행 중 표의 **결과가 같음**을 골든으로 확인한다(장기적으로 생성 코드를 이 표로 대체할 수 있다 — 미결정 9).
3. **교체는 배치 경계에서 원자적으로.** 새 표를 다 만든 뒤 참조 하나를 바꾼다(copy-on-write). 배치 하나는 한 버전의 표로만 처리한다. 컴파일이 실패하면 적용을 거부하고 이전 표를 유지한다.
4. **사용자가 만들 수 있는 것의 한계.** 사용자 등록은 (가) 새 `module_id`와 파서 정의(선언형 4형식만, 플러그인 불가 — 지금의 4형식은 `schema/parsers/`의 PoC 파서 정의 4개이고 본문 종류는 **구분자 분할(CSV·Syslog+CSV)과 LEEF 둘뿐**이다. kv(`key=value`)·CEF는 들어가지 않는다 → 미결정 10. **2026-12-06 결정: 표준 형식을 모두 지원한다(작업 A10)**), (나) 칸 → **기존** 공통·카테고리 필드 매핑, (다) 장비 고유 필드와 그 `ocsf_path`까지다. **새 공통·카테고리 필드는 만들 수 없다** — 저장 컬럼·질의·사전이 따라와야 하므로 콘텐츠 팩 릴리스로만 추가한다.
5. **번호 범위.** 빌드 시 대장(`schema/model/field-ids.json`, `module-id.json`)과 **겹치지 않는 별도 범위**를 사용자 등록에 준다. 사용자 등록 번호는 server의 메타데이터 저장소(ADR-0010)의 대장이 발급하고, 빌드 대장과 같은 규칙(재사용·변경 금지, 폐기는 retired로 남김)을 따른다. 기본안: `module_id`와 `field_id` 모두 `1,000,000,000` 이상(`uint32`), 모듈당 `field_id` 1,000개 블록. 정확한 경계와 테넌트별 범위 여부는 미결정 7.
6. **버전과 되돌리기.** 등록 매핑은 적용할 때마다 **불변 버전**으로 보관한다. 적용 = 활성 버전 지정, 되돌리기 = 이전 버전 지정이다. 이미 저장된 레코드는 다시 처리하지 않는다(원본이 Journal·아카이브에 있으므로 재처리는 별도 기능). 레코드가 어느 사용자 매핑 버전으로 만들어졌는지 Journal에 남기는 방법은 미결정 6.
7. **권한과 감사.** 적용·되돌리기는 관리자 권한(ADR-0003)이 필요하고 감사로그(ADR-0006)에 남긴다. 사용자 콘텐츠는 적대적 입력으로 본다: 크기·칸 수·사전 크기 상한, 이름 규칙(§4) 검사, 컴파일 실패 시 거부.

## 결과

**좋아지는 점**
- 159개 모듈을 넓힐 때 이름·경로·버전 규칙이 하나다. 생성기가 OCSF 사전으로 검사하므로 잘못된 경로가 들어가지 않는다.
- `class_uid`·`activity_id` 등으로 장비와 무관한 질의·통계·룰을 쓸 수 있고, OCSF 전송이 거의 손실 없이 된다.
- OCSF 버전이 바뀌어도 저장 데이터·질의 이름·`field_id`는 그대로다.

**감수할 점**
- `action`과 `action_id`/`disposition_id`, `category`와 `class_uid`가 함께 있어 사용자가 둘의 차이를 알아야 한다(사전·필드 설명으로 보완).
- 공통 필드가 7개 늘어 레코드마다 정수 몇 개가 더 붙는다. 영향은 I2에서 잰다.
- OCSF 스냅샷과 확장 정의를 유지하는 비용.

**후속 작업**
- [A6](../plan/tasks/A6.md): 분류 필드 추가, 나머지 카테고리 정의, OCSF 스냅샷 검사, 생성기·골든 갱신
- [A7](../plan/tasks/A7.md): 159개 모듈 매핑 초안 자동 생성 + 사람 검토 보고서
- [I2](../plan/tasks/I2.md): 매핑 확대 전후 수집 성능 비교
- 단계 2: forwarder의 OCSF 전송 템플릿, HTTP 수집의 OCSF JSON 입력(spec 변경 필요)
- J5(`docs/log-onboarding-spec`): 로그 등록 화면·API 초안(§9). 엔진 쪽 실행 중 매핑 컴파일러는 [D3](../plan/tasks/D3.md)

## 검토한 대안

| 대안 | 채택하지 않은 이유 |
|---|---|
| (a) OCSF 원형(중첩 JSON) 저장 | 컬럼 저장소에서 중첩 JSON은 압축·필터·집계가 느리다. 이벤트마다 JSON을 만들고 풀어야 해 데이터 경로 성능 규칙(§5-6)에 어긋난다. 같은 정보를 평탄화 + `ocsf_path`로 손실 없이 되살릴 수 있다 |
| (b) OCSF 속성 이름 그대로 저장(`src_endpoint.ip`) | 기존 저장소·IR·화면·골든·프리셋이 쓰는 이름을 모두 바꿔야 한다. 이름이 길고, OCSF 버전에서 경로가 바뀌면 저장 이름도 바뀐다. 이 대안의 이점(OCSF 이름으로 검색)은 자동 별칭(§4-5)으로 얻는다 |
| (c) OCSF 변환을 별도 프로젝트로 분리 | 매핑은 파서 정의·사전·`field_id` 대장과 함께 바뀌어야 한다(ADR-0009의 단일 원천). 저장소를 나누면 버전을 두 곳에서 맞춰야 하고 생성기 검사가 끊긴다 |
| 기존 `severity`·`action`·`category`를 OCSF 필드로 대체 | §3 표의 근거. `severity`는 이미 같은 눈금이고, `action`·`category`는 OCSF와 1:1이 아니다 |

## 미결정 항목의 결정 (사용자 결정 2026-12-03)

| # | 항목 | 결정 | 반영 |
|---|---|---|---|
| 1 | 자체 확장 uid | **결정됨: 내부 전용 값으로 시작한다.** OCSF 레지스트리 공개 등록은 나중에. **확장 이름은 `secdev`**(security device, 사용자 결정 2026-12-06): 제품명이 아니고(ADR-0008) 짧은 소문자다. OCSF 1.10.0 메타스키마 규칙(`extension.schema.json`의 `^[a-z0-9_]*$`)에 맞고, 레지스트리(`extensions.md`)의 이름 linux·win·macos, 벤더 확장(zerosoc … aws, 984~998), dev(999) 중 어느 것과도 겹치지 않는다. `schema/ocsf/extension/extension.json`의 `name` 한 곳에 두고 생성기가 같은 규칙으로 검사한다. 확장 클래스 `class_uid` 규칙은 **이미 적은 대로 둔다** — 내부 값 `category_uid * 1000 + 999`(metrics: 5999)를 쓰고 생성기가 코어 클래스와 겹치지 않는지 검사한다(OCSF CONTRIBUTING은 `class_uid = category_uid * 1000 + uid`만 말하고 확장 uid로 범위를 나누는 규칙은 없다) | A6, A9 |
| 2 | `class_uid`·`category_uid` 저장 | **결정됨: 레코드마다 저장한다(기본안).** | A6(공통 필드 끝에 추가) |
| 3 | `action` → `action_id`/`disposition_id` 대응표 | **결정됨: A6이 초안을 만들고 PR에 사람이 확인할 표로 낸다.** 초안은 `schema/dictionaries/action-ocsf.json`(`exact: false` 줄이 확인 대상). 확정은 PR 검토에서. **2026-12-06 사용자 확정: 초안 그대로** — quarantine → Isolated(4), reset → Reset(21), rate_limit·redirect → Modified / Other. `action-ocsf.json`의 해당 줄에 `confirmed`·`decision`으로 남겼다 | A6, A9 |
| 4 | OCSF 스키마 라이선스 | **결정됨: A6 첫 단계에서 확인한다.** 확인 결과 Apache-2.0 → 스냅샷을 저장소에 넣었다(`schema/ocsf/1.10.0/`, LICENSE·NOTICE 포함). 빌드는 오프라인이다 — 스냅샷은 `ocsfSnapshot` 도구로 사람이 만들어 커밋하고 `generate`는 내려받지 않는다 | A6 |
| 5 | OCSF JSON 수신(HTTP) | **결정됨: 단계 2로 미룬다.** | – |
| 6 | 레코드에 사용자 매핑 버전 기록 | **결정됨: (가) `schema_version`과 합친 하나의 전역 리비전으로 쓴다.** spec(Journal 헤더) 변경 없음 | D3 |
| 7 | 사용자 등록 번호 범위 | **결정됨: 10억(`1,000,000,000`) 이상을 사용자용으로 쓴다**(`module_id`·`field_id`). SaaS의 테넌트별 분리와 콘텐츠 팩 이관 규칙은 단계 2에서 정한다 | D3 |
| 8 | 미등록 로그 대기열 | **결정됨(2026-12-06 변경): 원본만 짧게 격리 보관한다.** 등록 장비가 보낸 처음 보는 로그 종류(`unknown_module`)의 원본을 **ingest 로컬 디스크에 7일·1 GiB(ingest당)**까지 격리 보관하고(넘으면 오래된 것부터 지우고 센다), **관리자만** 조회하며(감사 기록), 로그 유형을 등록·적용한 뒤 **재처리**할 수 있다. 후보별 카운터는 **ingest가 상한 있는 표(후보 1000개)로 세어 지표로 내보내고 server가 ingest 여럿을 합산**한다. SSE(`GET /api/v1/ingest/unmatched/stream`) 실시간 보기와 관리자가 고른 샘플의 초안 저장(**20건·합계 64 KiB**)은 그대로다. 근거: [docs/spec/ingest-config.md](../spec/ingest-config.md) §4.10, IC-D1·IC-D5. ~~2026-12-03: 원본을 저장하지 않는다, server가 카운터를 메모리에 둔다~~ | D3, J5, D4, H9 |
| 9 | 자동 제안 방식 | **결정됨: 규칙 기반으로 시작한다.** AI 보조는 나중에 얹는다. 생성 코드를 실행 중 표로 완전히 대체할지는 D3의 대조 결과를 보고 따로 정한다 | A7, D3 |

| 10 | 사용자 등록 파서의 형식에 kv·CEF를 넣을지 (새 항목, 2026-12-03) | **결정됨 — A10(사용자 결정 2026-12-06: "로그 형식은 가능한 표준 형식을 모두 넣는다").** 파서 정의는 봉투(`none`·`syslog_rfc5424`·`syslog_rfc3164`·`syslog` 자동) + 본문(`delimited`(RFC 4180 따옴표)·`leef`(1.0·2.0)·`cef`·`kv`·`json`) 두 층이다. 전부 byte 단위·이벤트당 할당 0으로 ingest Go·Java에 같은 결과로 구현했다(형식 골든 `schema/golden/formats`). §9-4의 "본문 종류는 구분자 분할과 LEEF 둘뿐"은 이 결정으로 바뀐다 | [A10](../plan/tasks/A10.md) |

남은 미결정: **없다**(2026-12-06, A9에서 1의 확장 이름·3의 확정·10을 정했다). 사람이 2026-12-06에 상태를 "승인"으로 올렸다.

## 미결정 (원래 질문, 기록용)

1. **자체 확장의 uid.** (가) OCSF 레지스트리에 벤더 확장 uid를 등록한다(984~999 중 남은 값, 공개 PR 필요), (나) 등록하지 않고 내부 전용 값을 쓰고 OCSF로는 내보내지 않는다. 확장 클래스의 `class_uid` 계산 규칙은 OCSF 문서에서 **확인 필요**. 확장 이름도 정해야 한다(제품명 금지, ADR-0008).
2. **`class_uid`·`category_uid`를 레코드마다 저장할지.** 대부분 `module_id`로 정해진다. (가) 기본안: 다른 공통 필드처럼 ingest가 레코드에 담는다(`category`와 같은 방식), (나) 저장하지 않고 `module_id` 사전으로 유도한다(레코드가 작아지지만 저장소·질의가 유도 규칙을 알아야 한다). I2 측정 뒤 다시 볼 수 있다.
3. **`action` → `action_id`/`disposition_id` 대응표.** `detect`, `rate_limit`, `redirect` 등은 OCSF 값과 1:1이 아니다. A6이 초안을 내고 사람이 확정한다.
4. **OCSF 스키마 라이선스**를 확인한 뒤 스냅샷을 저장소에 넣는다. 넣을 수 없으면 빌드 시 내려받지 않고(오프라인 빌드) 필요한 부분만 생성기 입력으로 정리하는 방법을 정한다.
5. **OCSF JSON 수신(HTTP)** 을 단계 1에 넣을지 단계 2로 미룰지. spec 변경이 필요하다.
6. **레코드에 사용자 매핑 버전 기록.** `schema_version`(uint32 하나)은 콘텐츠 팩 버전이다. 사용자 매핑 버전을 (가) `schema_version`과 합친 하나의 전역 리비전으로 쓸지, (나) Journal 헤더에 필드를 더할지(spec 변경) 정해야 한다.
7. **사용자 등록 번호 범위.** `module_id`·`field_id`의 사용자 범위 경계(기본안 10억 이상), 모듈당 블록 크기, SaaS에서 번호를 테넌트별로 둘지 전역으로 둘지. 콘텐츠 팩이 나중에 같은 로그를 공식 지원하게 되면 사용자 매핑과 어느 쪽을 쓸지(이관 규칙)도 함께 정한다.
8. **미등록 로그 대기열.** 지금은 `unknown_module`로 거절해 격리 큐에 넣는다(schema/parsers/parse-rules.json). 등록 화면의 샘플 원천으로 쓰려면 정해야 한다: 원본을 그대로 보존할지(크기 상한·잘림 표시), 보관 상한(건수·용량·기간)과 넘칠 때 버리는 순서, 테넌트·사이트·장비별 분리와 조회 권한, 민감정보가 든 원본을 화면에 보여 줄 때의 가림 처리.
9. **자동 제안 방식.** (가) 규칙 기반(이름·별칭·타입·example 모양·description 키워드, A7과 같은 엔진, 결정적), (나) AI 보조(S9)를 규칙 결과 위에 얹기. AI를 쓰면 원본 로그가 어디로 나가는지(온프레미스·외부 모델), 결과의 재현성, 확신도 표시를 정해야 한다. 또 빌드 시 생성 코드를 실행 중 컴파일 표로 완전히 대체할지(§9-2)도 여기서 함께 본다.
10. (2026-12-03 추가) **사용자 등록 파서 형식에 kv·CEF를 넣을지.** 위 결정 표 10 참고(J5 D11).
