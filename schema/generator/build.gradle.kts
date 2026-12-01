// 스키마 코드 생성기 (흐름 A). 입력은 schema/의 선언형 콘텐츠와 log-schema.json,
// 출력은 schema/gen/go의 Go 코드와 src/generated/java의 Java 코드다.
// 생성 방법과 다른 흐름의 사용법은 schema/README.md에 있다.

dependencies {
    // Jackson Databind (Apache License 2.0): 콘텐츠 JSON과 1.1MB짜리 원천 스키마를 읽는다.
    // 생성기만 쓰는 의존성이고 생성 결과물(Go·Java)에는 들어가지 않는다.
    "implementation"("com.fasterxml.jackson.core:jackson-databind:2.18.2")
}

// 생성한 Java를 같은 모듈에서 컴파일한다. 생성 코드가 깨지면 빌드가 실패해야 하기 때문이다.
// 별도 모듈(schema:model)로 빼는 것이 낫지만 settings.gradle.kts는 흐름 A의 담당 디렉터리가 아니다.
sourceSets {
    named("main") {
        java.srcDir("src/generated/java")
    }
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
    // 골든 기대값을 다시 쓰는 스위치. 사람이 일부러 켜고 diff를 읽은 뒤 커밋한다
    // (schema/generator/src/test/java/.../GoldenTest.java 참고).
    systemProperty("clips.writeGolden", providers.systemProperty("clips.writeGolden").getOrElse("false"))
}
