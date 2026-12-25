// data-query: 검색 DSL → IR → QueryEngine (흐름 H, 작업 H1·H2).
//
// IR(JSON)을 읽고 쓰는 데 필요한 만큼의 최소 JSON 구현을 모듈 안에 둔다(dev.clipsplatform.data.query.json).
// ClickHouse·Lucene·SQL 개념은 들어오지 않는다.

dependencies {
    // 스키마 레지스트리의 생성물(H2). 외부 의존성이 0인 모듈이고(schema/gen/java/build.gradle.kts),
    // 필드 색인·모듈·장비 유형 사전을 클래스패스 리소스로 담고 있다. 필드 이름 목록을 이 모듈에 복사하지 않는다.
    "implementation"(project(":schema:model"))

    // 내보내기를 작업으로 돌린다 (SS-D17, ADR-0007). 데이터 계층 → 플랫폼 공통은 허용 방향이다(ADR-0001).
    "implementation"(project(":services:server:platform-job"))

    // 설정 백업 범위 등록(J42 후속, operations.md §4.6.1): 저장된 검색 표를 BackupSection으로 내놓는다. 데이터 계층 → 플랫폼 공통은 허용 방향이다(ADR-0001).
    "api"(project(":services:server:platform-backup"))

    // 저장된 검색(J42): data 스키마에 표 하나. Flyway (Apache License 2.0)는 data-alerting·data-ingest-config와 같은 버전이다 —
    // 새 외부 의존성이 아니다. JDBC 드라이버는 조립(bootstrap)이 이미 싣는다.
    "implementation"("org.flywaydb:flyway-core:11.20.0")
    "runtimeOnly"("org.flywaydb:flyway-database-postgresql:11.20.0")
    // PostgreSQL JDBC 드라이버 (BSD-2-Clause): 통합 테스트(@Tag("postgres"))가 공유 PostgreSQL의 clips_j42에 붙는다.
    "testImplementation"("org.postgresql:postgresql:42.7.8")
}

// AN-K3(H39): 원천 attacks의 레코드 카테고리(spec/ir/sources.json)와 개체 종류 기본(storage.properties entity.*)을 코드 상수 대신
// 리소스로 읽는다(source/SourceDefaults). **원본 경로에서 가져온다** — 복사본을 두면 두 벌이 되어 어긋난다.
val specIrDir = rootProject.layout.projectDirectory.dir("spec/ir")
val clickhouseDdlDir = rootProject.layout.projectDirectory.dir("schema/ddl/clickhouse")
tasks.named<ProcessResources>("processResources") {
    into("spec/ir") {
        from(specIrDir) { include("sources.json") }
    }
    into("schema/ddl/clickhouse") {
        from(clickhouseDdlDir) { include("storage.properties") }
    }
}

val sourceSets = the<SourceSetContainer>()

tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("postgres") }
}

tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "공유 PostgreSQL(deploy/compose)에 붙는 통합 테스트. DB는 clips_j42만 쓴다"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("postgres") }
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
}

tasks.withType<Test>().configureEach {
    // 테스트가 spec/의 원본(IR 스키마, 예제 16개)을 읽어 구현과 대조한다. 경로를 소스에 하드코딩하지 않는다.
    systemProperty("spec.dir", rootProject.file("spec").absolutePath)
    // spec/이 바뀌면 테스트를 다시 돌린다. 경로만 넘기면 Gradle이 입력으로 보지 않아 CI 캐시가 옛 성공을 재사용했다(S28 cidr 때 실제로 놓쳤다).
    inputs.dir(rootProject.file("spec")).withPropertyName("specDir").withPathSensitivity(PathSensitivity.RELATIVE)
}
