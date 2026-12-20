# services/server/data-query

검색 DSL → IR → `QueryEngine`. 흐름 H, 작업 [H1](../../docs/plan/tasks/H1.md).

이 모듈에는 **ClickHouse·Lucene·SQL 개념이 없다.** 저장소를 같은 조건으로 비교하려면
DSL과 IR이 저장소를 모른 채 서 있어야 한다 (ADR-0001, `spec/interfaces/query-engine.md`).
제품 코드에 외부 의존성이 없고, IR을 읽고 쓰는 데 필요한 만큼의 JSON 구현만 모듈 안에 둔다.

| 패키지 | 내용 |
|---|---|
| `dev.clipsplatform.data.query` | `QueryEngine`, `QueryExecutor`, `QueryLimits`, 실행 결과 |
| `.dsl` | 검색 DSL 파서 (손으로 쓴 재귀 하강) |
| `.ir` | `spec/ir/`의 IR을 옮긴 모델과 읽기·쓰기 |
| `.fields` | 필드 이름·타입의 출처 (A 흐름이 소유할 자리) |
| `.catalog` | 표시용 코드값 사전·검색 프리셋 (H3, §6) |
| `.memory` | `InMemoryQueryEngine` — 의미 규칙의 기준 구현. 원천 `attacks`의 공격 행은 `MemoryAttacks`가 레코드에서 만든다(H15) |
| `.source` | IR 원천(`spec/ir/sources.json`)의 이름 공간 — `AttackSource`(원천 `attacks`, H15) |
| `.json` | 최소 JSON 트리 |

---

## 1. 검색 DSL

**문법 계약은 [spec/dsl/README.md](../../../spec/dsl/README.md)(v1, S17)다** — 문법, 값과 타입, 문자열 부분 일치·무늬(`ends_with`·`wildcard`·`regex`,
`:` 뒤 짧은 표기, `field ~ /…/`), 이스케이프, 상한, 오류 유형과 열, v0 차이, Lucene 대조. v0(H1)의 이 절 내용은 그리로 옮겼다(S17 결정 1).
목 서버(`web/mock-server/src/dsl.ts`)와 콘솔 검색창도 같은 문서를 따른다.

구현 메모:

| 곳 | 내용 |
|---|---|
| `DslLexer` | 손으로 쓴 렉서(정규식 없음). `~`는 구분자이고 바로 뒤의 `/…/`만 정규식 글로 읽는다(다른 자리의 `/`는 맨 낱말 글자 — URL 경로). 따옴표·정규식 글은 푼 글자마다 원문 열을 들고 다닌다(`DslToken.charColumns`) |
| `DslParser` | 재귀 하강. 좌변 필드 타입으로 우변을 읽는다(`field-index.json`의 `types` 순서). 무늬는 IR 검사기와 같은 `TextPattern`으로 검사하고 오류 위치(코드 포인트)를 DSL 열로 되짚는다. 무늬 노드 ≤ 8 |
| 골든 | `src/test/resources/golden/filter/*.dsl` → `.json`(IR), `golden/error/*.dsl` → `.error.json`(유형·줄·열·이유 일부). `DslGoldenTest` |

---

## 2. 입력 상한 (미결정 I6의 결정)

DSL 파서는 **신뢰 경계**다 (docs/coding-rules.md §3.1). 상한은 `QueryLimits`에 있고
**끄는 값이 없다** — 모든 값이 0보다 커야 하고 생성 시 검사한다.

| 상한 | 기본값 | 근거 |
|---|---|---|
| `maxDslLength` | 8192자 | `spec/openapi/data-query.yaml`의 `dsl` `maxLength`와 같게 둔다. 명세보다 크게 잡으면 명세를 통과한 요청이 파서에서 터진다 |
| `maxFilterDepth` | 32단 | 사람이 쓰는 조건은 괄호를 몇 겹 쓰더라도 깊이가 한 자릿수다(가장 복잡한 예제 q05가 3단). 32는 한참 넉넉하면서 재귀 하강 파서와 재귀적 필터 평가가 기본 스택에서 안전한 값이다. 걸리는 입력은 기계가 만든 것이다 |
| `maxFilterNodes` | 1024개 | IR 스키마가 `and`·`or`의 자식을 256개까지, `in.values`를 4096개까지 허용한다. `in`을 쓰면 값 4096개가 노드 하나다. 노드 1024개는 "조건을 1024개 OR로 늘어놓은" 질의이고 그런 질의는 `in`으로 써야 한다 |
| 요청 본문 | 1MiB | 파싱 비용을 묶는다. 사람이 쓴 질의와 모든 예제 IR이 한참 아래다 (`JsonRequests`) |
| JSON 중첩 | 200단 | 역직렬화 폭탄 방지 (`JsonParser`) |

