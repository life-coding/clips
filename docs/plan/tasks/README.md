# 작업 문서

에이전트에게 주는 작업 단위 문서다. 파일명: `<ID>.md` (예: `F4.md`, `A1.md`, `C1.md`).
ID 접두어는 docs/plan.md의 흐름 기호를 따른다.

## 상태

| ID | 제목 | 흐름 | 브랜치 | 상태 |
|---|---|---|---|---|
| F1 | 문서·스키마 커밋 | 기반 | develop | 완료 |
| F2 | 에이전트 작업 규칙 | 기반 | develop | 완료 |
| F3 | 저장소 골격 | 기반 | develop | 완료 |
| [F4](F4.md) | 공통 계약 v0 | 기반 | `feat/spec-contracts-v0` | 완료 |
| [F5](F5.md) | 개발 인프라 (compose + paseo.json) | 기반 | `feat/deploy-dev-infra` | 완료 |
| [F6](F6.md) | CI 기본 | 기반 | `feat/ci-basic` | 완료 |
| F7 | Paseo 설정 | 기반 | – | 프로젝트·lead 워크스페이스 등록 완료. `paseo.json`은 F5에 포함 |
| [F8](F8.md) | 정적 분석과 비밀정보 스캔 (CI) | 기반 | `feat/ci-static-analysis` | 대기 |
| [A1](A1.md) | 스키마 레지스트리 v0 | A. schema | `feat/schema-registry` | 진행 중 |
| [B1](B1.md) | loggen과 bench 골격 | B. tools | `feat/tools-loggen` | 진행 중 |
| [C1](C1.md) | Journal v0 | C. journal | `feat/journal-core` | 진행 중 |
| [H1](H1.md) | 검색 DSL과 검색·통계 API v0 | H. server-query | `feat/server-query-dsl` | 진행 중 |
| [J1](J1.md) | PoC 콘솔 (모니터링·검색·통계 화면) | J. poc-console | `feat/web-poc-console` | 진행 중 |

## 진행 순서

1. **F4를 먼저 병합한다.** A·B·C·H가 모두 `spec/`을 기준으로 움직인다. F4 계약은 사람이 검토·승인한다.
2. F5, F6은 F4와 **병행**해도 된다 (담당 디렉터리가 겹치지 않는다).
3. F4 병합 후 **A·B·C·H 4개만** 동시에 시작한다. A·C의 v0가 나오면 D·E·F·G를 추가한다 (docs/plan.md §4).
4. J(콘솔)는 명세 기반 목 서버로 개발하므로 F4 직후 아무 때나 끼워 넣는다. 다른 흐름을 기다리지 않는다.

## 아직 쓰지 않은 작업 문서

D·E·F·G·I는 A·C의 v0가 나온 뒤에 쓴다. 쓸 때 다음을 빠뜨리지 않는다.

- **D·E(ingest), C(journal), F·G(store)는 `GET /internal/metrics`로 지표를 노출한다.** 형식은 `spec/openapi/ops-metrics.yaml`. 이게 없으면 콘솔(J)의 모니터링 화면이 빈 화면이 된다
- **F·G는 `QueryEngine` 구현을 이름(`clickhouse`, `lucene`)으로 등록한다.** H가 요청의 `engine`으로 고르고, `took_ms`·`scanned_rows`를 채워 돌려준다
- I(bench)와 J(콘솔)는 **같은 API**를 쓴다. 측정 경로를 두 벌 만들지 않는다

## 담당 디렉터리가 겹치는 지점

| 지점 | 흐름 | 처리 |
|---|---|---|
| `tools/go.mod` | B(loggen·logsink·bench), C(journal-cli) | 서로 다른 하위 디렉터리만 만든다. `origin/develop`에 자주 rebase |
| `settings.gradle.kts` | F6(architecture-test), H(등록된 모듈 사용) | F6만 모듈을 추가한다 |
| `schema/ddl` | A(스키마), F(ClickHouse DDL) | F가 추가한다. A는 만들지 않는다 |
| `spec/` | 전부 | **F4만** 수정한다. 다른 흐름은 변경이 필요하면 멈추고 별도 PR을 제안한다 |
| `web/` | J만 | 단계 2의 web 흐름이 이어받는다 |

## 템플릿

```markdown
# <ID>: <제목>

- 흐름: <A~I 또는 기반>
- 브랜치: feat/<흐름>-<작업>
- 상태: 대기 | 진행 중 | 검토 중 | 완료
- 선행: <ID 목록>

## 목표
무엇을 왜 하는가.

## 담당 디렉터리
이 목록 밖은 수정하지 않는다.
- `...`

## 입력
- 참조 문서: ADR-NNNN, docs/architecture.md §x.y
- 참조 계약: spec/...

## 산출물
- ...

## 완료 기준
실행해서 통과해야 하는 명령과 확인 항목.
- [ ] `./gradlew :<module>:test`
- [ ] ...

## 범위 밖
- ...

## 결과 (작업자가 작성)
- 측정치, 남은 문제, 결정 필요 사항
```
