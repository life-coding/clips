// 스키마 코드 생성기 (흐름 A). 입력은 schema/의 선언형 콘텐츠와 log-schema.json,
// 출력은 schema/gen/go의 Go 코드와 schema/gen/java의 Java 코드다.
// 생성 Java는 이 모듈이 아니라 :schema:model(schema/gen/java)이 컴파일한다(작업 A2).
// 생성 방법과 다른 흐름의 사용법은 schema/README.md에 있다.

dependencies {
    // 매핑 제안 엔진 + 콘텐츠 해석기(Content·Model·TypeTable·OcsfSchema·SourceSchema). 생성기도 같은 해석기로 콘텐츠를 읽는다(J44에서 옮김).
    "api"(project(":schema:suggest"))
    // Jackson Databind (Apache License 2.0): 콘텐츠 JSON과 1.1MB짜리 원천 스키마를 읽는다.
    // 생성기만 쓰는 의존성이고 생성 결과물(Go·Java)에는 들어가지 않는다.
    "implementation"("com.fasterxml.jackson.core:jackson-databind:2.18.2")
    // SnakeYAML (Apache License 2.0): 테스트에서 spec/openapi/*.yaml을 읽어 생성한 사전·프리셋이
    // spec의 Dictionary·SearchPreset 모양을 통과하는지 본다(작업 A3). 같은 버전을 server 테스트가 이미 쓴다.
    "testImplementation"("org.yaml:snakeyaml:2.3")
    // 생성된 표(:schema:model)만으로 골든을 재현하는 테스트가 쓴다(작업 A4, MappingTableTest).
    // 커밋된 생성물을 컴파일하므로 생성물이 낡으면 GeneratedArtifactsUpToDateTest가 먼저 알린다.
    "testImplementation"(project(":schema:model"))
}

// SpotBugs는 루트 build.gradle.kts가 켠다(F8). 제외 목록만 이 모듈에서 지정한다.
// 무엇을 왜 뺐는지는 spotbugs-exclude.xml의 주석에 규칙 단위로 적혀 있다.
spotbugs {
    excludeFilter.set(layout.projectDirectory.file("spotbugs-exclude.xml"))
}

// 설정 캐시를 쓰므로 경로는 설정 시점에 값으로 잡아 둔다.
val schemaDir = rootProject.layout.projectDirectory.dir("schema")
val specDir = rootProject.layout.projectDirectory.dir("spec")

tasks.register<JavaExec>("generate") {
    group = "build"
    description = "콘텐츠에서 field_id 대장, module_id 사전, Go·Java 코드를 다시 만든다"
    mainClass.set("dev.clipsplatform.schema.GeneratorMain")
    classpath = sourceSets["main"].runtimeClasspath
    args(schemaDir.asFile.absolutePath, "write")
}

tasks.withType<Test>().configureEach {
    // 테스트가 콘텐츠와 spec/을 읽는다. 네트워크·외부 서비스는 쓰지 않는다 (AGENTS.md §6).
    systemProperty("clips.schemaDir", schemaDir.asFile.absolutePath)
    systemProperty("clips.specDir", specDir.asFile.absolutePath)
    // spec/이 바뀌면 테스트를 다시 돌린다. 경로만 넘기면 Gradle이 입력으로 보지 않아 CI 캐시가 옛 성공을 재사용했다(S28 cidr 때 실제로 놓쳤다).
    inputs.dir(rootProject.file("spec")).withPropertyName("specDir").withPathSensitivity(PathSensitivity.RELATIVE)
    // 골든 기대값을 다시 쓰는 스위치. 사람이 일부러 켜고 diff를 읽은 뒤 커밋한다
    // (schema/generator/src/test/java/.../GoldenTest.java 참고).
    systemProperty("clips.writeGolden", providers.systemProperty("clips.writeGolden").getOrElse("false"))
}

// OCSF 사전 스냅샷을 다시 만든다(작업 A6). 빌드·generate는 이 작업을 부르지 않는다 — 빌드는 오프라인이다.
// OCSF 버전을 올릴 때만 사람이 받은 ocsf-schema 저장소를 가리켜 돌린다 (schema/README.md §12).
// 예: ./gradlew :schema:generator:ocsfSnapshot -PocsfDir=/tmp/ocsf-schema -PocsfTag=v1.10.0 -PocsfCommit=<sha>
tasks.register<JavaExec>("ocsfSnapshot") {
    group = "build"
    description = "받아 둔 OCSF 스키마 저장소에서 schema/ocsf/<버전>/snapshot.json을 만든다"
    mainClass.set("dev.clipsplatform.schema.OcsfSnapshotBuilder")
    classpath = sourceSets["main"].runtimeClasspath
    val ocsfDir = providers.gradleProperty("ocsfDir")
    val ocsfTag = providers.gradleProperty("ocsfTag")
    val ocsfCommit = providers.gradleProperty("ocsfCommit")
    val ocsfOut = providers.gradleProperty("ocsfOut")
        .orElse(schemaDir.file("ocsf/1.10.0/snapshot.json").asFile.absolutePath)
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(ocsfDir.get(), ocsfOut.get(), ocsfTag.get(), ocsfCommit.get())
    })
}

// 매핑 초안과 검토 보고서를 만든다(작업 A7). 출력은 schema/model/mappings-draft/ — 생성기·빌드는 이 디렉터리를 읽지 않는다.
// 규칙 기반·결정적이고 네트워크를 쓰지 않는다. 사용법은 schema/generator/README.md.
tasks.register<JavaExec>("mappingDraft") {
    group = "build"
    description = "log-schema.json의 모듈마다 매핑 초안과 검토 보고서(REPORT.md)를 다시 만든다"
    mainClass.set("dev.clipsplatform.schema.suggest.MappingDraftMain")
    classpath = sourceSets["main"].runtimeClasspath
    args(schemaDir.asFile.absolutePath, "write")
}

tasks.register<JavaExec>("mappingDraftCheck") {
    group = "verification"
    description = "커밋된 매핑 초안·보고서가 지금 콘텐츠로 다시 만든 것과 바이트 단위로 같은지 본다"
    mainClass.set("dev.clipsplatform.schema.suggest.MappingDraftMain")
    classpath = sourceSets["main"].runtimeClasspath
    args(schemaDir.asFile.absolutePath, "check")
}