괄호를 수천 개 중첩한 입력은 스택을 넘기기 전에 `query-too-complex`로 거절된다
(`DslParserLimitsTest`, `SearchApiTest`가 증명한다).

---

## 3. 실행 강제 사항

`QueryExecutor`가 엔진에 닿는 **유일한 경로**다. 순서를 고정한다:
엔진 선택 → IR 의미 검증 → `ExecutionContext` 생성 → 실행 → 상한 적용.

| # | 강제 사항 | 어디서 |
|---|---|---|
| 1 | **테넌트 필터 주입.** IR에 테넌트를 담을 자리가 없고(`spec/ir`의 루트가 `additionalProperties: false`), `ExecutionContext`를 만드는 곳이 `QueryExecutor` 한 곳이다 | `QueryExecutor.context` |
| 2 | 엔진 인스턴스를 등록부 밖으로 내주지 않는다. 테넌트 주입을 우회할 경로를 구조적으로 없앤다 | `QueryEngineRegistry` |
| 3 | **시간 범위 필수.** 스키마가 막고 엔진도 확인한다 | `IrReader`, 엔진 |
| 4 | 행 수 상한. 넘으면 읽기를 멈추고 `truncated`로 알린다. 조용히 자르지 않는다 | `QueryExecutor.LimitedRowSink` |
| 5 | 스캔 상한 초과는 **거절한다.** 부분 결과를 성공으로 돌려주지 않는다 | 엔진 |
| 6 | 질의가 상한을 **올릴 수 없다.** 시간 상한은 설정값과 요청값 중 짧은 쪽이다 | `QueryLimits`, `ExecutionOptions` |
| 7 | **필드별 미지원은 실행 전에 거절한다** (S3, query-engine.md §5.6). 정렬 키(생략 시 기본 `event_time`)·차원·지표 필드를 `Capabilities.unsupportedFieldUses`와 대조해 `unsupported-capability`(422). 별칭을 쓰면 원 필드 이름으로도 본다. 빈 맵은 아무것도 막지 않는다(§5.9) | `QueryValidator.requireFieldUse` |

---

## 4. Q1~Q12 v0 지원 여부

질의 세트의 출처는 docs/architecture.md §13.1이다. "v0 DSL"은 §1의 문법을 뜻한다.
표의 질의는 모두 `QuerySetCoverageTest`가 **DSL → IR → `InMemoryQueryEngine` 실행까지** 돌린다.

| ID | 유형 | v0 DSL로 표현 가능 | 비고 |
|---|---|---|---|
| Q1 | 최근 로그 목록 | ✅ | 조건 없음 + 정렬 + 커서 페이징. 필터가 비어 있어도 된다 |
| Q2 | 필드 일치 | ✅ | `action = deny AND dst_port = 445`. 총 건수는 별도 건수 질의다 |
| Q3 | 특정 IP 장기 이력 | ✅ | `src_ip = x OR dst_ip = x`. CIDR 대역은 v0에 없다 (미결정 I1) |
| Q4 | 부분 일치 | ✅ | `url : *login*`. 접미어(`*login` → `ends_with`)·중간(`lo*in` → `wildcard`)도 v1부터 된다(spec/dsl §3.1) |
| Q5 | 복합 조건 | ✅ | 장비 + 정책 + 국가 + 심각도 + 필드 존재 + 부정 |
| Q6 | 대량 내보내기 | ⚠️ **부분** | 질의와 투영, 스트리밍 응답 구조는 있다. **CSV·Excel 포맷은 H1 범위 밖**이고 전송 형식이 미결정이다 (query-engine.md Q4) |
| Q7 | Top-N | ✅ | `top_n`. DSL은 필터만 담고 집계는 IR 노드로 보낸다 |
| Q8 | 시계열 | ✅ | `time_series`. 빈 버킷은 행으로 오지 않는다 — 0으로 채우는 일은 화면이 한다 |
| Q9 | 다차원 통계 | ✅ | `group_by` 차원 4개까지 |
| Q10 | 고유값 개수 | ✅ | `distinct_count`. 기준 구현은 정확히 센다 |
| Q11 | 대시보드 동시 부하 | ⚠️ **부분** | 위젯 하나하나의 질의는 표현된다. **동시 부하 측정 자체는 bench(I)의 몫**이고 이 모듈의 범위가 아니다 |
| Q12 | 세션 추적 | ⚠️ **부분** | `session_id`로 모아 시간순으로 보는 것은 된다. **장비 간 결합(JOIN)은 IR에 없다** — v0는 단일 질의만 표현한다 |

