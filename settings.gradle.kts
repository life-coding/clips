rootProject.name = "clips"

// 스키마 코드 생성기
include("schema:generator")
// 매핑 제안 엔진과 엔진이 쓰는 콘텐츠 해석기(작업 A7 엔진을 J44에서 옮김). 생성기와 server(data-ingest-config)가 함께 쓴다.
// 패키지는 데이터 계층(dev.clipsplatform.data.schema.suggest) — server 패키지 규칙(ADR-0008)을 지킨다
include("schema:suggest")
// 생성된 Java(외부 의존성 0). 디렉터리는 schema/gen/java — schema/model은 콘텐츠 JSON 자리다 (작업 A2)
include("schema:model"); project(":schema:model").projectDir = file("schema/gen/java")

// Journal Java reader
include("journal:java")

// ingest Java 구현 (언어 비교 스파이크)
include("services:ingest:java")

// server 멀티모듈: platform-* / device-* / data-* / app-* / bootstrap (ADR-0001)
include(
    // 작업 실행 프레임워크(platform 스키마) — 작업 P1. platform 계층의 첫 모듈이다(ADR-0007)
    "services:server:platform-job",
    // 감사로그 모델과 트랜잭션 아웃박스(platform 스키마) — 작업 P2 (ADR-0006)
    "services:server:platform-audit",
    // 굵은 권한·경로 → 판정 분류 표(빌드 때 계약에서 생성)·allows — 작업 P3 (docs/spec/access.md §4.5.3). 의존 없음
    "services:server:platform-authz",
    // 계정·비밀번호·잠금·세션·최상위 관리자(platform 스키마) — 작업 P3 (docs/spec/access.md §4.3)
    "services:server:platform-iam",
    // 문서 모델 → PDF(PDFBox, 한글 글꼴 부분 내장)·xlsx(fastexcel). 도메인을 모르는 그리기 엔진 — 작업 H38 (docs/spec/report.md §4.4·§4.5)
    "services:server:platform-report",
    // 정해진 시각에 등록된 종류를 깨운다(최소판) — 작업 H38 (report.md §4.2 #1, ADR-0007 §6 "스케줄은 작업만 만든다")
    "services:server:platform-scheduler",
    // 설정 백업·복원의 형식·암호화·표 복사(platform 스키마 표 없음). 범위(표)는 각 모듈이 등록한다 — 작업 OP2 (operations.md §4.6, OP-Q11)
    "services:server:platform-backup",
    // 프로세스 사이 내부 API(/internal/...)의 공유 토큰 — 작업 FX10 (spec/openapi/common.yaml internalToken). 의존 없음
    "services:server:platform-internal-auth",
    // 장비 대장(device 스키마)과 수신 설정 저장·스냅샷(data 스키마) — 작업 H9. lead 허용(원래 F6 몫, tasks/README "겹치는 지점")
    "services:server:device-registry",
    "services:server:data-ingest-config",
    // 알람 저장소·처리·통지(data 스키마, 이력 표 분리) — 작업 H30. /api/v1/alerts는 데이터 플랫폼 API다(ADR-0008 표)
    "services:server:data-alerting",
    // 전송 규칙 저장·전송 리비전·스냅샷(data 스키마)·미리 보기/테스트 중계·전송 상태 — 작업 H32 (docs/spec/forwarding.md §4.9)
    "services:server:data-forwarding",
    "services:server:data-query",
    "services:server:data-store-clickhouse",
    "services:server:app-visibility-search",
    "services:server:app-visibility-ops",
    // 보고서: 예약·이력 저장(visibility 스키마), 생성 작업 report.generate, 위젯 해석, API /api/v1/reports/* — 작업 H38
    "services:server:app-visibility-report",
    "services:server:bootstrap",
)

// 계층 의존·패키지 이름 규칙 검사 전용 모듈 (ADR-0001, ADR-0008). 제품 코드는 없다.
include("services:server:architecture-test")

// PoC: Lucene 저장·조회
include("services:store-lucene")

// realtime: Journal received 소비자 `realtime` — 실시간 룰 평가·발동 넘김 (작업 R1, alerting.md §4.1·§4.3.2)
include("services:realtime")
