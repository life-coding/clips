# .github — CI와 PR 틀

작업 문서: [docs/plan/tasks/F6.md](../docs/plan/tasks/F6.md)(CI 틀),
[docs/plan/tasks/F8.md](../docs/plan/tasks/F8.md)(정적 분석·비밀정보 스캔)

`develop`·`main`으로 올라오는 PR에서 빌드·단위 테스트·vet·아키텍처 규칙 검사와
정적 분석·비밀정보 스캔이 자동으로 돈다.
병렬로 일하는 흐름이 많아 사람 리뷰 전에 기계가 걸러야 한다(AGENTS.md §3, §9).

| 파일 | 내용 |
|---|---|
| `workflows/ci.yml` | CI 워크플로 |
| `scripts/check-tool-versions.sh` | 도구 버전·Go 경로 목록이 `mise.toml`과 어긋나면 실패하는 검사 |
| `pull_request_template.md` | PR 본문 틀 (AGENTS.md §7) |
| [`../.gitleaks.toml`](../.gitleaks.toml) | 비밀정보 스캔 규칙과 허용 목록 |
| [`../.gitleaksignore`](../.gitleaksignore) | 지나간 커밋의 탐지 결과만 무시한다(지문 단위) |
| [`../.golangci.yml`](../.golangci.yml) | Go 정적 분석 설정 (켠 linter, 끈 규칙과 이유) |
| [`../build.gradle.kts`](../build.gradle.kts) | Java 정적 분석(SpotBugs) 설정 |

## 잡

| 잡 | 명령 | 범위 |
|---|---|---|
| `secrets` | `gitleaks dir` / `gitleaks git` | 현재 트리 + PR 커밋 범위 |
| `java` | `./gradlew build` | Gradle 전체 모듈 빌드 + 단위 테스트 + SpotBugs |
| `go` | `go build` / `go test -race` / `go vet` | `go.work`의 모듈 |
| `go-lint` | `golangci-lint run` | 같음 |
| `arch` | `./gradlew :services:server:architecture-test:test` | 계층 의존·패키지 이름 규칙 ([services/server/architecture-test](../services/server/architecture-test/README.md)) |
| `workflows` | `actionlint` / `shellcheck` | `.github/workflows/*.yml`, `.github/scripts/*.sh` |
| `web-lint` | `pnpm -r run --if-present lint`/`typecheck`/`test`(단위 테스트, J18) | `web/` (**조건부** — 아래 참고) |
| `integration` | `docker compose up`(deploy/compose) → Gradle `integrationTest`(data-store-clickhouse·bootstrap·data-ingest-config·app-visibility-ops·ingest-java) + bootstrap `postgresIntegrationTest` → `go test -tags integration -p 1` | 공유 ClickHouse·PostgreSQL이 필요한 통합 테스트 (**조건부** — 아래 참고, B9) |

- 트리거: `pull_request`(대상 `develop`, `main`), `push`(`develop`)
- 같은 PR의 이전 실행은 취소한다(`concurrency`, `cancel-in-progress`)
- Gradle을 쓰는 잡(`java`·`arch`·`integration`)은 잡마다 따로 Gradle 캐시를 둔다(`actions/cache/restore`·`save`, 키에 잡 이름). **develop push만 쓰고 PR은 읽기만** 한다 — PR 캐시가 저장소 한도(10 GB)를 채워 develop 캐시를 밀어내지 않게. 의존성 내려받기 재시도는 `gradle.properties`(Maven Central 429 대비)
- `java`·`go` 잡은 **단위 테스트만** 돈다. ClickHouse·PostgreSQL이 필요한 테스트는 `integration` 잡이 따로 돈다(B9):
  - 인프라는 `deploy/compose`를 그대로 띄운다(같은 이미지·설정·초기 DB). 서비스 컨테이너는 checkout 전에 떠서 저장소의 설정 파일을 마운트할 수 없다
  - 비밀번호는 실행마다 `openssl rand`로 만들고 로그에서 가린다(`add-mask`). 저장소에 두지 않는다
  - PR은 `services/server/`·`services/ingest/`·`schema/`·`journal/`·`spec/`·`deploy/compose/`·`tools/`·빌드 파일·`ci.yml`이 바뀌었을 때만 돈다. `develop` push는 늘 돈다
  - 모듈마다 자기 흐름의 DB를 쓰고 `--no-parallel`·`-p 1`로 겹치지 않게 돈다(같은 DB를 지우고 만드는 테스트가 있다)
  - 로컬에서 같은 것: `docker compose -f deploy/compose/docker-compose.yml up -d --wait` 뒤 잡의 두 명령