엔진별 지원 여부(ClickHouse·Lucene)는 **F·G 흐름이 각자 적는다.** 미지원이면
`capabilities()`의 어느 항목 때문인지 함께 적는다 (`spec/interfaces/query-engine.md` §5).

---

## 5. 기준 구현 (`InMemoryQueryEngine`)

`spec/ir/README.md` §3의 **의미 규칙의 기준**이다. ClickHouse·Lucene 구현이 여기와 다른 결과를
내면 그 구현이 틀린 것이다. 성능은 목표가 아니고 **정답을 내는 것**이 목표다.

`spec/ir/examples/`의 예제 16개가 모두 이 엔진에서 실행된다 (`SpecExamplesTest`).

### 5.1 같은 결과를 내려면 — 문자열 비교와 `dev.*` 이름 (H5, H7)

엔진 구현자(F9 ClickHouse, G1 Lucene)를 위한 요약이다. 기준은 `fields.StringEquality`(공개, 엔진들이 같이 쓴다)·`MemoryFilter`·`MemoryValue`이고
테스트는 `CollationTest`다. 규칙의 출처는 `field-index.json`의 `collation`·`normalize`(A5, schema/README.md §8)다.

| 연산 | 규칙 |
|---|---|
| `eq`·`in` | 필드의 `collation`을 따른다. `ci`면 양쪽을 `String.toLowerCase(Locale.ROOT)`로 접어 비교, `cs`면 그대로 비교 |
| `ne` | "값이 있고 `eq`가 아니다"(spec/ir §3.2). 그래서 **같은 collation**을 쓴다 |
| `normalize: upper_ascii` | 비교 전에 **저장된 값과 리터럴 양쪽**을 ASCII `a`~`z`만 대문자로 올린다. 저장 경로가 정규화를 빠뜨린 값(`cn`)도 `CN`으로 찾힌다 |
| 목록 필드(`string[]`) | 원소 하나라도 필드 collation으로 같으면 참. `ne`는 어느 원소도 같지 않을 때 참 |
| `contains`·`starts_with` | collation이 아니라 **노드의 `case_sensitive`**(기본 false)를 따른다. `cs` 필드(`session_id`)도 기본은 구분 없음이다 |
| `lt`~`gte`·`range`(문자열) | **비교 키**(`StringEquality.key`)를 **코드 포인트 순서**(= UTF-8 바이트 순서, `StringEquality.codePointCompare`)로 비교한다(spec/ir §3.15, H7). `String.compareTo`(UTF-16 순서)가 아니다 |
| 집계 차원(`top_n`·`group_by`·`time_series.group_by`) | 비교 키가 같은 값을 한 행으로 묶는다(§3.16). 대표값 = 그룹에 속한 값을 정규화한 것 중 코드 포인트 최소(§3.17, `Allow`·`allow` → `Allow`). 범위는 표(`top_n`·`group_by`)는 결과 행, `time_series`는 **계열**(모든 버킷에 같은 철자, spec/ir §3.1). 묶은 뒤 정렬·`limit`. 차원 정렬은 대표값의 코드 포인트 순서 |
| `distinct_count`(집계·지표) | 서로 다른 비교 키의 수(§3.18) |
| 검색 `sort` | collation을 따르지 않는다. 원래 값의 코드 포인트 순서(§3.19) |
| `n/a` 필드의 문자열 값, 레지스트리에 없는 이름 | 값 타입의 기본값: `string`·`string[]` → `ci`, `country` → `cs` + `upper_ascii` (schema/types.json) |

현재 쓰이는 값: `string` 기본 `ci`, 식별자 `session_id`·`attack_id`(카테고리) `cs`, `country` `cs` + `upper_ascii`.
**질의 이름마다 따로다** — 공통 `device_id`(int64)는 `n/a`지만 장비 칸 `dev.device_id`(장비가 보낸 문자열)는 `ci`다.

엔진별로 주의할 점:

- **ClickHouse:** `ci`를 `lowerUTF8(col) = lowerUTF8(?)`로 옮기면 Java의 `toLowerCase(Locale.ROOT)`와 ASCII 밖
  일부 글자(특수 대소문자 규칙)에서 갈릴 수 있다. ASCII 범위는 같다.
