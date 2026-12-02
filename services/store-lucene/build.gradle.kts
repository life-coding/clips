// store-lucene (PoC, 흐름 G, 작업 G1): Journal(received) → Lucene 색인, 그리고 원격 QueryEngine 프로토콜
// (spec/openapi/remote-query.yaml)로 조회를 연다. server는 이 프로세스에 HTTP로 붙는다(query-engine.md §9).

plugins {
    application
}

dependencies {
    // Journal 소비자 런너와 StoreWriter 경계 (C3).
    "implementation"(project(":journal:java"))
    // IR 모델·검증기·QueryEngine 인터페이스·원격 프로토콜 표기(RemoteWire). 같은 IR을 같은 코드로 읽어야
    // ClickHouse와 같은 조건으로 비교된다(D3). 기준 구현 InMemoryQueryEngine도 여기 있어 대조 테스트에 쓴다.
    "implementation"(project(":services:server:data-query"))
    // field_id → 이름·타입 (A2 생성물). 필드 이름을 이 모듈에 복사하지 않는다(ADR-0009).
    "implementation"(project(":schema:model"))

    // Apache Lucene core (Apache License 2.0). 이 PoC가 비교하려는 저장소 그 자체다(docs/architecture.md §5.3).
    // core만 쓴다: keyword·point·doc values·wildcard·prefix·term range 질의가 모두 core에 있다.
    "implementation"("org.apache.lucene:lucene-core:10.6.0")

    // SpotBugs 애너테이션 (LGPL-2.1, 컴파일에만 쓰고 런타임에 들어가지 않는다). journal:java의 ConsumerRunner가
    // 이 애너테이션을 달고 있어, 없으면 javac가 클래스 파일을 읽으며 경고하고 -Werror가 빌드를 멈춘다
    // (journal/java/build.gradle.kts와 같은 이유). 이 모듈의 의도적 공유(재사용 행)에도 이유를 적는 데 쓴다.
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
}

application {
    mainClass.set("dev.clipsplatform.data.lucene.StoreLuceneMain")
}

tasks.withType<Test>().configureEach {
    // 대조 테스트가 spec/ir/examples/를 읽는다. 경로를 소스에 하드코딩하지 않는다.
    systemProperty("spec.dir", rootProject.file("spec").absolutePath)
    inputs.dir(rootProject.file("spec/ir"))
        .withPropertyName("irSpec")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // 소비자 런너 통합 테스트가 C3의 Go 픽스처 저널을 복사해 쓴다.
    systemProperty(
        "clips.storeScenarioDir",
        rootProject.file("journal/go/store/testdata").absolutePath,
    )
}
