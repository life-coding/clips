// 아키텍처 검사 전용 모듈. 제품 코드는 두지 않고 테스트만 둔다.
// 계층 의존 규칙은 ADR-0001, 패키지 이름 규칙은 ADR-0008을 따른다.

// 검사 대상: server의 다른 모든 말단 모듈. 모듈이 추가되면 이 목록을 고치지 않아도 포함된다.
val inspectedProjects: List<String> =
    project.parent!!.subprojects
        .filter { it.path != project.path && it.childProjects.isEmpty() }
        .map { it.path }
        .sorted()

dependencies {
    // ArchUnit (Apache License 2.0): 컴파일된 클래스에서 패키지 의존 방향을 검사한다.
    "testImplementation"("com.tngtech.archunit:archunit:1.5.1")

    inspectedProjects.forEach { "testImplementation"(project(it)) }
}

tasks.withType<Test>().configureEach {
    // 어떤 모듈을 검사했는지 테스트에서 확인할 수 있게 넘긴다.
    systemProperty("architecture.inspectedProjects", inspectedProjects.joinToString(","))
}