- Go 경로 목록(`./journal/go/... ./services/ingest/go/... ./services/forwarder/go/... ./spec/verify/... ./tools/...`)은 `go`·`go-lint`
  두 잡이 **같은 값**을 쓴다. 모듈을 추가하면 `go.work`와 두 잡을 함께 고친다.
  어긋나면 `scripts/check-tool-versions.sh`가 실패한다

### 로컬에서 CI와 같은 검사 돌리기

```bash
mise install                                   # 도구 설치(버전은 mise.toml)
.github/scripts/check-tool-versions.sh

gitleaks dir . --no-banner                     # 현재 트리의 비밀정보
golangci-lint config verify
golangci-lint run ./journal/go/... ./services/ingest/go/... ./services/forwarder/go/... ./spec/verify/... ./tools/...
go test -race ./journal/go/... ./services/ingest/go/... ./services/forwarder/go/... ./spec/verify/... ./tools/...
./gradlew build                                # SpotBugs 포함
actionlint
shellcheck .github/scripts/*.sh
```

선택(수동): 전체 git 히스토리 스캔. 느려서 CI에는 넣지 않았다.

```bash
gitleaks git . --no-banner
```

## 도구를 고른 이유

| 분야 | 고른 것 | 왜 |
|---|---|---|
| 비밀정보 | **gitleaks** | 한 번 커밋되면 되돌리기 어려운 유일한 부류라 최우선이다(F8). 단일 바이너리, 설정이 TOML 하나, `mise`로 버전 고정이 되고, 트리·커밋 범위·히스토리를 같은 도구로 본다. GitHub Action 대신 CLI를 쓰는 이유는 버전의 단일 출처를 `mise.toml`로 유지하기 위해서다 |
| Go | **golangci-lint** | Go 생태계의 사실상 표준. `gosec`·`errcheck`를 한 프로세스에서 돌리고 **규칙 단위로** 끌 수 있다(통째로 끄지 않는다는 F8 요구) |
| Java | **SpotBugs** | 아래 설명 |
| 워크플로 | **actionlint** + **shellcheck** | 워크플로 오류는 "CI가 조용히 아무것도 안 하는" 상태를 만든다. `run:` 블록의 셸까지 본다 |

### Java: SpotBugs를 고르고 ErrorProne을 고르지 않은 이유

1. **바이트코드를 본다.** 이 저장소는 툴체인 25 / `release 21`로 쪼개져 있다(AGENTS.md §2).
   ErrorProne은 javac 내부 API에 붙는 컴파일러 플러그인이라 JDK를 올릴 때마다
   `--add-exports` 조합과 버전 궁합이 깨질 수 있다. SpotBugs는 컴파일이 끝난 `.class`만 읽어
   툴체인 변경에 영향을 받지 않는다.
2. **기존 `-Xlint:all -Werror`와 섞이지 않는다.** 루트 빌드는 이미 컴파일 경고를 오류로 올린다.
   ErrorProne 경고는 같은 javac 경고 흐름에 들어와 둘을 분리해서 다루기 어렵다.
   SpotBugs는 별도 태스크(`spotbugsMain`)라 리포트와 실패 원인이 따로 남는다.
3. **다른 흐름의 소스를 건드리지 않고 조절할 수 있다.** 소스셋·태스크 단위로 끌 수 있어
   병렬 작업 중에도 설정만으로 수습이 된다.

설정은 루트 [`build.gradle.kts`](../build.gradle.kts)에 있고 `check`에 붙으므로 `./gradlew build`가
함께 돌린다. **별도 CI 잡을 두지 않았다** — `java` 잡이 이미 `build`를 돌린다.
경고는 빌드 실패로 올렸다(`ignoreFailures = false`). 지금 통과하는 수준이라 처음부터 막을 수 있다.

## 오탐을 만났을 때

**기존 코드를 고치지 말고 설정을 고친다.** A·B·C·H·J 다섯 흐름이 동시에 작업 중이다(F8).

