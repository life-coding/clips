// platform-iam: 계정·비밀번호 해시·정책·잠금·세션·최상위 관리자 만들기와 복구 (작업 P3, docs/spec/access.md §4.3).
//
// HTTP·JSON을 모른다(platform-job과 같다). 계약(spec/openapi/access.yaml)의 요청 모양은 조립(bootstrap)이 이 모듈의 값으로
// 바꿔 넘긴다. platform 스키마를 platform-job·platform-audit과 함께 쓴다(ADR-0005 §1) — 판 번호가 한 줄이다:
// V1(job), V2(audit_outbox), V3(iam).
//
// 의존: platform-audit(계정 관리·보안 정책 변경 감사, access.md §4.6), platform-authz(계정 종류 → 굵은 권한 묶음의 고정 표,
// access.md §4.2 "정의는 어디에 있나"). 둘 다 같은 플랫폼 계층이고 아래로 가지 않는다. authz는 의존이 없어 순환이 생기지 않는다.
// 비밀번호 해시는 JDK 내장 PBKDF2라 새 외부 의존성이 없다(AC-D5).

dependencies {
    // 설정 백업 범위 등록(작업 OP2, operations.md §4.6.1·OP-Q11 ①): 이 모듈이 BackupSection으로 "내 표"를 내놓는다.
    "api"(project(":services:server:platform-backup"))
    "api"(project(":services:server:platform-audit"))
    "api"(project(":services:server:platform-authz"))

    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")

    "testImplementation"("org.postgresql:postgresql:42.7.9")
    // platform 스키마의 판 번호가 한 줄이라(V1=job) 테스트에서도 V1 원본이 보여야 한다(platform-audit build.gradle.kts와 같은 이유).
    "testRuntimeOnly"(project(":services:server:platform-job"))
}

val sourceSets = the<SourceSetContainer>()

tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("postgres") }
}

tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "공유 PostgreSQL(deploy/compose)에 붙는 통합 테스트. DB는 clips_p3만 쓴다"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("postgres") }
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
}
