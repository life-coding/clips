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
}

tasks.withType<Test>().configureEach {
    // 테스트가 spec/의 원본(IR 스키마, 예제 16개)을 읽어 구현과 대조한다. 경로를 소스에 하드코딩하지 않는다.
    systemProperty("spec.dir", rootProject.file("spec").absolutePath)
    // spec/이 바뀌면 테스트를 다시 돌린다. 경로만 넘기면 Gradle이 입력으로 보지 않아 CI 캐시가 옛 성공을 재사용했다(S28 cidr 때 실제로 놓쳤다).
    inputs.dir(rootProject.file("spec")).withPropertyName("specDir").withPathSensitivity(PathSensitivity.RELATIVE)
}
