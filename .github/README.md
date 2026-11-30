# .github — CI와 PR 틀

작업 문서: [docs/plan/tasks/F6.md](../docs/plan/tasks/F6.md)

`develop`·`main`으로 올라오는 PR에서 빌드·단위 테스트·vet·아키텍처 규칙 검사가 자동으로 돈다.
병렬로 일하는 흐름이 많아 사람 리뷰 전에 기계가 걸러야 한다(AGENTS.md §3, §9).

| 파일 | 내용 |
|---|---|
| `workflows/ci.yml` | CI 워크플로 |
| `scripts/check-tool-versions.sh` | 도구 버전이 `mise.toml`과 어긋나면 실패하는 검사 |
| `pull_request_template.md` | PR 본문 틀 (AGENTS.md §7) |

## 잡

| 잡 | 명령 | 범위 |
|---|---|---|
| `java` | `./gradlew build` | Gradle 전체 모듈 빌드 + 단위 테스트 |
| `go` | `go build` / `go test` / `go vet` | `go.work`의 모듈 (`journal/go`, `ingest/go`, `tools`) |
| `arch` | `./gradlew :server:architecture-test:test` | 계층 의존·패키지 이름 규칙 ([server/architecture-test](../server/architecture-test/README.md)) |

- 트리거: `pull_request`(대상 `develop`, `main`), `push`(`develop`)
- 같은 PR의 이전 실행은 취소한다(`concurrency`, `cancel-in-progress`)
- **단위 테스트만** 돈다. 네트워크·외부 서비스(ClickHouse, PostgreSQL)가 필요한 테스트는 돌리지 않는다(AGENTS.md §6)

### 아직 없는 잡

- **`web` (흐름 J, 단계 1):** `web/`이 들어오면 pnpm + Vite + TypeScript 잡을 추가한다.
  들어갈 자리와 함께 해야 할 일(`mise.toml`에 node·pnpm 추가, 버전 검사 확장, pnpm 캐시)은
  `workflows/ci.yml` 끝의 주석에 적어 두었다.
- **통합·E2E·성능 테스트, 릴리스·패키징, 컨테이너 이미지:** F6 범위 밖. 단계 2 qa·deploy 흐름에서 한다.
- **커버리지 기준, 정적 분석 도구:** 별도 작업으로 제안한다.

## 도구 버전의 단일 출처

버전은 [`mise.toml`](../mise.toml)에만 적는다. 워크플로는 `jdx/mise-action`으로 `mise.toml`을 읽어
설치하므로 `java-version`·`go-version` 같은 값을 워크플로에 적지 않는다.

`scripts/check-tool-versions.sh`가 세 잡의 첫 단계에서 돌아 다음이 어긋나면 실패한다.

1. `gradle/wrapper/gradle-wrapper.properties`의 배포본 ↔ `mise.toml`의 `gradle`
2. `go.work`의 `go` 지시문 ↔ `mise.toml`의 `go`
3. `workflows/ci.yml`에 도구 버전이 직접 적혀 있는지

로컬에서도 같은 명령으로 돌린다.

```bash
.github/scripts/check-tool-versions.sh
```

## 워크플로를 고칠 때

```bash
actionlint                                   # 설치되어 있으면
docker run --rm -v "$(pwd):/repo" --workdir /repo rhysd/actionlint:latest -color
```

## 저장소 관리자에게 필요한 설정

CI 파일만으로는 할 수 없다(권한 필요). F6 범위 밖이며, 다음을 요청한다.

- `develop`·`main` 브랜치 보호: 직접 push 금지, PR 필수
- 필수 상태 검사(required status checks)에 `java`, `go`, `arch` 등록
- 머지 전 `origin/develop` 최신 상태 요구(선택)
