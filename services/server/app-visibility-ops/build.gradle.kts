// app-visibility-ops: 운영 API `/api/v1/ops/*` (흐름 H, 작업 H6).
//
// 파이프라인 지표 수집(각 프로세스의 GET /internal/metrics → PipelineSnapshot 링버퍼), SSE 스트림, 리스너 조회,
// 부하 생성(loggen) 제어 위임. 형식은 spec/openapi/ops-metrics.yaml이다.
//
// 왜 app 계층인가(ADR-0001): 이 모듈은 PoC 콘솔(visibility 제품) 화면이 부르는 HTTP 엔드포인트를 모으는 입구다.
// 데이터 플랫폼에 기능을 더하지 않고, 다른 프로세스가 spec으로 내놓은 지표·제어 API를 읽어 화면 모양으로 합칠 뿐이다.
// 아래 계층에서 이 모듈을 쓸 일이 없다. 같은 제품(visibility)의 app-visibility-search에서 요청·응답 값
// (ApiRequest·ResponseSink·Problem)을 가져와 쓴다 — HTTP 바인딩(bootstrap)이 두 API를 같은 길로 묶기 위해서다.
// 같은 제품 앱 안의 의존이라 ArchUnit의 "제품 앱끼리 의존 금지"(app.<도메인> 단위)에 걸리지 않는다.

dependencies {
    "api"(project(":services:server:app-visibility-search"))

    // SnakeYAML (Apache License 2.0): 테스트에서 spec/openapi/ops-metrics.yaml을 읽어 응답 모양을 대조한다.
    // app-visibility-search와 같은 버전이다. 제품 코드는 YAML을 읽지 않는다.
    "testImplementation"("org.yaml:snakeyaml:2.3")
}

tasks.withType<Test>().configureEach {
    // 테스트가 spec/openapi의 원본을 읽는다. 경로를 소스에 하드코딩하지 않는다.
    systemProperty("spec.dir", rootProject.file("spec").absolutePath)
}
