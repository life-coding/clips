// 소스가 있는 말단 모듈에만 Java 설정을 적용한다(묶음용 상위 프로젝트 제외).
configure(subprojects.filter { it.childProjects.isEmpty() }) {
    apply(plugin = "java-library")

    group = providers.gradleProperty("projectGroup").get()
    version = providers.gradleProperty("projectVersion").get()

    repositories { mavenCentral() }

    extensions.configure<JavaPluginExtension> {
        toolchain { languageVersion.set(JavaLanguageVersion.of(25)) }
    }
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(21)
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
    }
    dependencies {
        "testImplementation"(platform("org.junit:junit-bom:5.11.4"))
        "testImplementation"("org.junit.jupiter:junit-jupiter")
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        // 테스트에서 스키마 원천 파일 위치를 알 수 있게 한다.
        systemProperty("clips.schemaFile", rootProject.file("schema/log-schema.json").absolutePath)
    }
}
