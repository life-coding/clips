// bootstrap: server 프로세스 조립과 실행 진입점 (흐름 H, 작업 H4).
//
// 설정 읽기 → 엔진 생성·등록 → QueryApi를 HTTP에 바인딩 → 기동. 계층의 맨 위에서 모두를 조립만 한다(ADR-0001).
// HTTP는 JDK 내장 com.sun.net.httpserver + 가상 스레드다(H4 결정). 새 외부 의존성이 없다.

plugins {
    application
}

dependencies {
    // 작업 실행과 감사 (ADR-0007·0006). 둘은 서로를 모르고 bootstrap이 JobAuditBridge로 잇는다.
    "implementation"(project(":services:server:platform-job"))
    "implementation"(project(":services:server:platform-audit"))
    // 계정·세션(platform-iam)과 경로 → 판정 분류 표·allows(platform-authz) — 작업 P3. 인증·권한 필터와 계정 API 바인딩이 여기다.
    "implementation"(project(":services:server:platform-iam"))
    "implementation"(project(":services:server:platform-authz"))
    // 설정 백업·복원(작업 OP2): 모듈마다 범위를 등록하고 API(/api/v1/system/*)·명령(backup create·internal)을 바인딩한다.
    "implementation"(project(":services:server:platform-backup"))
    // 내부 포트(/internal/*)의 공유 토큰(FX10, common.yaml internalToken).
    "implementation"(project(":services:server:platform-internal-auth"))

    "implementation"(project(":services:server:app-visibility-search"))
    // 운영 API /api/v1/ops/* (H6). 수집 대상 주소 설정과 HTTP 바인딩은 이 모듈이 한다.
    "implementation"(project(":services:server:app-visibility-ops"))
    // 설정 저장소(S5·H9): 수신 설정·장비 대장 조립과 내부 포트(/internal/config/*).
    "implementation"(project(":services:server:data-ingest-config"))
    // 알람 저장소·처리·통지(H30): 공개 API(/api/v1/alerts·alert-rules·notification-channels)와 내부 발동 경로.
    "implementation"(project(":services:server:data-alerting"))
    // 전송 규칙·스냅샷·전송 상태(H32): 공개 API(/api/v1/forwarding/*)와 내부 경로(/internal/forwarding/*).
    "implementation"(project(":services:server:data-forwarding"))
    // 보고서(H38): 예약·이력·생성 작업·API(app-visibility-report)와 예약 깨우기(platform-scheduler)를 조립한다.
    "implementation"(project(":services:server:app-visibility-report"))
    "implementation"(project(":services:server:platform-scheduler"))
    // 기본 알람 룰 묶음(schema/gen/json/alert-rules.json, A24)을 클래스패스에서 읽어 알람 모듈에 싣는다(H32 — H30 TODO).
    "implementation"(project(":schema:model"))
    // PostgreSQL JDBC 드라이버 (BSD-2-Clause): 데이터 소스를 만드는 곳이 조립이다. data-ingest-config와 같은 버전.
    "implementation"("org.postgresql:postgresql:42.7.8")
    "implementation"(project(":services:server:data-query"))
    // ClickHouseEngine.create(props)가 조회 엔진 생성 지점이다(data-store-clickhouse README §1).
    "implementation"(project(":services:server:data-store-clickhouse"))

    // SpotBugs 애너테이션 (LGPL-2.1, 컴파일 때만). data-store-clickhouse의 클래스가 이 애너테이션을 달고 있어서,
    // 없으면 javac가 classfile 경고를 내고 -Werror로 실패한다. 런타임에는 들어가지 않는다. 같은 버전을 쓴다.
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")

    // SnakeYAML (Apache License 2.0): 테스트에서 spec/openapi/ops-metrics.yaml을 읽어 /internal/metrics 응답 모양을
    // 대조한다. app-visibility-search와 같은 버전이다. 제품 코드는 YAML을 읽지 않는다.
    "testImplementation"("org.yaml:snakeyaml:2.3")
}

application {
    mainClass.set("dev.clipsplatform.bootstrap.ServerMain")
    // 제품명은 배포물에만 쓴다(ADR-0008).
    applicationName = "clips-server"
}

// 개발 실행: ./gradlew :services:server:bootstrap:run
// 비밀값(DATA_STORE_CLICKHOUSE_PASSWORD)은 환경 변수로 넘긴다. JavaExec는 Gradle의 환경 변수를 물려받는다.
val devConfig = layout.projectDirectory.file("config/server.properties")
tasks.named<JavaExec>("run") {
    args("--config", devConfig.asFile.absolutePath)
}

val sourceSets = the<SourceSetContainer>()

