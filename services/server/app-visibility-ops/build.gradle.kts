// app-visibility-ops: 운영 API `/api/v1/ops/*` (흐름 H, 작업 H6).
//
// 파이프라인 지표 수집(각 프로세스의 GET /internal/metrics → PipelineSnapshot 링버퍼), SSE 스트림, 리스너 조회,
// 부하 생성(loggen) 제어 위임. 형식은 spec/openapi/ops-metrics.yaml이다.
//
// 왜 app 계층인가(ADR-0001): 이 모듈은 PoC 콘솔(visibility 제품) 화면이 부르는 HTTP 엔드포인트를 모으는 입구다.
// 데이터 플랫폼에 기능을 더하지 않고, 다른 프로세스가 spec으로 내놓은 지표·제어 API를 읽어 화면 모양으로 합칠 뿐이다.
// 아래 계층에서 이 모듈을 쓸 일이 없다. 같은 제품(visibility)의 app-visibility-search에서 요청·응답 값
// (ApiRequest·ResponseSink·Problem)을 가져와 쓴다 — HTTP 바인딩(bootstrap)이 두 API를 같은 길로 묶기 위해서다.
// 같은 제품 앱 안의 의존이라 ArchUnit의 "제품 앱끼리 의존 금지"(app.<도메인> 단위)에 걸리지 않는다.

dependencies {
    "api"(project(":services:server:app-visibility-search"))
    // 수신 설정(S5·H9): 리스너 저장, 장비 대장, 장비 유형, 설정 리비전, 후보 합산. app → data → device 방향이다(ADR-0001).
    "api"(project(":services:server:data-ingest-config"))
    // 상태 평가기 입력 모양(HealthReading, 작업 H32). 수집기가 모은 값을 알람 판정기에 옮긴다 — app → data 방향이다(ADR-0001).
    "api"(project(":services:server:data-alerting"))
    // 수신 설정·장비 변경의 감사(작업 P5): 변경과 같은 트랜잭션에 감사 아웃박스를 쓴다(TransactionAudit·AuditLog).
    "implementation"(project(":services:server:platform-audit"))
    // ingest 내부 API(/internal/quarantine*)에 공유 토큰을 보낸다(FX10). 조립(bootstrap)이 ConfigWiring으로 넘긴다.
    "api"(project(":services:server:platform-internal-auth"))
    // SpotBugs 애너테이션 (LGPL-2.1, 컴파일 때만): data-ingest-config·device-registry 클래스가 달고 있어 없으면 javac가
    // classfile 경고를 내고 -Werror로 실패한다(bootstrap과 같은 이유). 런타임에는 들어가지 않는다.
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")

    // SnakeYAML (Apache License 2.0): 테스트에서 spec/openapi/ops-metrics.yaml을 읽어 응답 모양을 대조한다.
    // app-visibility-search와 같은 버전이다. 제품 코드는 YAML을 읽지 않는다.
    "testImplementation"("org.yaml:snakeyaml:2.3")
    // PostgreSQL JDBC 드라이버 (BSD-2-Clause): 통합 테스트(@Tag("postgres"))가 공유 PostgreSQL의 clips_h9에 붙는다.
    "testImplementation"("org.postgresql:postgresql:42.7.8")
}

val sourceSets = the<SourceSetContainer>()

// 공유 PostgreSQL이 필요한 테스트는 @Tag("postgres")로 가른다. 기본 `test`(그리고 `./gradlew build`, CI)는 DB 없이 돈다.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("postgres") }
}

tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "공유 PostgreSQL(deploy/compose)에 붙는 통합 테스트. DB는 clips_h9만 쓴다"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("postgres") }
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
    // 같은 DB(clips_h9)의 스키마를 지우고 다시 만드는 테스트끼리 겹쳐 돌지 않게 한다(org.gradle.parallel=true).
    mustRunAfter(":services:server:data-ingest-config:integrationTest")
}

tasks.withType<Test>().configureEach {
    // 테스트가 spec/openapi의 원본을 읽는다. 경로를 소스에 하드코딩하지 않는다.
    systemProperty("spec.dir", rootProject.file("spec").absolutePath)
}
