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

### E2 (ingest-java)

- **한 일**
  - `/internal/listeners`(GET·POST·GET/{id}·DELETE) — `app/Listeners`(여닫기, 잠금 하나로 한 번에 하나씩), `app/ListenerApi`(HTTP).
    설정 파일 리스너와 API 리스너를 같은 표로 다룬다. 바인드가 끝난 뒤 `201`·`Location`, 실패는 흔적 없음, DELETE 멱등(이미 읽은
    메시지는 파이프라인에 넘긴 뒤 204), 닫은 리스너는 `/internal/metrics`에서도 빠진다.
  - 응답 규칙(lead가 정한 D2 공통 규칙): 400(모양·모르는 칸·`enabled: false`), 413(64 KiB, `Content-Length`로 먼저, 아니면 상한 + 1바이트에서
    멈춤), 409 `data.ops.listener-port-in-use`(같은 protocol·port — bind가 달라도, OS 주소 사용 중), 422 `data.ingest.listener-rejected`
    (1024 미만, IP 리터럴이 아닌 bind·이 호스트에 없는 주소, `tls`, `tls_profile`, `device_type` 없음·모름·없는 `format_version`,
    `recv_buffer_bytes` > 1 GiB, 상한 `data.ingest.listeners.max` 기본 32 — 설정 + API 합산, 설정 파일이 넘으면 기동 오류).
    `detail`에 받은 값을 되돌려 쓰지 않는다. `X-Request-Id`는 검증 후 되돌려 주고 로그에 남긴다.
  - 지표 주소가 루프백일 때만 리스너 API를 연다(아니면 404, 지표는 그대로). 지표 서버를 가상 스레드 executor로 바꿔 HTTP 리스너 DELETE가
    진행 중 요청을 기다리는 동안에도 지표 pull이 막히지 않게 했다.
  - `/internal/metrics`에 `instance: "java"`. `data.ingest.metrics_addr` 기본값 `127.0.0.1:9102`(ingest.example.json도).
  - 리스너 카운터 JSON을 `ListenerCounters.render` 한 곳에서 쓴다(`/internal/metrics`와 `Listener.counters`가 같은 모양).
  - `integrationTest`의 `maxHeapSize = "1g"`와 그 주석 삭제(C6 커서 모드 이후 불필요).
- **검증**: `./gradlew build` 통과. `ListenerApiTest` 8개(루프백): 목록 → UDP 추가 → 수신 → GET/{id} 카운터 → 지표 → DELETE(멱등) → 같은 포트
  다시 열기 → 설정 리스너 닫기 → Journal 1건, TCP·HTTP 추가 후 수신, 409(중복·다른 bind·OS 사용 중), 422 12가지 + 상한, 400 17가지 + 413 + 405·404,
  같은 포트 동시 추가 8개 중 201 하나·409 일곱, `instance: java`, 지표 주소 `0.0.0.0`이면 404. `IngestConfigTest`에 9102·상한 검사.
- **남은 문제**
  - `device_type`·`format_version`은 D2의 spec PR이 `ListenerSpec`·`Listener`에 선택 칸으로 더하는 것을 전제로 요청에서 읽고 응답에 싣는다.
    그 PR이 병합되기 전에는 응답이 현재 `Listener`(unevaluatedProperties: false)와 다르다. spec PR의 칸 이름·위치가 바뀌면 `ListenerApi.SPEC_KEYS`와
    `render`만 고친다.
  - `integrationTest`(heap 1g 제거 후)는 리눅스 + ClickHouse가 필요해 이 PR에서 돌리지 않았다(README "테스트").
  - D2와 맞춰 볼 세부: 검사 순서(422 값 검사 → 409 중복 → 422 상한), `enabled: false`는 400, id가 설정 파일 리스너 id와 겹치면 409.
