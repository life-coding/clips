// data-alerting: 알람 저장소·처리·통지 (흐름 H, 작업 H30). PostgreSQL `data` 스키마의 알람 표를 맡는다.
//
// 발동 받기 → 묶기·억제·유지보수 창 → 알람 저장 → 통지(메일·Webhook·화면 자리), 처리 상태 전이·메모, 룰·채널 저장
// (docs/spec/alerting.md 확정 v2 §4.3.3·§4.5·§4.6·§4.8, spec/openapi/alerting.yaml). 계층: data → platform(감사)만 본다(ADR-0001).
// 왜 data인가: ADR-0008 표가 /api/v1/alerts를 데이터 플랫폼 API로 두었고, 알람 룰은 IR(data-query)을 그대로 쓴다.
// 제품 앱(app-*)에 두면 다른 앱(정책 등)이 알람을 쓰려 할 때 앱끼리 의존이 생긴다.

dependencies {
    // 설정 백업 범위 등록(작업 OP2, operations.md §4.6.1·OP-Q11 ①): 이 모듈이 BackupSection으로 "내 표"를 내놓는다.
    "api"(project(":services:server:platform-backup"))
    // 최소 JSON 트리와 IR 읽기(필터·집계). 같은 데이터 계층이다.
    "api"(project(":services:server:data-query"))
    // 감사 아웃박스(ADR-0006). 룰·채널 변경을 변경과 같은 트랜잭션에 남긴다(사용자 결정 2026-12-21: 주요 설정 변경만).
    "api"(project(":services:server:platform-audit"))
    // 작업 실행(ADR-0007): 주기 룰 작업·7일 미리보기 작업(H33). 같은 프로젝트의 아래 계층이다 — 새 외부 의존성이 아니다.
    "api"(project(":services:server:platform-job"))

    // Flyway (Apache License 2.0): data-ingest-config와 같은 버전. data 스키마에 이 모듈 전용 이력 표를 둔다(ADR-0005 결정 4).
    "implementation"("org.flywaydb:flyway-core:11.20.0")
    "runtimeOnly"("org.flywaydb:flyway-database-postgresql:11.20.0")
    // PostgreSQL JDBC 드라이버 (BSD-2-Clause): 실시간 룰 리비전 LISTEN(PGConnection.getNotifications, 작업 R1). server가 이미 쓰는
    // 드라이버·버전이다(data-ingest-config와 같다) — 새 외부 의존성이 아니다.
    "implementation"("org.postgresql:postgresql:42.7.8")
    // SpotBugs 애너테이션 (LGPL-2.1, 컴파일 때만). 공유 데이터 소스를 생성자로 받는 자리(EI_EXPOSE_REP2)를 표시한다.
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")

    // PostgreSQL JDBC 드라이버 (BSD-2-Clause): 통합 테스트(@Tag("postgres"))가 공유 PostgreSQL의 clips_h30에 붙는다.
    "testImplementation"("org.postgresql:postgresql:42.7.8")
    // 상태 평가기 테스트(H32)가 실제 기본 알람 묶음(schema/gen/json/alert-rules.json)을 읽는다. 제품 코드는 묶음을 조립(bootstrap)에서 받는다.
    "testImplementation"(project(":schema:model"))
}

val sourceSets = the<SourceSetContainer>()

tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("postgres") }
}

tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "공유 PostgreSQL(deploy/compose)에 붙는 통합 테스트. DB는 clips_h30만 쓴다"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("postgres") }
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
}
