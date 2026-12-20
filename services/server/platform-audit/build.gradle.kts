// platform-audit: 감사로그 모델과 트랜잭션 아웃박스 (ADR-0006).
//
// platform 스키마를 platform-job과 함께 쓴다(ADR-0005 §1 — platform-* 전부가 스키마 하나다).
// 그래서 마이그레이션 판 번호가 한 줄이다: V1(job), V2(audit_outbox). AuditSchema 주석 참고.
//
// **platform-job에 기대지 않는다.** JobAuditSink 구현(작업 감사)은 조립하는 쪽(bootstrap)이 만든다 —
// device-registry의 ConfigChangeLog를 data-ingest-config가 구현하고 bootstrap이 잇는 것과 같은 방식이다.
// 같은 계층 안에 쓸데없는 방향을 만들지 않기 위해서다.

dependencies {
    "implementation"("org.flywaydb:flyway-core:11.20.0")
    "runtimeOnly"("org.flywaydb:flyway-database-postgresql:11.20.0")

    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")

    "testImplementation"("org.postgresql:postgresql:42.7.9")

    // **테스트에서만** platform-job을 올린다. 제품 의존이 아니다.
    //
    // 왜 필요한가: platform 스키마의 판 번호가 한 줄이라(V1=job, V2=audit_outbox) Flyway가 V1 없이 V2만 보면
    // 나중에 V1이 나타날 때 "순서를 벗어난 판"으로 기동을 막는다. 운영에서는 bootstrap이 두 모듈을 모두
    // 올리므로 둘 다 보이지만, 이 모듈만 테스트할 때는 V1이 클래스패스에 없다. 그래서 테스트에만 붙인다.
    "testRuntimeOnly"(project(":services:server:platform-job"))
}

tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("postgres") }
}

tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "공유 PostgreSQL(deploy/compose)에 붙는 통합 테스트. DB는 clips_p2만 쓴다"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("postgres") }
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
}
