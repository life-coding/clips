// app-visibility-search: 검색·통계 API (흐름 H, 작업 H1).
//
// 계층 의존은 한 방향뿐이다: app-visibility-search → data-query (ADR-0001).
// HTTP 서버(프레임워크) 선택은 이 모듈이 하지 않는다. 엔드포인트는 프레임워크에 묶이지 않은
// 요청·응답 값으로 다루고, 실제 바인딩은 조립 모듈(services/server/bootstrap)이 한다.

dependencies {
    "api"(project(":services:server:data-query"))

    // SnakeYAML (Apache License 2.0): 테스트에서 spec/openapi/*.yaml을 읽어 응답·오류 모양을 대조한다.
    // 제품 코드는 YAML을 읽지 않는다.
    "testImplementation"("org.yaml:snakeyaml:2.3")
}

tasks.withType<Test>().configureEach {
    // 테스트가 spec/openapi의 원본을 읽는다. 경로를 소스에 하드코딩하지 않는다.
    systemProperty("spec.dir", rootProject.file("spec").absolutePath)
}
