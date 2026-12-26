// realtime (흐름 R, 작업 R1): Journal `received`를 소비자 `realtime`으로 읽어 실시간 룰을 평가하고, 발동을 server에 바로 넘긴다
// (docs/spec/alerting.md 확정 v2 §4.1·§4.2·§4.3.2, spec/interfaces/realtime-alerting.md). 단일 프로세스, Java(architecture.md).
// 패키지 dev.clipsplatform.data.realtime — 데이터 엔진이라 data 계층이다(ADR-0001·ADR-0008). 위 계층(app-*)·조립(bootstrap)에
// 의존하지 않는 것은 RealtimeArchitectureTest(ArchUnit)가 지킨다.

plugins {
    application
}

dependencies {
    // Journal reader(C1). 레코드마다 객체를 만들지 않는 재사용 뷰로 읽는다.
    "implementation"(project(":journal:java"))
    // 내부 API 공유 토큰(FX10, common.yaml internalToken) — server와 같은 규칙.
    "implementation"(project(":services:server:platform-internal-auth"))
    // IR 필터 읽기(IrReader·FilterNode)와 최소 JSON. 검색과 같은 IR을 같은 코드로 읽어야 룰 뜻이 갈라지지 않는다(AL-R11).
    "implementation"(project(":services:server:data-query"))
    // 필드 이름 → field_id·타입·collation (A2 생성물). 필드 이름을 이 모듈에 복사하지 않는다(ADR-0009).
    "implementation"(project(":schema:model"))

    // SpotBugs 애너테이션 (LGPL-2.1, 컴파일 때만). journal:java가 이 애너테이션을 달고 있어 없으면 javac 경고 → -Werror
    // (store-lucene과 같은 이유). 이 모듈의 의도적 공유 자리에도 이유를 적는 데 쓴다.
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")

    // ArchUnit (Apache License 2.0): server architecture-test와 같은 버전. 이 모듈이 위 계층에 의존하지 않는지 본다.
    "testImplementation"("com.tngtech.archunit:archunit:1.5.1")
    // SnakeYAML (Apache License 2.0): 테스트에서 spec/openapi/ops-metrics.yaml을 읽어 /internal/metrics의 realtime 묶음을 대조한다(H33).
    // server bootstrap 테스트와 같은 버전이다. 제품 코드는 YAML을 읽지 않는다.
    "testImplementation"("org.yaml:snakeyaml:2.3")
}

tasks.withType<Test>().configureEach {
    // 지표 계약 대조 테스트가 spec/openapi 원본을 읽는다. 경로를 소스에 하드코딩하지 않는다.
    systemProperty("spec.dir", rootProject.file("spec").absolutePath)
}

application {
    mainClass.set("dev.clipsplatform.data.realtime.RealtimeMain")
}
