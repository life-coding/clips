// Journal reader (Java). 작업 문서: docs/plan/tasks/C1.md §2
//
// Go writer가 쓴 세그먼트를 읽는다. 형식은 spec/journal/segment-format.md다.

dependencies {
    // lz4-java (Apache License 2.0): 블록 payload의 LZ4 **raw block** 압축 해제.
    //
    // 왜 이 라이브러리인가: spec/journal/segment-format.md §4.4가 Java 쪽 구현으로
    // lz4-java를 **지정한다**. 형식이 프레임이 아니라 raw block이므로 프레임 기반
    // API(LZ4FrameInputStream)가 아니라 LZ4SafeDecompressor를 쓴다.
    "implementation"("org.lz4:lz4-java:1.8.0")

    // SpotBugs 애너테이션 (LGPL-2.1, 애너테이션만 쓰고 런타임에 들어가지 않는다).
    //
    // 왜 필요한가: 이 reader는 **버퍼를 일부러 공유한다**(zero-copy 뷰). SpotBugs의
    // EI_EXPOSE_REP은 그것을 결함으로 보는데, 여기서는 C1 §2가 요구한 설계다. 규칙을
    // 끄는 대신 코드 자리에 @SuppressFBWarnings로 이유를 적는다 — 필터 파일에 모으면
    // 왜 괜찮은지가 코드에서 멀어진다 (docs/coding-rules.md §2.2).
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    // 테스트 컴파일에도 올린다. 애너테이션의 보존 정책이 CLASS라 javac가 제품 클래스를
    // 읽을 때 타입을 찾는데, 없으면 경고가 나고 루트 빌드의 -Werror가 그것을 오류로
    // 올린다 (build.gradle.kts).
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
}

tasks.withType<Test>().configureEach {
    // 언어 호환 테스트가 Go writer가 쓴 픽스처를 찾을 수 있게 한다.
    //
    // 왜 픽스처를 쓰는가: CI의 java 잡에는 Go 툴체인이 없고 go 잡에는 JDK가 없다
    // (.github/workflows/ci.yml). 테스트가 상대 언어를 실행하려 하면 둘 중 하나는 반드시
    // 돌지 못한다. 그래서 Go writer가 쓴 세그먼트를 커밋하고, 그것이 낡지 않았는지는
    // Go 쪽 TestFixtureIsCurrent가 지킨다 (journal/go/fixture_test.go).
    systemProperty(
        "clips.journal.fixtureDir",
        rootProject.file("journal/testdata").absolutePath,
    )

    // Java writer가 쓴 언어 호환 픽스처(C4). Go reader가 읽는 쪽이라 journal/go/testdata에 둔다.
    // JavaWrittenFixtureTest가 지금 writer 출력과 바이트 비교해 낡지 않았는지 지키고, 다시 만들 때는
    // `./gradlew :journal:java:test --tests '*JavaWrittenFixtureTest*' -PupdateJavaFixture=true`.
    systemProperty(
        "clips.journal.javaFixtureDir",
        rootProject.file("journal/go/testdata").absolutePath,
    )
    if (providers.gradleProperty("updateJavaFixture").orNull == "true") {
        systemProperty("clips.journal.updateJavaFixture", "true")
        outputs.upToDateWhen { false }
    }
    // fileTree는 디렉터리가 아직 없어도(처음 만들 때) 입력으로 받는다.
    inputs.files(rootProject.fileTree("journal/go/testdata/java-written-v1"))
        .withPropertyName("javaFixture")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // RecordProtoFieldNumberTest가 디코더 상수를 대조할 기준(spec/journal/record.proto)을 찾는다.
    // schema:generator의 clips.specDir과 같은 이름·방식이다. spec/은 읽기만 한다.
    systemProperty(
        "clips.specDir",
        rootProject.file("spec").absolutePath,
    )

    // 소비자 런너의 공유 시나리오 표와 그 저널 픽스처(C3). Go 런너 테스트와 **같은 파일**을 읽어
    // 두 런너의 동작이 갈라지지 않게 한다. Go writer가 만들고 Go 쪽 TestScenarioFixtureIsCurrent가
    // 낡지 않았는지 지킨다(journal/go/store/fixture_test.go). 위 fixtureDir과 같은 이유로 커밋한다.
    systemProperty(
        "clips.storeScenarioDir",
        rootProject.file("journal/go/store/testdata").absolutePath,
    )
    inputs.dir(rootProject.file("journal/go/store/testdata"))
        .withPropertyName("storeScenarios")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // Go↔Java writer 잠금 교차 테스트(C5). CrossLanguageWriterLockTest가 저장소 루트에서
    // journal/go/internal/writerlockprobe를 go build한다. Go가 없으면 그 테스트는 건너뛴다.
    // Go 잠금 코드가 바뀌면 다시 돌도록 입력으로 알린다.
    systemProperty("clips.repoRoot", rootProject.projectDir.absolutePath)
    inputs.files(
        rootProject.fileTree("journal/go") {
            include("writerlock*.go", "writer.go", "internal/writerlockprobe/**")
        },
    ).withPropertyName("goWriterLock").withPathSensitivity(PathSensitivity.RELATIVE)

    // BatchMemoryTest(C6)가 런너 배치 메모리를 잴 대표 레코드로 골든 traffic_allow를 읽는다(읽기만 한다).
    inputs.dir(rootProject.file("schema/golden/traffic_allow"))
        .withPropertyName("goldenTrafficAllow")
        .withPathSensitivity(PathSensitivity.RELATIVE)

    // 테스트가 읽는 저장소 파일을 입력으로 알린다. 시스템 속성으로 넘긴 경로는 Gradle이
    // 입력으로 보지 않으므로, 없으면 record.proto나 픽스처만 바뀌었을 때 테스트가
    // UP-TO-DATE로 건너뛰어진다 — C2가 막으려는 "통과한 채로 어긋남"이 빌드 캐시에서 다시 생긴다.
    inputs.file(rootProject.file("spec/journal/record.proto"))
        .withPropertyName("recordProto")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.dir(rootProject.file("journal/testdata"))
        .withPropertyName("fixtures")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}