| 도구 | 처리 |
|---|---|
| gitleaks | ① 진짜 비밀정보인지 먼저 확인한다 → 맞으면 키를 폐기하고 커밋을 다시 만든다. ② 테스트용이면 `dev-not-a-real-password`처럼 명백한 가짜 값으로 바꾼다. ③ 그래도 필요하면 `.gitleaks.toml`의 `[[allowlists]]`에 **그 값 그대로** 적는다(패턴 금지 — 패턴을 적으면 진짜 비밀정보도 통과한다). ④ 지나간 커밋이면 `.gitleaksignore`에 지문을 적는다 |
| golangci-lint | 규칙을 `.golangci.yml`에서 **규칙 단위로** 끄고 **이유를 주석으로 적는다**. 한 줄만 예외면 `//nolint:<linter> // <이유>` |
| SpotBugs | 리포트(`<모듈>/build/reports/spotbugs/main.html`)를 먼저 읽는다. 한 곳만 예외면 `@SuppressFBWarnings`보다 코드를 고치는 쪽을 먼저 본다. 넓게 꺼야 하면 `build.gradle.kts`에 이유와 함께 적는다 |
| actionlint | `# shellcheck disable=SCxxxx`를 `run:` 블록 안에 둔다 |

## 나중에 켤 규칙

지금은 **엄격함보다 "깨지지 않고 돌아가는 것"**이 우선이다(F8). 아래는 의도적으로 끈 것들이다.
`@Disabled` 테스트를 두지 않는 것과 같은 이유로, 끈 규칙은 주석과 이 목록에만 남긴다
([services/server/architecture-test](../services/server/architecture-test/README.md)와 같은 방식).

**다섯 흐름(A·B·C·H·J)이 병합된 뒤 조이는 것은 별도 작업으로 제안한다.**

| # | 끈 것 | 지금 끈 이유 | 켜는 시점 |
|---|---|---|---|
| 1 | `gosec` G115 (정수 변환 오버플로) | 오탐이 많다. 상수 범위가 증명되는 변환까지 잡는다 | 데이터 경로(ingest·journal) 코드가 들어온 뒤. 오탐만 `//nolint` 처리한다 |
| 2 | `gosec` G104 (처리하지 않은 오류) | `errcheck`와 완전히 겹친다. 예외 처리를 한쪽으로 모으는 게 읽기 쉽다 | 켜지 않는다(중복) |
| 3 | `govet` `fieldalignment` | 구조체 필드 순서를 메모리 정렬 기준으로 강제한다. 지금은 도메인 가독성 손실이 더 크다 | 핫 패스 구조체에만 켜는 방법을 검토한 뒤 |
| 4 | `errcheck`를 `_test.go`에서 끔 | 기존 `spec/verify/ir_test.go`가 `defer f.Close()`와 체크 없는 타입 단정을 쓴다. 남의 소스를 고치지 않는다 | 다섯 흐름 병합 후 |
| 5 | `errcheck`의 `check-type-assertions`·`check-blank`는 **제품 코드에서는 켜져 있다** | – | – (참고용. 4번과 함께 테스트까지 넓힌다) |
| 6 | SpotBugs를 테스트 소스셋(`spotbugsTest`)에서 끔 | `services/server/architecture-test`의 `fixture/`는 **일부러** 규칙을 어기는 클래스다 | fixture를 SpotBugs 제외 경로로 분리한 뒤 |
| 7 | SpotBugs 보안 플러그인(find-sec-bugs) 미적용 | 새 외부 의존성이고, SQL 조립 검사는 `data-*` 코드가 들어온 뒤에 의미가 있다 | 흐름 F·H의 저장·조회 코드가 들어올 때. PR에 라이선스와 이유를 적는다 |
| 8 | TypeScript 린트가 사실상 비어 있음 | `web/`이 아직 없다. ESLint 설정은 흐름 J 담당이다 | 아래 "J1 병합 후 할 일" |
| 9 | 전체 git 히스토리 비밀정보 스캔을 CI에서 돌리지 않음 | 커밋이 늘면 매 PR마다 비싸진다. 현재 트리 + PR 범위로 새로 들어오는 것은 다 막는다 | 필요해지면 주간 스케줄 잡으로 분리한다 |
| 10 | 의존성 CVE 스캔(Dependabot), 컨테이너 이미지 스캔, SBOM | 저장소 관리자 권한 또는 단계 2 deploy 범위 | 아래 "저장소 관리자에게 필요한 설정" |

## J1 병합 후 할 일 (흐름 J, `web/`)

`web-lint` 잡은 두 조건이 **모두** 맞을 때만 실제로 돈다. 하나라도 없으면 **잡을 실패시키지 않고
건너뛴다** — 아직 없는 것 때문에 다섯 흐름의 PR을 빨갛게 만들지 않는다.

1. `web/package.json`이 있다
2. `mise.toml`에 `node`와 `pnpm` 버전이 있다 (버전의 단일 출처는 `mise.toml`이다)

따라서 J가 할 일은 다음과 같다.

