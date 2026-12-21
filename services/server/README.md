# server — clips-server

Java 멀티모듈 단일 프로세스 (ADR-0001). 모듈 접두어로 계층을 구분한다.

| 접두어 | 계층 |
|---|---|
| `app-*` | 제품 앱 (visibility, 추후 policy) |
| `data-*` | 데이터 플랫폼 (Query, 스키마 런타임, 룰, 전송 설정) |
| `device-*` | 장비 계층 |
| `platform-*` | 플랫폼 공통 |
| `bootstrap` | 모듈 조립, 실행 파일 |

현재 모듈: `device-registry`(장비 대장, `device` 스키마), `data-query`, `data-store-clickhouse`, `data-ingest-config`(수신 설정·리비전·스냅샷,
`data` 스키마), `data-alerting`(알람 저장소·처리·통지·상태 평가기, `data` 스키마 — H30·H32), `data-forwarding`(전송 규칙·전송 리비전·스냅샷·전송 상태, `data` 스키마 — H32), `app-visibility-search`, `app-visibility-ops`,
`bootstrap`, `architecture-test`. 다른 모듈은 필요할 때 추가한다.

기존 Java server 코드의 이관 방식은 별도로 정한다.
