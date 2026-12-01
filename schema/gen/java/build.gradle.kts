// 생성된 Java 코드 모듈 :schema:model (작업 A2). 소스는 전부 생성물이다 — 손으로 고치지 않는다.
// 생성: ./gradlew :schema:generator:generate  (schema/README.md §2)
//
// 왜 생성기와 다른 모듈인가: 이 코드는 데이터 경로(ingest)와 server(data-*)가 쓴다.
// 생성기 모듈에 두면 쓰는 쪽이 생성기 의존성(Jackson)까지 끌고 간다.
// 그래서 이 모듈은 **외부 의존성 0**이다. 여기에 dependencies를 더하지 않는다.
//
// 생성물이 깨지면 이 모듈의 컴파일이 실패한다(루트 build.gradle.kts의 -Werror 포함).
// 생성물이 콘텐츠와 어긋나는지는 :schema:generator의 GeneratedArtifactsUpToDateTest가 본다.

// SpotBugs는 루트 build.gradle.kts가 켠다(F8). 제외 목록만 이 모듈에서 지정한다.
// 무엇을 왜 뺐는지는 spotbugs-exclude.xml의 주석에 규칙 단위로 적혀 있다.
spotbugs {
    excludeFilter.set(layout.projectDirectory.file("spotbugs-exclude.xml"))
}
