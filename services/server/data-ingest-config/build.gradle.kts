// data-ingest-config: 수신 설정의 단일 기준 (흐름 H, 작업 H9). PostgreSQL `data` 스키마의 수신 설정 표를 맡는다.
//
// 리스너·사용자 장비 유형·로그 유형 활성판·설정 리비전을 저장하고, 장비 대장(device-registry)과 묶어 번호 붙은 스냅샷을
// ingest에 내준다(docs/spec/ingest-config.md §4.4·§4.5·§4.7, spec/openapi/ingest-config.yaml). 변경 알림은 PostgreSQL
// LISTEN/NOTIFY다(ADR-0010 결정 2). 계층: data → device(device-registry)만 본다(ADR-0001).

dependencies {
    // 장비 대장. 스냅샷의 devices[]와 장비 유형 폐기 검사에 쓰고, 이 모듈은 그 인터페이스(ConfigChangeLog,
    // DeviceReferences)를 구현한다.
    "api"(project(":services:server:device-registry"))
    // 최소 JSON 트리(dev.clipsplatform.data.query.json). 같은 데이터 계층이다. 스냅샷 본문·정규화(RFC 8785)에 쓴다.
    "api"(project(":services:server:data-query"))
    // 콘텐츠 팩: 내장 장비 유형 사전, 내장 로그 유형(파서 정의 id), schema_version(리비전의 바닥, IC-D12).
    "implementation"(project(":schema:model"))

    // Flyway (Apache License 2.0): device-registry와 같은 이유·버전. data 스키마의 이력 표를 따로 둔다(ADR-0005 결정 4).
    "implementation"("org.flywaydb:flyway-core:11.20.0")
    "runtimeOnly"("org.flywaydb:flyway-database-postgresql:11.20.0")
    // PostgreSQL JDBC 드라이버 (BSD-2-Clause): LISTEN 알림을 받는 API(PGConnection.getNotifications)가 드라이버에만 있다.
    "implementation"("org.postgresql:postgresql:42.7.8")
    // SpotBugs 애너테이션 (LGPL-2.1, 컴파일 때만 — 런타임에 들어가지 않는다). data-store-clickhouse와 같은 이유·버전:
    // 여러 서비스가 함께 쓰는 데이터 소스·서비스 객체를 생성자로 받는 자리(EI_EXPOSE_REP2)를 이유와 함께 표시한다.
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
}

val sourceSets = the<SourceSetContainer>()

// 공유 PostgreSQL이 필요한 통합 테스트는 @Tag("postgres")로 가른다(device-registry와 같다).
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
}

tasks.withType<Test>().configureEach {
    // 스냅샷 대조 테스트가 spec/openapi 원본을 읽는다. 경로를 소스에 하드코딩하지 않는다.
    systemProperty("spec.dir", rootProject.file("spec").absolutePath)
}
