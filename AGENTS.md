# clips 작업 규칙 (에이전트·개발자 공통)

이 저장소는 여러 에이전트가 **Paseo 워크스페이스(git worktree)**에서 병렬로 작업한다. 작업 전에 이 문서를 끝까지 읽는다.

## 1. 먼저 읽을 문서

| 문서 | 언제 |
|---|---|
| 내게 주어진 작업 문서 `docs/plan/tasks/<ID>.md` | 항상. 작업 범위와 완료 기준의 기준이다 |
| [docs/plan.md](docs/plan.md) | 단계, 흐름, 브랜치·PR 규칙 |
| [docs/target-architecture.md](docs/target-architecture.md) | 계층과 의존 규칙 |
| [docs/adr/](docs/adr/README.md) | 작업 문서가 참조하는 ADR |
| [docs/architecture.md](docs/architecture.md) | 해당 구성요소의 상세 설계 |
| [docs/coding-rules.md](docs/coding-rules.md) | **코드를 쓰기 전에.** 주석, 공통 규칙, 시큐어 코딩, 언어별 규칙 |

문서와 작업 문서가 충돌하거나, 작업 문서에 없는 결정이 필요하면 **추측해서 진행하지 말고 멈춘 뒤 보고한다.**

## 2. 개발 환경

```bash
mise install            # java(corretto-25), gradle, go, clickhouse 버전 고정 (mise.toml)
```

| 언어 | 기준 |
|---|---|
| Java | 툴체인 25, **바이트코드 release 21** (기존 server와 공유 가능성 대비). Gradle 멀티모듈 |
| Go | 1.27. 루트 `go.work`로 모듈을 묶는다 |
| Web | `web/`의 기존 프로젝트 규칙을 따른다 |

**Java 패키지 루트:** `dev.clipsplatform` (**임시값**, 확정 후 일괄 변경 예정)
- 형식: `dev.clipsplatform.<계층>.<도메인>` (ADR-0008)
- 예: `dev.clipsplatform.data.query`, `dev.clipsplatform.platform.authz`, `dev.clipsplatform.app.visibility.search`
- 패키지 루트 문자열을 코드 여기저기에 하드코딩하지 않는다(리플렉션 스캔 경로 등은 상수 한 곳에 둔다).

## 3. 빌드와 테스트 명령

```bash
# Java
./gradlew build                          # 전체 빌드 + 테스트
./gradlew :services:server:data-query:test        # 모듈 하나

# Go (루트에서)
go build ./journal/go/... ./schema/gen/go/... ./services/ingest/go/... ./services/forwarder/go/... ./spec/verify/... ./tools/...
go test  ./journal/go/... ./schema/gen/go/... ./services/ingest/go/... ./services/forwarder/go/... ./spec/verify/... ./tools/...
go vet   ./journal/go/... ./schema/gen/go/... ./services/ingest/go/... ./services/forwarder/go/... ./spec/verify/... ./tools/...
```

작업을 끝내기 전에 **내가 수정한 모듈의 빌드·테스트·vet가 모두 통과**해야 한다.

## 4. 디렉터리와 담당 흐름

**작업 문서에 적힌 담당 디렉터리 밖은 수정하지 않는다.** 다른 디렉터리를 고쳐야 하면 멈추고 보고한다.

| 디렉터리 | 내용 | 주 담당 흐름 (단계 1) |
|---|---|---|
| `spec/` | 공통 계약: `journal/`(레코드 proto, 세그먼트 형식), `ir/`(필터·집계 AST), `openapi/` | 기반(F4). **별도 PR로만 변경** |
| `schema/` | clips-schema: `log-schema.json`, 매핑, 파서 정의, `generator/`(코드 생성기) | A |
| `tools/` | clips-tools: loggen, bench, journal-cli 등 (Go) | B, C(journal-cli), I(bench) |
| `journal/` | Journal 구현: `go/`(writer·reader), `java/`(reader) | C |
| `services/ingest/` | 수신·파싱·저장: `go/`, `java/` (언어 비교 스파이크) | D, E |
| `services/server/` | Java 멀티모듈 (`platform-*`, `device-*`, `data-*`, `app-*`, `bootstrap`) | F(`data-*` 저장 관련), H(`data-query`, `app-visibility-search`) |
| `services/store-lucene/` | PoC용 Lucene 저장·조회 | G |
| `services/realtime/`, `services/forwarder/` | 단계 2 이후 | – |
| `web/` | PoC 콘솔(모니터링·검색·통계·수신 설정). 단계 2에서 shell·design-system으로 이어진다 | J |
| `services/worker/` | 기존 프로젝트 이관 예정 | – |
| `deploy/` | compose, 패키징, 프로파일 | 기반(F5), 단계 2 deploy |
| `docs/` | 설계 문서 | 사람 또는 lead. 작업 흐름은 자기 작업 문서의 상태만 갱신 |

