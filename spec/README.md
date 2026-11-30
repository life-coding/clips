# spec — 공통 계약

흐름 사이에서 주고받는 형식을 정의한다. **구현보다 먼저, 별도 PR로** 변경한다 (docs/plan.md §6.2).

| 디렉터리 | 내용 | 사용처 |
|---|---|---|
| `journal/` | Journal 레코드(protobuf), 세그먼트·블록·offset 파일 형식 | ingest, journal, realtime, forwarder, store-* |
| `ir/` | 필터·집계 IR(JSON Schema). 검색 DSL, 탐지 룰, 전송 필터가 공유 | server, realtime, forwarder |
| `openapi/` | 외부·화면 API 명세 (ADR-0008) | server, web, worker, 외부 연동 |

상태: 비어 있음. 기반 작업 F4에서 v0를 작성한다.
