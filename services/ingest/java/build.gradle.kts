// ingest의 Java 구현 (흐름 E, 작업 E1). Go 구현(services/ingest/go, D1)과 같은 범위·입력·출력이다.
//
// 수신(Syslog UDP·TCP, HTTP 수집 API) → 파서 선택 → CSV·LEEF 파싱 → 정규화 → Journal append.
// 외부 의존성은 저장소 안 모듈뿐이다. HTTP 서버는 JDK의 jdk.httpserver를 쓴다(새 의존성 없음).

plugins {
    application
}

// 왜 group을 바꾸는가: 이 프로젝트의 이름(java)이 :journal:java와 같다. Gradle은 프로젝트 의존을 group:name으로
// 알아보므로 group까지 같으면 :journal:java 의존이 자기 자신으로 풀려 순환 의존이 된다. settings.gradle.kts의
// 모듈 이름은 F6 담당이라 여기서는 group만 가른다.
group = "${providers.gradleProperty("projectGroup").get()}.ingest"

dependencies {
    // 파서 정의·칸 표·매핑 표·사전(생성물, 외부 의존성 0).
    "implementation"(project(":schema:model"))
    // Journal writer(C4)·reader·소비자 런너(C3).
    "implementation"(project(":journal:java"))
    // ClickHouse 저장(F9의 StoreWriter). 두 벌 만들지 않는다. data.ingest → data.store는 같은 데이터 플랫폼 계층 안에서
    // 아래로 가는 의존이다(ADR-0001). 그 모듈의 README §1이 "store 소비자를 돌리는 프로세스(server 또는 ingest-java)"로 적었다.
    "implementation"(project(":services:server:data-store-clickhouse"))

    // SpotBugs 애너테이션 (LGPL-2.1, 애너테이션만 쓰고 런타임에 들어가지 않는다). journal/java와 같은 이유로
    // 재사용 버퍼를 일부러 공유하는 자리에 이유를 붙인다.
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
}

// 같은 이유로(프로젝트 이름 java가 :journal:java와 같다) 배포 묶음의 lib/에서 jar 이름이 겹친다. 이 모듈의 jar 이름을 가른다.
tasks.named<Jar>("jar") {
    archiveBaseName.set("ingest-java")
}

application {
    mainClass.set("dev.clipsplatform.data.ingest.app.IngestMain")
    applicationName = "ingest-java"
}

val sourceSets = the<SourceSetContainer>()

// 통합 테스트(loggen 빌드에 Go 툴체인, ClickHouse)는 @Tag("integration")으로 가른다.
// 기본 `test`(그리고 `./gradlew build`, CI)는 외부 도구 없이 돌아야 하므로 이 태그를 뺀다.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("integration") }
}

tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "loggen(Go) → ingest-java 왕복 통합 테스트. go가 PATH에 있어야 한다"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("integration") }
    // store 소비자 런너(C3)가 배치를 디코딩한 뷰로 들고 있어(max-batch-records 10000 → 뷰 16384개, 필드 뷰 약 130만 개)
    // 그것만 힙 400MB 가까이 쓴다. 기본 512MB에서는 여유가 없어 ClickHouse HttpClient가 OOM으로 죽는다. E1 결과 절 참조.
    maxHeapSize = "1g"
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
}

tasks.withType<Test>().configureEach {
    // 골든 샘플(schema/golden)과 loggen 소스(tools/)를 찾을 저장소 루트.
    systemProperty("clips.repoRoot", rootProject.projectDir.absolutePath)
    // 시스템 속성으로 넘긴 경로는 Gradle이 입력으로 보지 않는다. 골든만 바뀌었을 때 테스트가
    // UP-TO-DATE로 건너뛰지 않게 입력으로 알린다.
    inputs.dir(rootProject.file("schema/golden"))
        .withPropertyName("golden")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
