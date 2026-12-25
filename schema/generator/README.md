# schema/generator

스키마 코드 생성기 (Java). 흐름 A. 생성 방법·규칙은 [schema/README.md](../README.md)에 있다.

## 매핑 초안 도구 (작업 A7)

`log-schema.json`의 모듈마다 **매핑 초안**과 사람이 검토할 **보고서**를 만든다. 도구는 초안만 만든다 — **확정은 사람이 한다**
([ADR-0011](../../docs/adr/0011-ocsf-conformance.md) §5). 작업 문서: [docs/plan/tasks/A7.md](../../docs/plan/tasks/A7.md).

```bash
./gradlew :schema:generator:mappingDraft        # schema/model/mappings-draft/<모듈>.json + REPORT.md를 다시 만든다
./gradlew :schema:generator:mappingDraftCheck   # 커밋된 초안·보고서가 지금 콘텐츠로 만든 것과 바이트 단위로 같은지 본다
./gradlew :schema:generator:test :schema:suggest:test   # 결정성·입력 상한·PoC 일치율 하한(생성기) + 엔진 규칙(제안 모듈)
```

규칙 기반이고 결정적이다(같은 입력 → 같은 바이트). 네트워크·LLM을 부르지 않는다.

### 무엇을 만드는가

| 파일 | 내용 |
|---|---|
| `schema/model/mappings-draft/<모듈>.json` | 모듈 하나의 초안. `category`·`ocsf`(class_uid·activity_id 후보와 근거), `mapping_preview`(확정 매핑과 같은 모양의 `common`·`category_fields` 줄), `fields`(칸마다 처리·대상·OCSF 경로·변환·확신도·근거) |
| `schema/model/mappings-draft/REPORT.md` | 검토 보고서: 요약, **정답 대조(확정 매핑과의 일치율)**, 모듈별 매핑률, 승격 후보(여러 모듈에 나오는 칸, ADR-0011 §5 ②), 타입이 어긋나는 후보, unmapped 목록 |

- 처리: `promote`(기존 공통·카테고리 필드로) · `path_only`(장비 칸으로 두고 OCSF 경로만) · `unmapped`(`unmapped.<이름>`).
- 확신도: `high`(이름·별칭이 그대로 맞다) · `medium`(규칙·정규화 이름·키워드+example 모양) · `low`(뜻을 확인하지 못했다 — 검토 우선).
- 생성기(`generate`)는 `mappings-draft/`를 읽지 않는다. 초안은 빌드에 영향이 없다.
- 초안과 보고서는 **커밋한다.** 사람이 diff로 검토하고, 묶음별 확정 PR이 같은 초안에서 출발하게 하려는 것이다.
  다만 콘텐츠가 바뀌어도 자동으로 다시 만들지 않는다 — 보고서 머리의 `schema_version`이 기준이고, 검토를 시작할 때
  `mappingDraft`로 다시 만든다. 낡았는지는 `mappingDraftCheck`로 본다.

### 검토해서 확정하는 법

1. `REPORT.md` §3에서 모듈을 고르고 `<모듈>.json`의 `mapping_preview`를 `schema/model/mappings/<모듈>.json`의 출발점으로 쓴다.
2. `dict` 줄의 `table`은 비어 있다 — 사전을 사람이 정한다. `time` 줄의 `format`이 비면 형식을 정한다.
3. `confidence: low`와 `REPORT.md` §2의 "어긋난 칸"·§5 "타입 어긋남"을 먼저 본다.
4. `registry.json`의 `poc_modules`에 넣고 `./gradlew :schema:generator:generate`로 생성물을 다시 만든다(schema/README.md §2).

### 제안 엔진 — 화면에서도 같은 엔진

제안 로직은 공유 모듈 **`:schema:suggest`**(`schema/suggest/`, 패키지 `dev.clipsplatform.data.schema.suggest`)에 있고, 일괄 도구
(`MappingDraftMain`, 이 모듈의 `dev.clipsplatform.schema.suggest`)는 그 위의 얇은 명령이다. 로그 등록 화면(ADR-0011 §9, server
`data-ingest-config`)도 같은 모듈을 쓴다 — 패키지가 데이터 계층이라 server의 패키지 규칙(ADR-0008, architecture-test)을 지킨다(J44에서 옮김).
엔진이 읽는 콘텐츠 해석기(`Content`·`Model`·`ModelField`·`StandardType`·`TypeTable`·`OcsfSchema`·`SourceSchema`)도 같은 모듈의
`content` 패키지에 있고 생성기도 그것을 쓴다. 자세한 것은 [schema/suggest/README.md](../suggest/README.md).

```java
SuggestionKnowledge knowledge = SuggestionKnowledge.load(schemaDir);          // 또는 SuggestionKnowledge.of(model, ocsf, SuggestRules.loadDefault())
MappingSuggester suggester = new MappingSuggester(knowledge);                 // 불변, 스레드 안전
ModuleSuggestion s = suggester.suggest(new ModuleInput(key, logName, device, List.of(
        new FieldInput(0, "sip", "", "", "", Optional.empty(), "", Optional.of("192.0.2.10")))));  // 타입 없이 샘플 값만 있어도 된다
```

- 입력: 칸 정보(이름·타입·description·example 또는 샘플 값), 공통 모델(`schema/model/`), OCSF 스냅샷(`schema/ocsf/`), 규칙.
- 출력: 모듈의 카테고리·class_uid·activity_id 후보와 칸별 후보·확신도·근거(`ModuleSuggestion`).
- **규칙**은 엔진 코드가 아니라 `schema/suggest/src/main/resources/dev/clipsplatform/data/schema/suggest/suggest-rules.json`(클래스패스 리소스)에 있다.
  이름 동의어, 이름 규칙, description 키워드 + example 모양, OCSF 경로 규칙, 카테고리·클래스·활동 규칙. 장비 지식은 여기에만 둔다(ADR-0009).
  규칙을 고치면 `mappingDraft`로 다시 만들고 `REPORT.md` §2의 일치율이 떨어지지 않았는지 본다(테스트가 PoC 10개 하한 90%를 지킨다).
- **입력은 적대적이다**(docs/coding-rules.md §3.1): 원천 파일 16 MiB, 모듈 2,000개, 모듈당 칸 1,000개(장비 field_id 블록 크기),
  이름 128자, 설명·example 4,096자 상한을 넘으면 거절한다. JSON은 깊이 32단·문자열 64 KiB 상한으로 읽는다. 출력 파일 이름은 검사한
  모듈 키로만 만들고 출력 디렉터리 밖을 가리키면 거절한다. 보고서는 원천 값을 이스케이프해 표가 깨지지 않는다.
- AI 보조(S9)는 ADR-0011 미결정 9의 결정대로 이 엔진 위에 나중에 얹는다.
