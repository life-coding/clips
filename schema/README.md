# schema — clips-schema

로그 스키마의 단일 원천이다 (ADR-0009).

| 경로 | 내용 |
|---|---|
| `log-schema.json` | 장비별 로그 정의 원본 (159개 모듈) |
| `generator/` | 코드 생성기 (Java): 파서 정의, 공통 모델 매핑, ClickHouse DDL, Go·Java 코드, 필드 사전 |

생성 결과물의 위치와 형식은 흐름 A의 작업 문서에서 정한다.
