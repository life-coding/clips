// platform-authz: 굵은 권한 4개와 계정 종류별 묶음, 경로 → 판정 분류 표, allows 판정 (작업 P3, docs/spec/access.md §4.5.3).
//
// **의존이 없다**(access.md §4.6 — 순수 판정). DB·HTTP·JSON을 모른다.
//
// 경로 → 분류 표는 **빌드 때 계약(spec/openapi/*.yaml)에서 생성한다**(common.yaml §5, AC-D15 — 손으로 적지 않는다).
// 생성기는 이 모듈의 `generator` 소스셋이고, 결과(access-table.tsv)를 main 리소스로 jar에 넣는다.
// 생성기만 SnakeYAML을 쓰고 제품 코드(main)는 YAML을 읽지 않는다 — 런타임 의존이 늘지 않는다.

val sourceSets = the<SourceSetContainer>()

val generator: SourceSet = sourceSets.create("generator") {
    // 분류 규칙(AccessClass.classify)은 main에 한 벌만 둔다. 생성기와 런타임 판정이 같은 규칙을 쓰게 하려고
    // 생성기가 main 클래스를 본다. 리소스(main.output 전체)를 넣지 않는 이유: 리소스가 이 생성기의 결과라 순환이 생긴다.
    compileClasspath += sourceSets["main"].output.classesDirs
    runtimeClasspath += sourceSets["main"].output.classesDirs
}

dependencies {
    // SnakeYAML (Apache License 2.0): 생성기에서만 계약 YAML을 읽는다. 다른 모듈(app-visibility-search 테스트)과 같은 버전.
    "generatorImplementation"("org.yaml:snakeyaml:2.3")
    // 테스트가 생성 결과를 계약 원본과 다시 대조한다(GeneratedTableMatchesContractTest).
    "testImplementation"("org.yaml:snakeyaml:2.3")
    "testImplementation"(generator.output)
}

// 설정 캐시를 쓰므로 경로는 설정 시점에 값으로 잡는다.
val openapiDir = rootProject.layout.projectDirectory.dir("spec/openapi")
val generatedResources = layout.buildDirectory.dir("generated/access-table")

val generateAccessTable = tasks.register<JavaExec>("generateAccessTable") {
    group = "build"
    description = "spec/openapi/*.yaml의 x-permission·x-access-class에서 경로 → 판정 분류 표를 만든다 (access.md §4.5.3)"
    classpath = generator.runtimeClasspath
    mainClass.set("dev.clipsplatform.platform.authz.generator.AccessTableGenerator")
    inputs.dir(openapiDir).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(generatedResources)
    val outDir = generatedResources.get().asFile
    val specDir = openapiDir.asFile
    args(specDir.absolutePath,
            File(outDir, "dev/clipsplatform/platform/authz/access-table.tsv").absolutePath)
}

sourceSets["main"].resources.srcDir(generateAccessTable)

tasks.withType<Test>().configureEach {
    // 대조 테스트가 계약 원본을 읽는다. 경로를 소스에 하드코딩하지 않는다.
    systemProperty("spec.openapi.dir", openapiDir.asFile.absolutePath)
}
