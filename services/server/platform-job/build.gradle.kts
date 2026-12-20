// platform-job: 작업 실행 프레임워크 (ADR-0007). PostgreSQL `platform` 스키마의 주인이다(ADR-0005 규칙 2).
//
// **platform 계층의 첫 모듈이다**(ADR-0001 ④). 계층 맨 아래라 위(app·data·device)를 보지 않는다 —
// 작업 종류의 뜻을 모르고, 종류별 구현이 JobHandler로 자신을 꽂는다. ArchUnit이 반대 방향을 막는다.
//
// HTTP·JSON을 모른다. 요청 모양은 위 계층이 이 모듈의 값(JobService.NewJob 등)으로 바꿔 넘긴다.
// 감사(ADR-0006)는 JobAuditSink 자리로 받는다 — platform-audit이 아직 없어도 돌아야 하기 때문이다.

dependencies {
    // Flyway (Apache License 2.0): 모듈별 마이그레이션과 스키마마다의 이력 표(ADR-0005 결정 4가 이름으로 든 도구).
    // device-registry와 같은 판을 쓴다.
    "implementation"("org.flywaydb:flyway-core:11.20.0")
    "runtimeOnly"("org.flywaydb:flyway-database-postgresql:11.20.0")

    // SpotBugs 애너테이션 (LGPL-2.1, 컴파일 때만). 생성자로 받는 DataSource를 이유와 함께 표시한다(EI_EXPOSE_REP2).
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")

    "testImplementation"("org.postgresql:postgresql:42.7.9")
}

// 공유 PostgreSQL이 필요한 통합 테스트는 @Tag("postgres")로 가른다(device-registry·data-ingest-config와 같다).
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("postgres") }
}

tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "공유 PostgreSQL(deploy/compose)에 붙는 통합 테스트. DB는 clips_p1만 쓴다"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("postgres") }
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
}
