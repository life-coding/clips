// 매핑 제안 엔진 (작업 A7, J44에서 schema:generator에서 옮김). 칸 정보 + 공통 모델 + OCSF 스냅샷 + 규칙(suggest-rules.json)으로
// 칸마다 후보·확신도·근거를 낸다. 일괄 초안 도구(schema:generator의 mappingDraft)와 로그 등록 화면(server data-ingest-config)이
// 같은 엔진을 쓴다(log-onboarding-ops.md LO-R7·LO-D18). 엔진이 읽는 콘텐츠 해석기(content 패키지)도 여기 있다 — 생성기도 쓴다.
//
// 패키지는 dev.clipsplatform.data.schema.suggest(데이터 계층, ADR-0001 ② "스키마", ADR-0008 이름 규칙). server가 기대도
// architecture-test의 패키지 규칙을 지킨다. 규칙 기반·결정적이고 네트워크·LLM을 부르지 않는다.

dependencies {
    // Jackson Databind (Apache License 2.0): 콘텐츠 JSON을 읽는다. 해석기의 공개 API가 JsonNode를 주고받아 api로 내보낸다
    // (생성기가 같은 노드로 콘텐츠를 다룬다). 생성기가 이미 쓰던 같은 버전이다 — 새 의존성이 아니다.
    "api"("com.fasterxml.jackson.core:jackson-databind:2.18.2")
}

// SpotBugs는 루트 build.gradle.kts가 켠다(F8). 제외 목록은 규칙 단위 이유와 함께 spotbugs-exclude.xml에 있다.
spotbugs {
    excludeFilter.set(layout.projectDirectory.file("spotbugs-exclude.xml"))
}

tasks.withType<Test>().configureEach {
    // 엔진 테스트가 저장소의 schema/ 콘텐츠를 읽는다. 네트워크·외부 서비스는 쓰지 않는다 (AGENTS.md §6).
    systemProperty("clips.schemaDir", rootProject.layout.projectDirectory.dir("schema").asFile.absolutePath)
    inputs.dir(rootProject.file("schema/model")).withPropertyName("schemaModel").withPathSensitivity(PathSensitivity.RELATIVE)
}
