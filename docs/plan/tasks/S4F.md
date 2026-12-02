# S4F: S4(#78) 계약의 구현 반영 — 흐름별 후속

- 상태: 대기
- 선행: S4(#78)
- 기준: `spec/ir/README.md` §3.1(순서 비교·집계 collation, 묶음 표기 = 그룹 안 원래 철자 중 문자 코드 최소), `common.yaml`(413 `common.payload-too-large`), `ops-metrics.yaml`(`query.stream_aborted_total`, `process`·`instance` 칸, `/internal/listeners`, 리스너 단건 503)

흐름마다 작은 PR 하나. 각 PR은 자기 담당 디렉터리만 고친다.

| ID | 흐름 | 담당 | 할 일 | 완료 기준 |
|---|---|---|---|---|
| **H7** | H | `services/server/data-query`, `app-visibility-search`, `app-visibility-ops`, `bootstrap` | ① InMemory 순서 비교·`range`와 집계(`top_n`·`group_by`·`distinct_count`)가 collation을 따름 + 묶음 표기 규칙 ② 요청 본문 상한 초과 413(끝까지 읽지 않음) ③ `query.stream_aborted_total` 지표(엔진별) ④ 운영 API 리스너 POST·DELETE를 ingest `/internal/listeners`로 위임, `instance` 인자, 스냅샷 행에 `process`·`instance` 채움 | `./gradlew build`, 경우별 테스트, OpenAPI 대조 |
| **F10** | F | `services/server/data-store-clickhouse` | 순서 비교·집계 collation(ClickHouse 식으로; 인덱스 영향 결과 절에), 묶음 표기 규칙. InMemory 대조 | `./gradlew build`, `clips_f` 통합 테스트 |
| **G2** | G | `services/store-lucene` | 순서 비교·집계 collation, 묶음 표기. InMemory 대조 | `./gradlew build` |
| **D2** | D | `services/ingest/go` | `/internal/listeners`(GET·POST·GET/{id}·DELETE): 실제로 연 뒤 성공, 409·422(`data.ingest.listener-rejected`), 상한. 지표에 `instance: go`, 기본 지표 포트 9101 | `go build/test/vet`, 루프백 테스트 |
| **E2** | E | `services/ingest/java` | D2와 같은 것, `instance: java`, **기본 지표 포트 9102**. E1 통합 테스트 힙 1g 설정(C6 이후 불필요) 정리 | `./gradlew build` |

순서: H7은 InMemory(기준 엔진)를 바꾸므로 **F10·G2보다 먼저 병합**하거나 같은 시점에 맞춘다(H5 때처럼 대조 테스트가 모듈을 가로질러 묶여 있다 — G2는 store-lucene 대조 테스트 때문에 H7과 함께 병합해야 할 수 있다). D2·E2는 독립.

## 결과 (작업자가 작성)
