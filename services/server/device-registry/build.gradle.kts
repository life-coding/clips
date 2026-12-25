// device-registry: 장비 대장 (흐름 H, 작업 H9). PostgreSQL `device` 스키마의 유일한 주인이다(ADR-0005 규칙 2).
//
// 장비·식별 키·HTTP 수집 토큰을 저장하고 검사한다(docs/spec/ingest-config.md §4.2·§4.4, spec/openapi/device-registry.yaml).
// HTTP·JSON을 모른다 — 요청 모양은 위 계층(app-visibility-ops)이 이 모듈의 값(DeviceSpec 등)으로 바꿔 넘긴다.
// 장비 계층이라 data-* 를 볼 수 없다(ADR-0001). 그래서 위 계층의 일(설정 리비전 기록, 장비 유형·로그 유형이 있는지)은
// 이 모듈이 정한 인터페이스(ConfigChangeLog, DeviceReferences)로 받는다 — 구현은 data-ingest-config가 하고 조립은 bootstrap이 한다.

dependencies {
    // 설정 백업 범위 등록(작업 OP2, operations.md §4.6.1·OP-Q11 ①): 이 모듈이 BackupSection으로 "내 표"를 내놓는다.
    "api"(project(":services:server:platform-backup"))
    // 감사 이음매(TransactionAudit, 작업 P5): 쓰기 틀이 커밋 직전에 HTTP 쪽이 걸어 둔 감사를 같은 트랜잭션에 넣는다. 아래 계층(④)이다.
    "implementation"(project(":services:server:platform-audit"))
    // Flyway (Apache License 2.0): 모듈별 마이그레이션과 스키마마다의 이력 표(ADR-0005 결정 4가 이름으로 든 도구).
    // Community 판만 쓴다. PostgreSQL 방언은 별도 모듈이다(Flyway 10+).
    "implementation"("org.flywaydb:flyway-core:11.20.0")
    "runtimeOnly"("org.flywaydb:flyway-database-postgresql:11.20.0")

    // SpotBugs 애너테이션 (LGPL-2.1, 컴파일 때만 — 런타임에 들어가지 않는다). data-store-clickhouse와 같은 이유·버전:
    // 여러 서비스가 함께 쓰는 데이터 소스·서비스 객체를 생성자로 받는 자리(EI_EXPOSE_REP2)를 이유와 함께 표시한다.
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
}

// DB가 필요한 검사(키 중복·상한·토큰·삭제)는 data-ingest-config의 통합 테스트(IngestConfigIT, clips_h9)가 대장과 리비전을
// 함께 띄워 본다. 이 모듈의 테스트는 DB 없이 도는 단위 테스트(IP·CIDR 정규화, 본문 검사)뿐이다.
