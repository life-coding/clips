// app-visibility-report: 보고서 (흐름 H, 작업 H38, docs/spec/report.md 확정 v1 §4.10).
//
// 예약·이력 저장(PostgreSQL visibility 스키마), 생성 작업(report.generate — 위젯 질의 → 문서 모델 → PDF·xlsx → 파일 → 메일),
// 다시 보내기 작업(report.deliver), 예약 깨우기(platform-scheduler), 위젯 해석(보고서 위젯 종류만 — RP-D2), API /api/v1/reports/*.
// 계층: app → data(질의·콘텐츠·메일·시스템 알람) → platform(작업·스케줄러·그리기·감사) (ADR-0001). 같은 계층 앱(app-visibility-search)을
// 보지 않는다 — 콘텐츠 해석(ContentBoards)은 data-query에 있다. HTTP는 모른다 — 바인딩은 bootstrap이 한다.

dependencies {
    // 설정 백업 범위 등록(작업 OP2, operations.md §4.6.1·OP-Q11 ①): 이 모듈이 BackupSection으로 "내 표"를 내놓는다.
    "api"(project(":services:server:platform-backup"))
    // 위젯 정의 펼치기(ContentBoards)·질의 실행(QueryExecutor)·IR·최소 JSON·표시 사전.
    "implementation"(project(":services:server:data-query"))
    // 알림 채널 메일(ChannelMail)과 보고서 시스템 알람(RP-D10·D11). 같은 프로젝트의 아래 계층이다 — 새 외부 의존성이 아니다.
    "implementation"(project(":services:server:data-alerting"))
    "implementation"(project(":services:server:platform-job"))
    // 장비 끊김 기록(H39, RP-R10): 보고서 머리 "n대 수신 끊김"과 device_outages 항목. 아래 계층(device-*)이다(ADR-0001).
    "implementation"(project(":services:server:device-registry"))
    // 공개 면에 나온다(ReportSettings의 RenderLimits, Reports.scheduledWork의 ScheduledWork) — 조립이 같은 타입을 본다.
    "api"(project(":services:server:platform-scheduler"))
    "api"(project(":services:server:platform-report"))
    // 감사(ADR-0006): 예약 저장·다시 보내기(RP-D8)를 변경과 같은 트랜잭션에 남긴다.
    "implementation"(project(":services:server:platform-audit"))

    // Flyway (Apache License 2.0): visibility 스키마에 이 모듈 전용 이력 표. 다른 모듈과 같은 판.
    "implementation"("org.flywaydb:flyway-core:11.20.0")
    "runtimeOnly"("org.flywaydb:flyway-database-postgresql:11.20.0")
    // SpotBugs 애너테이션 (LGPL-2.1, 컴파일 때만).
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")

    // 테스트: 공유 PostgreSQL(clips_h38) 드라이버(BSD-2-Clause, server와 같은 판), PDF를 다시 읽는 PDFBox(Apache-2.0, 제품 의존과 같은 판).
    "testImplementation"("org.postgresql:postgresql:42.7.8")
    "testImplementation"("org.apache.pdfbox:pdfbox:3.0.8")
    "testImplementation"(project(":schema:model"))
}

val sourceSets = the<SourceSetContainer>()

tasks.withType<Test>().configureEach {
    // 위젯 해석 골든(spec/content/report-goldens.json, RP-D2)을 읽는다. 경로를 소스에 하드코딩하지 않는다.
    systemProperty("spec.dir", rootProject.file("spec").absolutePath)
    inputs.dir(rootProject.file("spec/content")).withPropertyName("specContent").withPathSensitivity(PathSensitivity.RELATIVE)
}

// 공유 PostgreSQL이 필요한 통합 테스트는 @Tag("postgres")로 가른다.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("postgres") }
}

tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "공유 PostgreSQL(deploy/compose)에 붙는 보고서 통합 테스트. DB는 clips_h38만 쓴다"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("postgres") }
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
}
