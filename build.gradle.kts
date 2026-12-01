import com.github.spotbugs.snom.Confidence
import com.github.spotbugs.snom.Effort
import com.github.spotbugs.snom.SpotBugsExtension
import com.github.spotbugs.snom.SpotBugsTask

plugins {
    // Java 정적 분석 (작업 F8). 루트는 묶음용이므로 여기서는 적용하지 않고
    // 아래에서 소스가 있는 말단 모듈에만 적용한다.
    id("com.github.spotbugs") version "6.5.15" apply false
}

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

    // SpotBugs: 바이트코드 정적 분석 (작업 F8, .github/README.md "도구를 고른 이유").
    // `check`에 붙으므로 `./gradlew build`가 함께 돌린다. 별도 CI 잡을 두지 않는다.
    apply(plugin = "com.github.spotbugs")
    extensions.configure<SpotBugsExtension> {
        // 분석 도구 버전은 Gradle 의존성이라 여기서 고정한다(mise.toml은 개발 도구 버전만 다룬다).
        toolVersion.set("4.10.5")
        // 지금 Java 코드가 거의 없어 MAX의 비용이 낮다. 느려지면 DEFAULT로 내린다.
        effort.set(Effort.MAX)
        reportLevel.set(Confidence.DEFAULT)
        // 경고를 빌드 실패로 올린다. 지금 통과하는 수준이라 처음부터 막을 수 있다(F8).
        ignoreFailures.set(false)
    }
    tasks.withType<SpotBugsTask>().configureEach {
        // 테스트 소스셋은 검사하지 않는다.
        // 왜: services/server/architecture-test의 fixture/는 **일부러** 규칙을 어기는 클래스고
        // (services/server/architecture-test/README.md), 테스트는 가짜 값·깨진 입력을 쓴다.
        // TODO(F8-후속): 다섯 흐름 병합 후 테스트 소스셋도 켤지 판단한다.
        enabled = name == "spotbugsMain"
        reports.create("html") { required.set(true) }
        reports.create("xml") { required.set(false) }
    }
}
