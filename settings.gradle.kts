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

// PoC: Lucene 저장·조회
include("store-lucene")