// 감사 본체 DDL(작업 P4)을 클래스패스 리소스로 넣는다. **원본 경로에서 가져온다** — 복사본을 두면 두 벌이 되어 어긋난다
// (data-store-clickhouse의 storage.properties와 같은 방식). 클래스패스 경로는 ClickHouseAuditStore.DDL_RESOURCE와 같다.
val auditDdlDir = rootProject.layout.projectDirectory.dir("schema/ddl/clickhouse/audit")
tasks.named<ProcessResources>("processResources") {
    into("schema/ddl/clickhouse/audit") {
        from(auditDdlDir) { include("audit_event_v2.sql") }
    }
}

// 공유 ClickHouse가 필요한 통합 테스트는 @Tag("clickhouse")로 가른다. 기본 `test`(그리고 `./gradlew build`, CI)는
// 이 태그를 빼므로 ClickHouse 없이 돈다.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("clickhouse", "postgres", "alerting-e2e", "audit") }
}

// 공유 PostgreSQL(DB clips_h9)에 붙는 조립 확인(H9). 접속 정보는 환경 변수(POSTGRES_USER·POSTGRES_PASSWORD)로만 받는다.
tasks.register<Test>("postgresIntegrationTest") {
    group = "verification"
    description = "공유 PostgreSQL(deploy/compose)에 붙는 조립 테스트. ConfigStoreIT는 clips_h9, AccessHttpIT(P3)는 clips_p3, BackupRoundTripIT(OP2)는 clips_op2만 쓴다"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("postgres") }
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
    // 같은 DB의 스키마를 지우고 다시 만드는 테스트끼리 겹쳐 돌지 않게 한다(org.gradle.parallel=true).
    mustRunAfter(":services:server:data-ingest-config:integrationTest",
            ":services:server:app-visibility-ops:integrationTest",
            // AccessHttpIT와 IamServiceIT가 같은 clips_p3의 platform 스키마를 지우고 만든다(작업 P3).
            ":services:server:platform-iam:integrationTest")
}

// 알람 근거 흐름의 끝에서 끝(H34): ClickHouse와 PostgreSQL을 함께 쓴다 — 두 저장소 모두 clips_h34만(다른 태스크와 DB가 겹치지 않는다).
// 접속 정보는 환경 변수(CLICKHOUSE_USER·CLICKHOUSE_PASSWORD·POSTGRES_USER·POSTGRES_PASSWORD)로만 받는다.
tasks.register<Test>("alertingE2eTest") {
    group = "verification"
    description = "공유 ClickHouse·PostgreSQL(deploy/compose)에 붙는 알람 근거 e2e. DB는 clips_h34만 쓴다"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("alerting-e2e") }
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
    // 같은 DB를 쓰는 태스크는 없지만, 공유 ClickHouse에 표를 지우고 만드는 무거운 태스크끼리 겹쳐 돌지 않게 한 줄로 세운다
    // (구성 캐시는 --no-parallel이어도 태스크를 함께 돌린다 — compose README H32).
    mustRunAfter("integrationTest", "postgresIntegrationTest")
}

// 감사 본체 끝에서 끝(작업 P4): ClickHouse·PostgreSQL 모두 clips_p4만 쓴다. platform-audit의 AuditLogIT가 같은 PostgreSQL clips_p4의
// platform 스키마를 지우고 만드므로 그 뒤에 한 줄로 세운다. 감사 전용 ClickHouse 계정(p4_audit_writer)을 실행마다 지우고 만든다.
tasks.register<Test>("auditIntegrationTest") {
    group = "verification"
    description = "공유 ClickHouse·PostgreSQL(deploy/compose)에 붙는 감사 본체 통합 테스트. DB는 clips_p4만 쓴다"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("audit") }
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
    mustRunAfter(":services:server:platform-audit:integrationTest", "integrationTest", "postgresIntegrationTest",
            "alertingE2eTest")
}

tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "공유 ClickHouse(deploy/compose)에 붙는 통합 테스트. DB는 clips_h만 쓴다"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("clickhouse") }
    // 저장소 상태에 따라 결과가 달라지므로 캐시·UP-TO-DATE로 건너뛰지 않는다.
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
}

tasks.withType<Test>().configureEach {
    // /internal/metrics 대조 테스트가 spec/openapi 원본을 읽는다. 경로를 소스에 하드코딩하지 않는다.
    systemProperty("spec.dir", rootProject.file("spec").absolutePath)
    // 접속 정보는 환경 변수로만 받는다(CLICKHOUSE_URL, CLICKHOUSE_USER, CLICKHOUSE_PASSWORD). 빌드 파일에 적지 않는다.
}
