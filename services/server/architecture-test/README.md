# services/server/architecture-test — 아키텍처 의존 규칙 검사

계층 의존 규칙([ADR-0001](../../docs/adr/0001-layered-architecture-and-module-boundaries.md),
[docs/target-architecture.md §2.2](../../docs/target-architecture.md))과 패키지 이름 규칙
([ADR-0008](../../docs/adr/0008-api-and-naming-conventions.md))을 **빌드 단계에서** 검사한다.
사람 리뷰 전에 기계가 걸러낸다.

제품 코드는 두지 않는다. 테스트 소스셋만 있고, `server`의 다른 말단 모듈을 `testImplementation`으로
클래스패스에 올려 컴파일된 클래스를 [ArchUnit](https://www.archunit.org/)으로 검사한다.
모듈이 추가되면 `build.gradle.kts`가 `server`의 말단 모듈을 자동으로 모으므로 목록을 고칠 필요가 없다.

```bash
./gradlew :services:server:architecture-test:test
```

CI에서는 `.github/workflows/ci.yml`의 `arch` 잡이 같은 명령을 돌린다.

## 구성

| 파일 | 내용 |
|---|---|
| `ArchitectureConventions.java` | 공유 값: 패키지 루트, 계층 이름, 검사 대상 클래스 import |
| `ArchitectureRules.java` | 규칙 정의. 패키지 루트를 인자로 받는다 |
| `LayerDependencyTest.java` | 실제 `server` 모듈에 계층 규칙 적용 |
| `PackageNamingTest.java` | 실제 `server` 모듈에 패키지 이름 규칙 적용 |
| `InspectedScopeTest.java` | 검사 범위(대상 모듈이 올라왔는지, 테스트 클래스가 빠졌는지) 확인 |
| `ArchitectureRulesSelfTest.java` | 규칙이 실제로 위반을 잡는지 fixture로 확인 |
| `fixture/` | 일부러 규칙을 어기는 클래스. 제품 코드의 예시가 아니다 |

**패키지 루트 문자열**(현재 임시값 `dev.clipsplatform`, AGENTS.md §2)은 하드코딩하지 않는다.
`ArchitectureConventions.PACKAGE_ROOT`가 자기 패키지(`<루트>.architecture`)에서 끌어내므로,
패키지를 일괄 변경하면 이 값도 따라 바뀐다.

## 지금 검사하는 규칙

| 규칙 | 근거 | 테스트 |
|---|---|---|
| 계층 의존은 `app` → `data` → `device` → `platform` 방향만. 역방향 금지 | ADR-0001 | `LayerDependencyTest.layerDependenciesPointDownwardsOnly` |
| `bootstrap`은 모든 계층에 의존할 수 있고, 아무도 `bootstrap`에 의존하지 않는다 | ADR-0001 §3.1 | 같음 |
| 같은 계층의 제품 앱(`app.<도메인>`)끼리 직접 의존 금지 | ADR-0001 | `LayerDependencyTest.productAppsDoNotDependOnEachOther` |
| 패키지 이름은 `<패키지 루트>.<계층>.<도메인>` (또는 `<패키지 루트>.bootstrap`) | ADR-0008 | `PackageNamingTest` |
| 검사 대상 모듈이 클래스패스에 올라와 있고, 테스트 클래스는 빠진다 | – | `InspectedScopeTest` |
| 위 규칙이 실제 위반을 잡는다 | – | `ArchitectureRulesSelfTest` |

### 지금의 한계

`server` 모듈(`data-query`, `app-visibility-search`, `bootstrap`)에 아직 Java 소스가 없다.
그래서 실제 검사 대상 클래스는 **0개**이고, 계층·이름 규칙은 "위반이 없다"로 통과한다.
규칙이 살아 있다는 것은 `ArchitectureRulesSelfTest`가 fixture로 보장한다. 이를 위해 두 가지를 둔다.

- `src/test/resources/archunit.properties`의 `archRule.failOnEmptyShould=false`
- `ArchitectureRules`의 계층을 `optionalLayer`로 선언

소스가 채워지면 둘 다 되돌린다(아래 목록).

## 앞으로 추가할 규칙

소스가 생기거나 모듈이 늘어날 때 추가한다. 자리만 만들려고 `@Disabled` 테스트를 두지 않는다
(끄는 테스트는 아무도 켜지 않는다). 대신 이 목록을 작업 문서로 쓴다.

| # | 규칙 | 지금 못 하는 이유 | 켜는 시점 |
|---|---|---|---|
| 1 | `archRule.failOnEmptyShould=false`를 지우고, 계층을 `optionalLayer` → `layer`로 바꿔 계층이 비는 것 자체를 실패로 잡는다 | 검사 대상 클래스가 0개다 | `server` 모듈에 Java 소스가 들어올 때 |
| 2 | 모듈 이름 접두어(`app-`/`data-`/`device-`/`platform-`)와 그 모듈 클래스의 패키지 계층이 일치한다 | 모듈별 클래스가 없어 매핑을 확인할 수 없다 | 1과 같이 |
| 3 | Gradle 의존성 선언 자체의 방향 검사(`project(...)` 의존이 계층 순서를 지키는지). ArchUnit은 코드 의존만 본다 | 모듈 간 `project` 의존이 아직 없다 | 모듈 간 의존이 처음 생길 때 |
| 4 | 데이터 엔진의 장비 중립성: `data-*`/`ingest`/`journal`에 장비 이름(`xtg` 등) 식별자·문자열 금지 ([ADR-0009](../../docs/adr/0009-data-engine-device-neutrality.md)) | 검사할 코드가 없다. 장비 코드값 사전은 `schema/` 콘텐츠로만 둔다 | 흐름 D·E의 ingest 코드가 들어올 때 |
| 5 | 공통 모듈·설정 키·패키지에 제품명 `clips` 금지 (ADR-0008). 배포물 이름은 예외 | 제품 코드가 없다. 예외 목록(배포물, `bootstrap`의 실행 파일 이름)을 먼저 정해야 한다 | 1과 같이 |
| 6 | 다른 모듈의 내부 패키지(`...internal..`) 접근 금지 / 모듈 API 패키지만 공개 | 모듈별 공개 API 패키지 규약이 아직 없다 | 모듈 API를 정할 때(단계 2) |
| 7 | 다른 모듈의 DB 테이블 직접 접근 금지 ([ADR-0005](../../docs/adr/0005-postgresql-schema-separation.md)) | 저장 계층 코드가 없다. 검사 방법(스키마 이름 상수/매퍼 위치) 설계가 필요하다 | 단계 2 저장 계층 |
| 8 | 순환 의존 금지(`SlicesRuleDefinition...beFreeOfCycles`) | 슬라이스가 1개 미만이라 의미가 없다 | 모듈·패키지가 늘어날 때 |
| 9 | 데이터 경로(ingest·journal·forwarder)의 정규식 사용 금지 (AGENTS.md §6) | Java 쪽 데이터 경로 코드가 없다. Go 쪽은 ArchUnit 범위 밖이라 별도 수단이 필요하다 | 흐름 E의 Java ingest가 들어올 때 |

범위 밖(이 모듈에서 하지 않는 것): 커버리지 기준, 일반 정적 분석(Spotless·Checkstyle 등), Go 코드 검사.
필요해지면 별도 작업으로 제안한다.
