// data-forwarding: 로그 전송 규칙의 단일 기준 (흐름 H, 작업 H32). PostgreSQL `data` 스키마의 전송 규칙 표를 맡는다.
//
// 규칙 저장·검증(상한 8개 FW-D4, 범위 IR FW-D8)·전송 전용 리비전·스냅샷(FW-D7) + 내부 long-poll·적용 보고, 미리 보기·테스트 전송
// 중계(FW-D12), 전송 상태 모으기(forwarder 지표 + 적용 보고). docs/spec/forwarding.md 확정 v1 §4.2·§4.9~§4.13,
// spec/openapi/forwarding.yaml. 계층: data → data·device·platform만 본다(ADR-0001).

dependencies {
    // 설정 백업 범위 등록(작업 OP2, operations.md §4.6.1·OP-Q11 ①): 이 모듈이 BackupSection으로 "내 표"를 내놓는다.
    "api"(project(":services:server:platform-backup"))
    // 이름 표(장비 이름·출발지, 장비 유형 이름)의 원천과 리비전 신호·LISTEN 틀(RevisionSignal·RevisionWatcher). 같은 데이터 계층이다.
    // 장비 대장(device-registry)·최소 JSON·IR 읽기(data-query)가 함께 온다.
    "api"(project(":services:server:data-ingest-config"))
    // 비밀 값 암호화(SecretBox — FW-D9 "server 비밀 저장 방식")와 JCS digest(CanonicalJson), 감사 아웃박스(platform-audit).
    // 같은 데이터 계층이다. 복사본을 만들지 않는다(docs/coding-rules.md §2.8).
    "api"(project(":services:server:data-alerting"))
    // forwarder 내부 API(미리 보기·테스트)에 공유 토큰을 보낸다(FX10).
    "api"(project(":services:server:platform-internal-auth"))

    // Flyway (Apache License 2.0): 다른 data-* 모듈과 같은 버전. data 스키마에 이 모듈 전용 이력 표를 둔다(ADR-0005 결정 4).
    "implementation"("org.flywaydb:flyway-core:11.20.0")
    "runtimeOnly"("org.flywaydb:flyway-database-postgresql:11.20.0")
    // PostgreSQL JDBC 드라이버 (BSD-2-Clause): server가 이미 쓰는 드라이버·버전이다 — 새 외부 의존성이 아니다.
    "implementation"("org.postgresql:postgresql:42.7.8")
    // SpotBugs 애너테이션 (LGPL-2.1, 컴파일 때만). 공유 데이터 소스를 생성자로 받는 자리(EI_EXPOSE_REP2)를 표시한다.
    "compileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")
    "testCompileOnly"("com.github.spotbugs:spotbugs-annotations:4.10.5")

    // 통합 테스트(@Tag("postgres"))가 공유 PostgreSQL의 clips_h32에 붙는다.
    "testImplementation"("org.postgresql:postgresql:42.7.8")
    // platform 스키마의 판 번호가 한 줄이라(V1=job, V2=audit_outbox) 감사 표를 올리려면 V1 원본도 보여야 한다(data-alerting과 같은 이유).
    "testRuntimeOnly"(project(":services:server:platform-job"))
}

val sourceSets = the<SourceSetContainer>()

tasks.named<Test>("test") {
    useJUnitPlatform { excludeTags("postgres") }
}

tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "공유 PostgreSQL(deploy/compose)에 붙는 통합 테스트. DB는 clips_h32만 쓴다"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("postgres") }
    outputs.upToDateWhen { false }
    shouldRunAfter(tasks.named("test"))
    // data-alerting HealthAlarmIT도 clips_h32의 data·device·platform 스키마를 지우고 만든다. 구성 캐시(gradle.properties)가 켜져 있으면
    // --no-parallel이어도 다른 프로젝트의 태스크가 함께 돈다 — 겹치면 서로의 표를 지워 "audit_outbox 없음"·DROP SCHEMA deadlock이 난다
    // (CI run 50880468750·50883761808). 둘을 한 줄로 세운다.
    mustRunAfter(":services:server:data-alerting:integrationTest")
}
