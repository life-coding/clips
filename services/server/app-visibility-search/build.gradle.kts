// app-visibility-search: 검색·통계 API (흐름 H, 작업 H1·H2).
//
// 계층 의존은 한 방향뿐이다: app-visibility-search → data-query (ADR-0001).
// HTTP 서버(프레임워크) 선택은 이 모듈이 하지 않는다. 엔드포인트는 프레임워크에 묶이지 않은
// 요청·응답 값으로 다루고, 실제 바인딩은 조립 모듈(services/server/bootstrap)이 한다.

dependencies {
    "api"(project(":services:server:data-query"))

    // 내보내기를 작업으로 돌린다 (SS-D17, ADR-0007).
    "implementation"(project(":services:server:platform-job"))

    // SpotBugs 애너테이션 (LGPL-2.1, 컴파일 때만): 공유 저장소를 생성자로 받는 자리(EI_EXPOSE_REP2, J42 저장된 검색). data-alerting과 같은 버전.
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")

    // SnakeYAML (Apache License 2.0): 테스트에서 spec/openapi/*.yaml을 읽어 응답·오류 모양을 대조한다.
    // 제품 코드는 YAML을 읽지 않는다.
    "testImplementation"("org.yaml:snakeyaml:2.3")

    // 필드 목록 테스트가 범위 필터의 코드값(모듈·장비 유형)을 스키마 생성물에서 고른다. 코드값을 테스트에 적지 않는다.
    "testImplementation"(project(":schema:model"))
}

tasks.withType<Test>().configureEach {
    // 테스트가 spec/openapi의 원본을 읽는다. 경로를 소스에 하드코딩하지 않는다.
    systemProperty("spec.dir", rootProject.file("spec").absolutePath)
}
