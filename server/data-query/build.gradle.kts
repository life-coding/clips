// data-query: 검색 DSL → IR → QueryEngine (흐름 H, 작업 H1).
//
// 제품 코드에는 외부 의존성이 없다. IR(JSON)을 읽고 쓰는 데 필요한 만큼의 최소 JSON 구현을
// 모듈 안에 둔다(dev.clipsplatform.data.query.json). ClickHouse·Lucene·SQL 개념은 들어오지 않는다.

tasks.withType<Test>().configureEach {
    // 테스트가 spec/의 원본(IR 스키마, 예제 16개)을 읽어 구현과 대조한다. 경로를 소스에 하드코딩하지 않는다.
    systemProperty("spec.dir", rootProject.file("spec").absolutePath)
}