## 5. 반드시 지킬 설계 규칙 (요약)

1. **계층 의존:** 제품 앱(`app-*`) → 데이터 플랫폼(`data-*`) → 장비(`device-*`) → 플랫폼 공통(`platform-*`). 위에서 아래로만 의존한다. 같은 계층의 제품 앱끼리 직접 의존하지 않는다. (ADR-0001)
2. **장비 중립성:** 데이터 엔진(ingest, journal, realtime, forwarder, data-*)에 `if (장비 == XTG)` 같은 장비별 분기를 두지 않는다. 장비별 지식은 `schema/`의 콘텐츠(파서 정의, 매핑, 코드값 사전)로만 표현한다. (ADR-0009)
3. **이름:** 공통 모듈, API 경로, 설정 키, DB 스키마에 제품명 `clips`를 쓰지 않는다. 제품명은 배포물(`clips-server` 등)에만 쓴다. (ADR-0008)
4. **계약 우선:** 다른 흐름과 주고받는 형식(Journal 레코드, IR, API, 인터페이스)은 `spec/`에 있는 것만 쓴다. 바꿔야 하면 구현을 멈추고 `spec/` 변경을 먼저 제안한다.
5. **테넌트:** 로그·이벤트에는 `tenant_id`, `site_id`, `device_id`를 둔다. 온프레미스 기본값은 `tenant_id = 0`. (ADR-0002)
6. **데이터 경로 성능(ingest, journal, forwarder):** 이벤트마다 객체·문자열을 만들지 않는다. CSV·LEEF 파싱에 정규식을 쓰지 않는다(byte 단위 분할). 배치 단위로 처리한다.
7. **코드 규칙:** 주석은 **왜**를 적는다. 입력(장비에서 오는 로그)은 전부 적대적이라고 가정한다 — 길이 검사, 크기 상한, 경로 조작 방지. 비밀정보를 로그에 찍지 않는다. 자세한 것은 [docs/coding-rules.md](docs/coding-rules.md).

## 6. 테스트 규칙

- 변경에는 테스트를 함께 넣는다.
- 파서는 **골든 테스트**(샘플 로그 → 기대 결과)를 둔다. 샘플은 `schema/log-schema.json`의 `example` 값에서 만든다.
- 단위 테스트는 네트워크와 외부 서비스에 의존하지 않는다.
- 통합 테스트는 `deploy/compose`의 공유 ClickHouse·PostgreSQL을 쓴다. **DB 이름은 흐름별로 분리**한다(예: `clips_a`, `clips_h`). 다른 흐름의 DB를 지우거나 고치지 않는다.
- 성능 측정은 작업 문서가 요구할 때만 한다. 다른 흐름과 같은 시간에 부하 테스트를 돌리지 않는다.

## 7. Git 규칙

| 항목 | 규칙 |
|---|---|
| 기본 브랜치 | `main`(릴리스), `develop`(통합). **두 브랜치에 직접 커밋·push하지 않는다** |
| 작업 브랜치 | `feat/<흐름>-<작업>`, `fix/<흐름>-<작업>`. `origin/develop`에서 분기 |
| 커밋 메시지 | `<흐름 또는 모듈>: <요약>` 한 줄 + 필요하면 본문. 예: `journal: 세그먼트 복구 로직 추가` |
| PR | 대상은 `develop`. 본문에 작업 문서 ID, 변경 요약, **완료 기준 명령의 실행 결과**, 남은 문제를 적는다 |
| 동기화 | `origin/develop`에 자주 rebase한다. 공유 브랜치에 force-push하지 않는다 |
| 범위 | PR 하나는 작업 하나. 담당 디렉터리만 수정한다 |

## 8. 보안

- 비밀정보(비밀번호, 토큰, 인증서 키)를 커밋하지 않는다. 테스트용 값은 명백한 가짜 값으로 둔다.
- 실제 고객 로그를 저장소에 넣지 않는다. 테스트 데이터는 생성하거나 비식별 처리한다.
- 새 외부 의존성을 추가하면 PR에 이유와 라이선스를 적는다.

## 9. 작업 완료 정의

1. 작업 문서의 완료 기준을 모두 충족한다.
2. 수정한 모듈의 빌드·테스트·vet가 통과한다.
3. [docs/coding-rules.md](docs/coding-rules.md)를 지켰다. 특히 공개 함수의 계약 주석, 입력 검증, 비밀정보 미노출.
4. 작업 문서의 상태와 결과(측정치, 남은 문제)를 갱신한다.
5. 커밋하고 PR을 올린다.
6. 결과를 짧게 보고한다: 한 일, 검증 결과, 남은 문제·결정 필요 사항.
