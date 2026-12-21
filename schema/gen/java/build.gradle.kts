// 생성된 Java 코드 모듈 :schema:model (작업 A2). main 소스는 전부 생성물이다 — 손으로 고치지 않는다.
// 생성: ./gradlew :schema:generator:generate  (schema/README.md §2)
//
// 왜 생성기와 다른 모듈인가: 이 코드는 데이터 경로(ingest)와 server(data-*)가 쓴다.
// 생성기 모듈에 두면 쓰는 쪽이 생성기 의존성(Jackson)까지 끌고 간다.
// 그래서 이 모듈은 **외부 의존성 0**이다. 여기에 dependencies를 더하지 않는다(테스트용 JUnit만 루트가 붙인다).
//
// 생성물이 깨지면 이 모듈의 컴파일이 실패한다(루트 build.gradle.kts의 -Werror 포함).
// 생성물이 콘텐츠와 어긋나는지는 :schema:generator의 GeneratedArtifactsUpToDateTest가 본다.

// 설정 캐시를 쓰므로 경로는 설정 시점에 값으로 잡아 둔다. 이 모듈은 schema/gen/java에 있다.
val schemaDir = layout.projectDirectory.dir("../..")

// schema/ 콘텐츠 일부를 jar에 클래스패스 리소스로 넣는다(H2가 field-index.json을 읽는다).
// **원본 경로에서 가져온다.** 모듈 안에 복사본을 두면 두 벌이 되어 어긋난다.
// 클래스패스 경로는 "schema/" + schema/ 기준 상대 경로이고, 쓰는 쪽 상수는 생성된 SchemaResources다.
// 목록의 단일 출처는 생성기의 JavaEmitter.CLASSPATH_RESOURCES다. 여기 목록이 어긋나면
// SchemaResourcesTest가 실패한다.
tasks.named<ProcessResources>("processResources") {
    into("schema") {
        from(schemaDir) {
            include(
                "model/field-index.json",
                "dictionaries/module-id.json",
                "dictionaries/device-type.json",
                "gen/json/dictionaries.json",
                "gen/json/search-presets.json",
                "gen/json/content-pack.json",
                "gen/json/alert-rules.json",
            )
        }
    }
}

tasks.withType<Test>().configureEach {
    // SchemaResourcesTest가 jar 속 리소스를 원본과 바이트 단위로 비교한다.
    systemProperty("clips.schemaDir", schemaDir.asFile.absolutePath)
}

// SpotBugs는 루트 build.gradle.kts가 켠다(F8). 제외 목록만 이 모듈에서 지정한다.
// 무엇을 왜 뺐는지는 spotbugs-exclude.xml의 주석에 규칙 단위로 적혀 있다.
spotbugs {
    excludeFilter.set(layout.projectDirectory.file("spotbugs-exclude.xml"))
}
