# schema/suggest

매핑 제안 엔진(작업 A7) — 공유 모듈 `:schema:suggest`. 패키지 `dev.clipsplatform.data.schema.suggest`.

칸 정보(이름·타입·description·example 또는 샘플 값) + 공통 모델(`schema/model/`) + OCSF 스냅샷(`schema/ocsf/`) + 규칙
(`suggest-rules.json`)으로 칸마다 후보·확신도·근거를 낸다. 규칙 기반·결정적이고 네트워크·LLM을 부르지 않는다.

| 쓰는 곳 | 무엇 |
|---|---|
| `schema:generator` `mappingDraft`·`mappingDraftCheck` | 130개 모듈 매핑 초안·검토 보고서(사용법은 [schema/generator/README.md](../generator/README.md) "매핑 초안 도구") |
| server `data-ingest-config` | 로그 등록 화면의 자동 매핑 제안(`POST /api/v1/ingest/suggestion`·`sample-suggestion`, 작업 J44) |

제안 엔진은 **하나**다(log-onboarding-ops.md LO-R7·LO-D18). 그래서 server가 기댈 수 있게 생성기에서 떼어 냈다(J44):
패키지가 데이터 계층이라 server 패키지 규칙(ADR-0008, `services/server/architecture-test`)을 지키고, 생성기(Go·Java 코드
생성기)가 server 런타임에 딸려 가지 않는다. 계층은 ADR-0001 ② 데이터 플랫폼("스키마")이다.

## 구성

| 패키지 | 내용 |
|---|---|
| `dev.clipsplatform.data.schema.suggest` | 엔진(`MappingSuggester`), 지식(`SuggestionKnowledge`), 입출력 record(`ModuleInput`·`FieldInput`·`ModuleSuggestion`·`FieldSuggestion`), 규칙(`SuggestRules`), 입력 상한(`InputLimits`), 상한 있는 JSON(`BoundedJson`) |
| `dev.clipsplatform.data.schema.suggest.content` | 콘텐츠 해석기: `Content`·`Model`·`ModelField`·`StandardType`·`TypeTable`·`OcsfSchema`·`SourceSchema`. 생성기도 이것으로 콘텐츠를 읽는다 |
| 리소스 `dev/clipsplatform/data/schema/suggest/suggest-rules.json` | 이름 동의어·이름 규칙(CEF·LEEF 표준 짧은 키 포함)·키워드·OCSF 경로·카테고리·클래스·활동 규칙. 장비 지식은 여기에만 둔다(ADR-0009) |

규칙을 고치면 `./gradlew :schema:generator:mappingDraft`로 초안을 다시 만들고 보고서(§2) 일치율이 떨어지지 않았는지 본다.

```bash
./gradlew :schema:suggest:test                  # 엔진 규칙
./gradlew :schema:generator:mappingDraftCheck   # 커밋된 초안·보고서가 지금 엔진·규칙과 바이트 단위로 같은가
```

입력은 적대적이다(docs/coding-rules.md §3.1) — 상한은 `InputLimits`, JSON은 깊이 32단·문자열 64 KiB(`BoundedJson`).