- **Lucene:** `ci` 필드의 `eq`는 색인 시 소문자 키워드를 따로 두거나(정규화된 사본) 질의 쪽을 접어야 한다.
  `cs` 필드는 지금처럼 원래 값 그대로다.
- **기준 엔진의 생성자:** `new InMemoryQueryEngine(records)`·`(name, records)`는 `SchemaFieldRegistry.load()`의
  규칙을 쓴다. 다른 레지스트리는 `(name, records, fields)`로 준다.

**`dev.*` 이름.** 공통·카테고리·Journal 최상위 이름과 겹치던 장비 칸은 `dev.<원래 이름>`이라는 **별도 장비 고유
필드**다(schema/README.md §4). 레지스트리는 `modules`를 장비 고유 필드에서만 받고, 공통·카테고리 항목에
`modules`가 있으면(A5 이전 생성물) 시작 시 실패한다. 그래서 `module_id`·`device_type` 범위 필터가 카테고리
필드에 다른 카테고리의 장비 모듈을 섞지 않는다(예: traffic 모듈 범위에 threat 필드 `direction`이 들지 않고
`dev.direction`이 든다). 레코드에도 장비 값은 `dev.<이름>` 키로 담는다.

---

## 6. 사전·검색 프리셋 (H3)

`DisplayDictionaries`·`SearchPresets`가 A3 생성물(`gen/json/dictionaries.json`·`gen/json/search-presets.json`)을
**기동 때 한 번** 읽어 불변으로 들고 있다. 요청마다 JSON을 파싱하지 않는다. 사전 항목은 생성물 그대로 들고 있고
(server는 내용을 만들거나 고치지 않는다), 모양이 spec `Dictionary`와 다르면 기동 때 실패한다.
이 패키지에 카테고리·장비·모듈 이름은 하나도 없다 (ADR-0009). 축 이름 `category`·`device_type`·`module_id`는 spec의 파라미터·사전 이름이다.

고르는 규칙 (`SearchPresets.select`, spec `GET /api/v1/logs/presets`):

1. 후보를 `module_id` → `category` → `device_type` → 공통 순으로 세운다. 범위 값이 없거나 그 값의 프리셋이 없으면 그 단계는 건너뛴다.
2. `module_id`만 있고 `category`가 없으면 `module_id` 사전 항목의 `category`로 채운다(`null`이면 채우지 않는다). 둘 다 있으면 준 `category`를 쓴다.
3. **항목마다** 처음으로 정의한 후보를 쓴다. 생략은 "넓은 범위를 따른다", `histogram_split: null`은 "분할하지 않는다"를 정의한 것이다.
4. 공통 프리셋은 세 항목을 다 정의해야 한다 — 아니면 기동 때 실패한다.

| 경우 | 동작 |
|---|---|
| 사전에 없는 `device_type`·`module_id` | `FieldScopeException(UNKNOWN_CODE)` → API가 400 |
| 모르는 `category` | 같음. 카테고리에는 표시용 사전이 없어서 "사전에 있는 카테고리"를 `module_id` 사전 항목의 `category` 값 ∪ 프리셋의 카테고리 키로 본다 |
| 사전에 있지만 프리셋이 없는 값 | 오류가 아니다. 다음 단계로 넘어간다 |
| 프리셋이 가리키는 필드가 레지스트리에 없거나 별칭 | 만들 때 빼고 경고 로그를 한 번 남긴다. `histogram_split`이면 "분할하지 않음"이 되고 출처 단계는 그대로다 |
| 프리셋 범위 키가 사전에 없다 | 기동 때 실패한다(고를 수 없는 프리셋) |
| 사전·프리셋·필드 레지스트리의 `schema_version`이 다르다 | `load()`가 실패한다(클래스패스가 섞였다) |

버전 태그(`listTag`, `tagOf`, `SelectedPreset.tag`)는 HTTP `ETag`의 원천이다. 내용 해시가 아니라 버전에서 만들고
`schema_version`을 섞는다. 규칙은 [app-visibility-search README §1.3](../app-visibility-search/README.md#13-사전프리셋-h3).

경우별 테스트는 `SearchPresetsTest`(작은 가짜 콘텐츠: 모듈만, 카테고리만, 장비 유형만, 셋 다, 항목별로 출처가 갈리는 경우)와
`DisplayDictionariesTest`에 있다. 두 테스트 모두 실제 생성물로도 한 번씩 돈다.

---

## 7. 명령

```bash
./gradlew :services:server:data-query:test
./gradlew :services:server:data-query:build   # SpotBugs + -Werror 포함
```
