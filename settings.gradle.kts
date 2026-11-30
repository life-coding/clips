rootProject.name = "clips"

// 스키마 코드 생성기
include("schema:generator")

// Journal Java reader
include("journal:java")

// ingest Java 구현 (언어 비교 스파이크)
include("ingest:java")

// server 멀티모듈: platform-* / device-* / data-* / app-* / bootstrap (ADR-0001)
include(
    "server:data-query",
    "server:app-visibility-search",
    "server:bootstrap",
)

// 계층 의존·패키지 이름 규칙 검사 전용 모듈 (ADR-0001, ADR-0008). 제품 코드는 없다.
include("server:architecture-test")

// PoC: Lucene 저장·조회
include("store-lucene")
