// data-store-clickhouse: ClickHouse 저장(StoreWriter)과 조회(ClickHouseEngine) (흐름 F, 작업 F9).
//
// DDL 생성기(…ddl), 저장(…writer, StoreWriter 이름 clickhouse), 조회(…query, QueryEngine 이름 clickhouse).
// ClickHouse에는 JDK HttpClient로 HTTP 인터페이스에 직접 붙는다(새 외부 의존성 0, 이유는 ClickHouseConnection 주석).
// 테이블 정의의 컬럼 목록은 :schema:model(스키마 생성물)에서 만들고,
// 저장소 쪽 선택(LowCardinality·인덱스·롤업·보관 기간)은 schema/ddl/clickhouse/storage.properties에서 읽는다.
// 생성물은 schema/ddl/clickhouse/{create.sql, drop.sql, columns.json}이다 (그 디렉터리의 README.md).

dependencies {
    // 공통·카테고리 필드, 모듈, 장비 칸 표. 외부 의존성이 0인 생성 모듈이다(schema/gen/java/build.gradle.kts).
    "implementation"(project(":schema:model"))
    // StoreWriter 경계 타입과 소비자 런너(C3). 패키지 dev.clipsplatform.data.store.
    "api"(project(":journal:java"))
    // QueryEngine 인터페이스와 IR 모델(H1). 이 모듈이 구현한다. 등록(조립)은 bootstrap이 한다(H4).
    "api"(project(":services:server:data-query"))

    // SpotBugs 애너테이션 (LGPL-2.1, 애너테이션만 쓰고 런타임에 들어가지 않는다). journal:java와 같은 이유·버전:
    // 재사용 버퍼·공유 연결처럼 일부러 한 설계를 규칙을 끄지 않고 코드 자리에서 이유와 함께 표시한다.
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
}

// 설정 캐시를 쓰므로 경로는 설정 시점에 값으로 잡아 둔다.
val ddlDir = rootProject.layout.projectDirectory.dir("schema/ddl/clickhouse")

// 힌트를 클래스패스 리소스로 넣는다. **원본 경로에서 가져온다** — 모듈 안에 복사본을 두면 두 벌이 되어 어긋난다.
// 클래스패스 경로는 StorageHints.RESOURCE와 같다.
tasks.named<ProcessResources>("processResources") {
    into("schema/ddl/clickhouse") {
        from(ddlDir) { include("storage.properties") }
    }
}

val sourceSets = the<SourceSetContainer>()

// 생성물을 다시 쓴다. 쓴 뒤 diff를 읽고 커밋한다.
tasks.register<JavaExec>("generateDdl") {
    group = "build"
    description = "schema/ddl/clickhouse의 DDL 생성물을 다시 쓴다"
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("dev.clipsplatform.data.store.clickhouse.ddl.DdlMain")
    args(ddlDir.asFile.absolutePath)
}

// 통합 테스트(공유 ClickHouse)는 @Tag("clickhouse")로 가른다.
// 기본 `test`(그리고 `./gradlew build`, CI)는 ClickHouse 없이 돌아야 하므로 이 태그를 뺀다.
tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("clickhouse") }
}

val integrationTest = tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "공유 ClickHouse(deploy/compose)에 붙는 통합 테스트. DB는 clips_f만 쓴다"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("clickhouse") }
    // 저장소 상태에 따라 결과가 달라지므로 캐시·UP-TO-DATE로 건너뛰지 않는다.
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
}

tasks.withType<Test>().configureEach {
    // DdlUpToDateTest가 커밋된 생성물과 다시 만든 것을 비교한다.
    systemProperty("clips.ddlDir", ddlDir.asFile.absolutePath)
    // 엔진 대조 테스트가 spec/ir/examples를 읽는다. spec/은 읽기만 한다.
    systemProperty("spec.dir", rootProject.file("spec").absolutePath)
    // 런너 통합 테스트가 C3의 공유 저널 픽스처를 읽는다(복사본으로).
    systemProperty("clips.storeScenarioDir", rootProject.file("journal/go/store/testdata").absolutePath)
    // 시스템 속성으로 넘긴 경로는 Gradle이 입력으로 보지 않는다. 생성물만 바뀌었을 때 테스트가
    // UP-TO-DATE로 건너뛰지 않게 입력으로 알린다.
    inputs.dir(ddlDir).withPropertyName("ddlDir").withPathSensitivity(PathSensitivity.RELATIVE)
    // 접속 정보는 환경 변수로만 받는다(CLICKHOUSE_URL, CLICKHOUSE_USER, CLICKHOUSE_PASSWORD).
    // 비밀번호를 빌드 파일·시스템 속성에 적지 않는다.
}