1. `mise.toml` `[tools]`에 `node`·`pnpm`을 넣는다. **넣는 순간 `web-lint`가 자동으로 돌기 시작한다.**
2. `web/`에 ESLint·tsconfig 설정과 `lint`·`typecheck` 스크립트를 넣는다.
   지금은 `pnpm -r run --if-present`라 스크립트가 없으면 조용히 통과한다.
   스크립트를 넣기 전까지는 **검사가 아무것도 하지 않는다.**
   규칙은 [docs/coding-rules.md §4 TypeScript](../docs/coding-rules.md)를 따른다(`strict: true`, `any` 금지).
3. `check-tool-versions.sh`에 web 쪽 버전 검사(`package.json`의 `packageManager` ↔ `mise.toml`)를 넣는다.
4. `ci.yml` 끝의 주석에 있는 `web`(빌드·단위 테스트) 잡을 넣는다.
   `web-lint`와 둘 다 `pnpm install`이 필요하므로 **하나의 잡으로 합치는 것을 권한다.**
5. 이 README의 잡 표를 갱신한다.

## 도구 버전의 단일 출처

버전은 [`mise.toml`](../mise.toml)에만 적는다. 워크플로는 `jdx/mise-action`으로 `mise.toml`을 읽어
설치하므로 `java-version`·`go-version` 같은 값을 워크플로에 적지 않는다.
정적 분석 도구용 액션(`golangci-lint-action`, `gitleaks-action` 등)도 쓰지 않는다 — 같은 이유다.

`scripts/check-tool-versions.sh`가 모든 잡의 첫 단계에서 돌아 다음이 어긋나면 실패한다.

1. `gradle/wrapper/gradle-wrapper.properties`의 배포본 ↔ `mise.toml`의 `gradle`
2. `go.work`의 `go` 지시문 ↔ `mise.toml`의 `go`
3. `workflows/ci.yml`에 도구 버전이 직접 적혀 있는지
4. `mise.toml`에 정적 분석 도구(`gitleaks`, `golangci-lint`, `actionlint`, `shellcheck`)가 있는지
5. `.golangci.yml`의 설정 스키마 `version` ↔ `mise.toml`의 `golangci-lint` 메이저 버전
6. `ci.yml`의 Go 명령이 모두 같은 경로 목록을 쓰는지

로컬에서도 같은 명령으로 돌린다.

```bash
.github/scripts/check-tool-versions.sh
```

SpotBugs의 분석 도구 버전은 Gradle 의존성이라 `build.gradle.kts`에 적는다
(`mise.toml`은 개발자가 직접 실행하는 도구의 버전만 다룬다. JUnit 버전과 같은 취급이다).

## 워크플로를 고칠 때

```bash
actionlint                                   # mise install 후
shellcheck .github/scripts/*.sh
docker run --rm -v "$(pwd):/repo" --workdir /repo rhysd/actionlint:latest -color
```

`actionlint`는 PATH의 `shellcheck`로 `run:` 블록까지 검사한다. 그래서 `shellcheck`도
`mise.toml`에 고정했다 — 러너에 미리 깔린 버전을 쓰면 로컬과 CI의 결과가 달라진다.

### 아직 없는 잡

- **`web` 빌드 (흐름 J):** 단위 테스트는 J18부터 `web-lint` 잡의 단계로 돈다. 빌드(vite build)는 아직 없다
- **통합·E2E·성능 테스트, 릴리스·패키징, 컨테이너 이미지:** 단계 2 qa·deploy 흐름에서 한다
- **커버리지 기준:** 별도 작업으로 제안한다

## 저장소 관리자에게 필요한 설정

CI 파일만으로는 할 수 없다(권한 필요). 다음을 요청한다.

- `develop`·`main` 브랜치 보호: 직접 push 금지, PR 필수
- 필수 상태 검사(required status checks)에 등록:
  `secrets`, `java`, `go`, `go-lint`, `arch`, `workflows`
  - `web-lint`는 조건부로 건너뛰며 **성공**으로 끝나므로 등록해도 막히지 않는다
- 머지 전 `origin/develop` 최신 상태 요구(선택)
- **Push protection / secret scanning**(GitHub 기본 기능) 활성화.
  CI의 `secrets` 잡은 PR이 올라온 **뒤에** 잡는다. push 자체를 막는 것은 저장소 설정이어야 한다
- **Dependabot**(의존성 CVE 알림·자동 PR): `.github/dependabot.yml`로 선언할 수 있지만
  알림 수신과 보안 업데이트 활성화는 저장소 설정이다. F8 범위 밖으로 두었다
