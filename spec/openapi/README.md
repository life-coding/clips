# spec/openapi — 외부·화면 API v0

> 상태: **v0** (작업 F4).

화면(J)·bench(I)·외부 연동이 쓰는 HTTP 계약이다. 구현은 H 흐름(`services/server/data-query`,
`services/server/app-visibility-search`)과 각 프로세스가 한다. 이 디렉터리는 **형식만** 정한다.

## 1. 파일

| 파일 | 내용 | 쓰는 쪽 |
|---|---|---|
| [common.yaml](common.yaml) | 오류(RFC 9457), 커서 페이징, 시간(RFC 3339 UTC), `X-Request-Id`, `null`과 0의 구분, 인증 스킴 선언 | 아래 세 파일이 `$ref`로 참조 |
| [data-query.yaml](data-query.yaml) | `POST /api/v1/logs/search`, `POST /api/v1/stats/query`, `POST /api/v1/query/compare`, `GET /api/v1/logs/fields`, `GET /api/v1/logs/presets`, `GET /api/v1/logs/device-types`(로그가 있는 장비 유형, A8), `GET /api/v1/dictionaries{,/{name}}`. 장비 유형 정의 초안 `DeviceTypeDefinition`(A8, 사용자 미확정) | H(구현), J, I |
| [ops-metrics.yaml](ops-metrics.yaml) | `GET /internal/metrics`(S5: 장비별·미등록·후보·격리·설정 적용 지표, `include`), `GET /internal/listeners{,/{id}}`(ingest가 연 리스너, **조회만** S5), `/api/v1/ops/pipeline{,/stream}`(S5: DB 상태·설정 리비전), `/api/v1/ops/listeners{,/{id}}`(S5: **저장**·`PUT`, `device_type`·`format_version` 제거), `POST /api/v1/ops/listeners/{id}/test-logs`(S5), `/api/v1/ops/loadgen`. **S24:** `/internal/metrics?devices_since=`(바뀐 장비만 — 로그 끊김 1초 판정), `ProcessMetrics.forwarding`(전송 규칙 지표), realtime·forwarder 지표 포트(9301·9401). **S28:** `ProcessMetrics.alerting`·`PipelineSnapshot.alerting`(알람 발동 → 첫 채널 지연, AL-D25), `/api/v1/ops/{pipeline,loadgen}`에 `x-permission` | C·D·E·F·G(노출), H(저장·합산), J, I |
| [ingest.yaml](ingest.yaml) | `POST /api/v1/ingest/raw` — HTTP 수집(NDJSON `{"raw": ...}`), **장비별 토큰 필수**(S5), 상한, 역압·재시도 규칙 | D·E(ingest HTTP 리스너 구현), B(loggen) |
| [device-registry.yaml](device-registry.yaml) | **S5.** 장비 대장: `/api/v1/devices{,/{id}}`(등록·수정·삭제됨 표시), `/api/v1/devices/{id}/tokens{,/{tokenId}}`(HTTP 수집 토큰), `GET /api/v1/devices/unregistered`, `GET /api/v1/devices/status`, `/api/v1/device-types{,/{code}}`(사용자 정의 1000+). 명세 [docs/spec/ingest-config.md](../../docs/spec/ingest-config.md) | H9(구현), J11 |
| [ingest-config.yaml](ingest-config.yaml) | **S5.** 수신 설정 전달: `GET /internal/config/snapshot`(long-poll), `POST /internal/config/applied`, `GET /api/v1/ingest/config/revision`, 격리 보관 내부 경로 `GET /internal/quarantine`·`POST /internal/quarantine/reprocess`. 리비전 규칙, **상한(IC-N3) 표**, 스냅샷 `digest` | H9(server 쪽), D4(ingest 쪽), J11(리비전 조회) |
| [content.yaml](content.yaml) | **S6.** 보안 콘텐츠: `GET /api/v1/content/boards`(메뉴용 화면 목록, 장비 없는 유형은 `enabled: false` — SC-D4), `GET /api/v1/content/boards/{boardId}`(배치 + 펼친 위젯 정의). **위젯 데이터 실행 경로는 없다** — 화면이 `stats/query`·`logs/search`·`devices/status`를 직접 부른다(SC-D6). 원천 형식은 [spec/content](../content/README.md) | H14(구현), J14 |
| [remote-query.yaml](remote-query.yaml) | **내부.** 원격 `QueryEngine` 프로토콜: `POST /internal/query/{search,aggregate,count}`, `GET /internal/query/engine`. 검색은 NDJSON 스트림 | G(store-lucene이 열고, server의 원격 어댑터가 부른다). 형식 원본 `spec/interfaces/query-engine.md` §9 |
| [log-onboarding.yaml](log-onboarding.yaml) | **초안(J5).** 로그 유형 등록: `GET /api/v1/ingest/candidates{,/{id}}`(카운터), `GET /api/v1/ingest/candidates/{id}/quarantine`·`POST …/reprocess`(S5: 격리 보관 원본 7일·재처리), `GET /api/v1/ingest/unmatched/stream`(SSE, 실시간 보기), `POST /api/v1/ingest/suggestion`, `POST /api/v1/ingest/sample-suggestion`(J44: 붙여넣은 샘플 → 줄·칸 분할 + 제안), `GET /api/v1/ingest/ocsf/classes`, `/api/v1/ingest/log-types{,/{id},/{id}/draft,/{id}/versions,/{id}/activations}`, `POST /api/v1/ingest/mapping-preview`. 화면 설계 [docs/ui/log-onboarding.md](../../docs/ui/log-onboarding.md). 구현은 엔진 결정(D1) 뒤 | J(목·화면). server 구현 흐름은 미정 |
| [alerting.yaml](alerting.yaml) | **S24.** 알람(확정 v2 [alerting.md](../../docs/spec/alerting.md)): `/api/v1/alerts{,/{id}}`·`…/{ack,assign,resolve,reopen,memos}`(처리 상태 AL-R2), `/api/v1/alert-rules{,/{id},/{id}/override}`(사용자 룰·기본 룰 덮어쓰기), `POST /api/v1/alert-rules/preview`(7일 미리보기 = 작업 `alerting.preview`, 60초 상한·환산 AL-D26), `/api/v1/notification-channels{,/{id},/{id}/test}`(메일·Webhook, 비밀 쓰기 전용), **S28:** `/api/v1/maintenance-windows{,/{windowId}}`(유지보수 창 — 단발, 반복은 MVP 밖 AL-D27), **Webhook 발신 본문·서명**(`webhooks.alertNotification`, `X-Webhook-Signature: v1=HMAC-SHA256`), 내부 `/internal/alerting/{rules/snapshot,firings,state}`(realtime ↔ server, 규약 [spec/interfaces/realtime-alerting.md](../interfaces/realtime-alerting.md)). 룰 형식 원본 [spec/content/alert-rule.schema.json](../content/alert-rule.schema.json) | H(server), R(realtime), J |
| [forwarding.yaml](forwarding.yaml) | **S24.** 로그 전송(확정 v1 [forwarding.md](../../docs/spec/forwarding.md)): `/api/v1/forwarding/rules{,/{id},/{id}/enable,/{id}/disable}`, `POST /api/v1/forwarding/{preview,test}`, `GET /api/v1/forwarding/status`, 내부 `/internal/forwarding/{snapshot,applied}`(server가 연다, long-poll — IC-D6 모양, 전송 전용 리비전 FW-D7)·`/internal/forwarding/{preview,test}`(forwarder가 연다, FW-D12). 지표는 ops-metrics.yaml `ForwarderMetrics` | server(T5), forwarder(T3), J(T6) |
| [access.yaml](access.yaml) | **S28.** 사용자·세션·보안 정책(확정 v1 [access.md](../../docs/spec/access.md)): `/api/v1/session`(`POST` 로그인 — 인증 전 허용 목록 하나, `GET` 내 정보·권한 집합, `DELETE` 로그아웃), `PUT /api/v1/session/password`, `/api/v1/users{,/{userId}}`·`…/{password-reset,unlock,sessions,kiosk-sessions}`(최상위 관리자), `/api/v1/settings/security`(비밀번호·잠금·세션 정책, 감사 보관 기간). 계정 종류 3개·굵은 권한 4개(AC-D1·D2·D15), 서버 세션 쿠키(AC-D8·D11) | P3·P4(구현), H-a(필터), J-a |
| [audit.yaml](audit.yaml) | **S19, S28 보강.** 감사: `GET /api/v1/audit-events`(+`actions`, P4 `resource_type`), `POST /api/v1/audit-events/exports`(CSV 작업, `x-access-class: export`)·`…/exports/{jobId}/download`, `POST /api/v1/audit-events/verifications`(해시체인 무결성 검사 작업). MVP 감사 = 주요 설정 변경만(AC-D4). 수정·삭제 경로 없음(AC-R19) | P2·P5, F-a, J-a |
| [jobs.yaml](jobs.yaml) | **S19.** 작업(ADR-0007): `GET /api/v1/jobs{,/{jobId}}`, `DELETE /api/v1/jobs/{jobId}`(취소 — `authenticated`, 처리기가 주인을 본다, S28) | P1, H, J |
| [reports.yaml](reports.yaml) | **H38.** 보고서(확정 v1 [report.md](../../docs/spec/report.md) §4.8): `/api/v1/reports/runs{,/{runId}}`(수시 만들기 = 작업 `report.generate`, 이력), `…/{runId}/files/{format}`(받기 — `export`), `…/{runId}/retry`·`…/{runId}/deliveries`(다시 시도·다시 보내기 = 작업 `report.deliver`, 감사), `/api/v1/reports/schedules{,/{scheduleId},/{scheduleId}/test}`(예약 — 감사, RP-D8)·`/api/v1/reports/schedule-tests`(저장 전 시험). 사용자 템플릿(RP-R2)은 다음 판 | H, J |
| [system.yaml](system.yaml) | **OP2.** 시스템 정보·설정 백업·복원(확정 v1 [operations.md](../../docs/spec/operations.md) §4.6·§4.8): `GET /api/v1/system/info`(판·프로파일·Journal 모드·**시스템 시간대**·최근 백업·마지막 업그레이드), `/api/v1/system/backups{,/uploads,/{backupId},/{backupId}/file}`(만들기 = 사용자 백업 암호 AES-256-GCM + PBKDF2, 올리기·받기·지우기), `POST /api/v1/system/restore`(미리 보기·실행 — 범위 통째 교체, 세션 끊기). 백업 경로는 전부 `account`(최상위 관리자) | H(`platform-backup`·bootstrap), J |
| [loadgen.yaml](loadgen.yaml) | **초안(B3).** 부하 생성 도구(loggen `serve`)가 **직접** 여는 API: `/api/v1/loadgen/{info,catalog,targets,templates,scenarios,runs}` — 대상·템플릿 편집·필드 생성기·시나리오(단계 부하, CLI와 같은 파일)·실시간 상태·이력·저장 건수 대조. 제품 server 계약이 아니다. 기존 `/api/v1/ops/loadgen`(ops-metrics)은 그대로 | B(구현), loggen 웹 화면 |

질의의 **IR 모양은 여기서 정하지 않는다.** 원본은 `spec/ir/*.schema.json`이고, OpenAPI는
그 자리를 `object` + `x-json-schema`로만 둔다. 두 곳에 적으면 반드시 어긋난다.

## 2. 버전과 변경 규칙

- 계약 버전 **v0**. `info.version`은 `0.0.0`으로 고정한다. 계약 버전은 경로(`/api/v1`)가 나타낸다.
- 같은 메이저 버전에서는 **추가만** 허용한다 (ADR-0008).
  - 허용: 새 엔드포인트, 선택 필드, 응답 필드, `enum`이 아닌 문자열의 새 값(`EngineName`, `ProcessName`).
  - 금지: 필드 이름·단위·의미 변경, 필수 필드 추가, 응답 필드 제거, `enum` 값 제거.
- 경로·스키마 이름에 제품명 `clips`를 쓰지 않는다 (ADR-0008). `spec/verify`의
  `TestNoProductNameInPaths`가 이것을 검사한다.
- 바꿔야 하면 구현을 멈추고 `spec/` 단독 PR로 먼저 제안한다 (AGENTS.md §5.4).

**PoC 전용 표시:** `tags`에 `poc`가 달린 것(`POST /api/v1/query/compare`, 부하 생성 제어)은 단계 2에서
**경로가 바뀌거나 제거된다.** 외부 연동 문서에 넣지 않는다. 리스너 관리는 S5에서 제품 기능이 되어 `poc`를 뗐다.

**"추가만" 규칙의 예외 기록:**

| 언제 | 무엇을 | 왜·호환 |
|---|---|---|
| S5 (2026-12) | `ListenerSpec.device_type`·`format_version` 제거, `POST /internal/listeners`·`DELETE /internal/listeners/{id}` 제거, `/api/v1/ops/listeners`의 `instance` 질의 인자 제거 | 사용자 결정(docs/spec/ingest-config.md §6.2 기본 구조: 리스너 = 포트·프로토콜만). 요청의 옛 칸·인자는 **무시**하고 거절하지 않는다. 쓰던 곳은 ingest-go(D4)·콘솔 목(J11)뿐이다. 자세한 방침은 ops-metrics.yaml info "S5 리스너 변경과 호환 방침" |
| S5 (2026-12) | `ingest.yaml`의 "인증 없음 허용"(`security: {}`) 제거 | IC-R17·IC-D7(장비별 토큰 필수). 토큰 없는 송신은 `401`이다. loggen(B)은 토큰을 받아 보내야 한다 |

**권한 표시 (S28):** 연산의 `x-permission`은 요구 권한(ADR-0003 형식)이고, 서버가 빌드 때 이 값으로 **경로 → 분류(굵은 권한 `view`·`change`·`export`·`account`) 표**를
생성해 판정한다(common.yaml §5, docs/spec/access.md §4.5.3). 예외는 `x-access-class`(`public`·`authenticated`·분류 이름)로 적는다. 분류가 정해지지 않은
사용자 경로는 거부되므로(기본 거부, AC-N5) **사용자 경로에는 둘 중 하나가 반드시 있다** — `spec/verify` `TestS28EveryUserOperationIsClassified`가 지킨다.
대상이 아닌 계약: `ingest.yaml`(장비 토큰), `loadgen.yaml`(측정 도구), `/internal/*` 전부.

## 3. 지표 이름 등록부

`ops-metrics.yaml`의 JSON 필드와 지표 이름(ADR-0008의 계층·도메인 네임스페이스)의 대응이다.
프로세스가 내부적으로 지표를 어떤 이름으로 들고 있든, **이 표의 이름으로 바꿔서** 노출한다.

규칙:

- 접두어는 **그 값을 측정하는 프로세스의 계층·도메인**을 따른다. 단계(`stages[]`)는 단계 이름이
  속한 도메인을 따른다: `recv`·`parse` → `data.ingest.*`, `journal_append` → `data.journal.*`,
  `store_insert` → `data.store.*`.
- **장비 종류별 지표 이름을 만들지 않는다** (ADR-0009). 장비·모듈별 분포는 이름이 아니라
  `device_type`·`module_id` **라벨 차원**으로 나타낸다.
- 누적값은 `_total`, 비율값은 `_per_sec`·`eps`, 바이트는 `_bytes`, 시간은 `_ms`로 끝낸다.
- 모든 숫자 지표는 `null`을 가질 수 있다. `null`은 **값을 모른다**는 뜻이고 0이 아니다 (common.yaml §6).
- **프로세스 구분 라벨(S4).** 아래 표의 라벨에 더해, 모든 지표는 원천 프로세스의 `process`와 (있으면)
  `instance` 라벨을 가진다. JSON에서는 `ProcessMetrics`의 최상위 값이고, `PipelineSnapshot`으로 합친 뒤에는
  행(`stages[]`, `consumers[]`, `journal.streams[]`, `ingest.listeners[]`)의 `process`·`instance`다
  (ops-metrics.yaml "프로세스 구분과 지표 포트"). 표에 `process`가 따로 적힌 행은 그 라벨이 원래부터 있던 것이다.

### 3.1 수신 — `data.ingest.*`

| 지표 이름 | JSON 필드 | 라벨 |
|---|---|---|
| `data.ingest.received.events_total` | `ingest.listeners[].received_events_total` | `listener`, `protocol`, `port` |
| `data.ingest.received.bytes_total` | `ingest.listeners[].received_bytes_total` | 위와 같다 |
| `data.ingest.received.eps` | `ingest.listeners[].eps` | 위와 같다 |
| `data.ingest.received.bytes_per_sec` | `ingest.listeners[].bytes_per_sec` | 위와 같다 |
| `data.ingest.udp.dropped_total` | `ingest.listeners[].udp_dropped_total` | 위와 같다. UDP 리스너만 |
| `data.ingest.connections` | `ingest.listeners[].connections` | 위와 같다. TCP 리스너만 |
| `data.ingest.events_total` | `ingest.by_device_type[].events_total` | `device_type` |
| `data.ingest.events_total` | `ingest.by_module[].events_total` | `module_id` |
| `data.ingest.parse.failed_total` | `ingest.by_module[].parse_failed_total` | `module_id` (S5) |
| `data.ingest.parse.partial_total` | `ingest.by_module[].parse_partial_total` | `module_id` (S5) |
| `data.ingest.device.events_total` | `ingest.by_device[].events_total` | `device_id` (S5, `include=devices`) |
| `data.ingest.device.eps` | `ingest.by_device[].eps` | `device_id` (S5) |
| `data.ingest.device.last_received` | `ingest.by_device[].last_received_at` | `device_id` (S5) |
| `data.ingest.unregistered.devices` | `ingest.unregistered_devices`, `ingest.unregistered.tracked` | – |
| `data.ingest.unregistered.evicted_total` | `ingest.unregistered.evicted_total` | – (S5) |
| `data.ingest.candidates.tracked` | `ingest.candidates.tracked` | – (S5) |
| `data.ingest.candidates.evicted_total` | `ingest.candidates.evicted_total` | – (S5) |
| `data.ingest.quarantined.events_total` | `ingest.quarantined_events_total`, `ingest.quarantine.written_lines_total` | – (S5에서 뜻을 고쳤다: **처음 보는 로그 종류**로 격리 보관한 줄. 미등록 장비가 아니다) |
| `data.ingest.quarantine.used_bytes` | `ingest.quarantine.bytes_used` | – (S5) |
| `data.ingest.quarantine.deleted_lines_total` | `ingest.quarantine.deleted_lines_total` | – (S5) |
| `data.ingest.quarantine.deleted_bytes_total` | `ingest.quarantine.deleted_bytes_total` | – (S5) |
| `data.ingest.quarantine.dropped_total` | `ingest.quarantine.dropped_total` | – (S5) |
| `data.ingest.quarantine.reprocessed_total` | `ingest.quarantine.reprocessed_lines_total` | – (S5) |
| `data.ingest.parse.failed_total` | `ingest.parse_failed_total` | – |
| `data.ingest.parse.partial_total` | `ingest.parse_partial_total` | – |
| `data.ingest.recv.p99_ms` | `latency.recv_p99_ms` | – (S5) |
| `data.ingest.config.applied_revision` | `config.applied_revision` | – (S5. `ProcessMetrics.config`) |
| `data.ingest.stage.eps` | `stages[]` 중 `stage`가 `recv`·`parse` | `stage`, `process` |

`by_device_type[]`·`by_module[]`은 상위 N개만 담는다. N은 `ingest.top_n_limit`에 있다.
그 값이 있으면 **분포가 잘렸을 수 있다**는 뜻이다.

### 3.2 Journal — `data.journal.*`

| 지표 이름 | JSON 필드 | 라벨 |
|---|---|---|
| `data.journal.stage.eps` | `stages[]` 중 `stage`가 `journal_append` | `stage`, `process` |
| `data.journal.head.next_offset` | `journal.streams[].head_next_offset` | `stream` |
| `data.journal.earliest.offset` | `journal.streams[].earliest_offset` | `stream` |
| `data.journal.segments` | `journal.streams[].segments` | `stream` |
| `data.journal.segments.deleted_total` | `journal.streams[].segments_deleted_total` | `stream` |
| `data.journal.segments.force_deleted_total` | `journal.streams[].segments_force_deleted_total` | `stream` |
| `data.journal.bytes_used` | `journal.streams[].bytes_used` | `stream` |
| `data.journal.segments.deleted_bytes_total` | `journal.streams[].segments_deleted_bytes_total` | `stream` |
| `data.journal.segments.force_deleted_bytes_total` | `journal.streams[].segments_force_deleted_bytes_total` | `stream` |
| `data.journal.records.force_deleted_unconsumed_total` | `journal.streams[].records_force_deleted_unconsumed_total` (0이 아니면 저장 전 로그를 잃음) | `stream` |
| `data.journal.hold.bytes` · `data.journal.hold.limit_bytes` | `journal.streams[].hold_bytes` · `hold_limit_bytes` | `stream` |
| `data.journal.hold.released_total` | `journal.streams[].hold_released[].total` | `stream`, `consumer`, `reason` |
| `data.journal.consumer.lag_records` | `consumers[].lag_records` | `stream`, `consumer` |
| `data.journal.consumer.lag_seconds` | `consumers[].lag_seconds` | `stream`, `consumer` |
| `data.journal.write.bytes_per_sec` | `io.journal_write_bytes_per_sec` | – |
| `data.journal.write.iops` | `io.journal_write_iops` | – |
| `data.journal.fsync.p99_ms` | `io.journal_fsync_p99_ms` | – |
| `data.journal.bytes_per_event` | `io.bytes_per_event` | – |
| `data.journal.daily_bytes_estimate` | `io.daily_bytes_estimate` | – |
| `data.journal.tmpfs.used_bytes` | `io.tmpfs_used_bytes` | – |
| `data.journal.tmpfs.used_ratio` | `io.tmpfs_used_ratio` | – |
| `data.journal.spill.active` | `io.spill_active` | – |
| `data.journal.spill.events_total` | `io.spill_events_total` | – |
| `data.journal.spill.bytes_total` | `io.spill_bytes_total` | – |
| `data.journal.disk.used_bytes` | `io.disk_used_bytes` | – |
| `data.journal.append.p99_ms` | `latency.journal_append_p99_ms` | – |

소비자 이름(`consumers[].consumer`)의 값 공간은 `spec/journal/streams.md`가 정한다
(`store`, `archive`가 필수. `realtime`, `forward-*`는 선택).

> **`data.journal.consumer.lag_*`의 이름은 아직 확정이 아니다.** `spec/journal/streams.md`
> §5 미결정 **S4**(소비자 lag 메트릭 이름)가 C1 + F6에서 정해진다. 위 두 이름은 이 표의
> **제안**이고, JSON 필드(`consumers[].lag_records`·`lag_seconds`)는 확정이다. C1이 다른
> 이름을 고르면 이 표만 고치면 된다(JSON 필드는 그대로).

### 3.3 저장 — `data.store.*`

| 지표 이름 | JSON 필드 | 라벨 |
|---|---|---|
| `data.store.stage.eps` | `stages[]` 중 `stage`가 `store_insert` | `stage`, `process` |
| `data.store.write.bytes_per_sec` | `io.store_write_bytes_per_sec` | – |
| `data.store.disk.used_bytes` | `io.store_disk_used_bytes` | – |
| `data.store.merges_running` | `io.store_merges_running` | – |
| `data.store.merge.bytes` | `io.store_merge_bytes` | – |
| `data.store.retention.delete_active` | `io.retention_delete_active` | – |
| `data.store.retention.deleted_bytes_total` | `io.retention_deleted_bytes_total` | – |
| `data.store.insert.p99_ms` | `latency.store_insert_p99_ms` | – |
| `data.store.disk.total_bytes` | `io.store_disk_total_bytes` | – (S5) |
| `data.store.disk.free_bytes` | `io.store_disk_free_bytes` | – (S5) |
| `data.store.retention.days` | `io.retention_days` | – (S5) |
| `data.store.oldest_event_time` | `io.oldest_event_time` | – (S5) |
| `data.store.days_until_disk_full` | `io.days_until_disk_full` | – (S5) |

`io`의 `store_*`는 **엔진별로 다른 프로세스가 올린다.** 어느 엔진인지는
`processes[].process`(`store-clickhouse` / `store-lucene`)로 구분한다. 지표 이름에 엔진을
넣지 않는다.

### 3.4 검색·통계 — `data.query.*`

| 지표 이름 | JSON 필드 | 라벨 |
|---|---|---|
| `data.query.in_flight` | `query.in_flight` | – |
| `data.query.qps` | `query.qps` | – |
| `data.query.rejected_total` | `query.rejected_total` | – |
| `data.query.stream.aborted_total` | `query.stream_aborted_total`, `query.by_engine[].stream_aborted_total` | 엔진별 행은 `engine` |
| `data.query.engine.*` | `query.by_engine[]` | `engine` |
| `data.query.recv_to_searchable.p50_ms` | `latency.recv_to_searchable_p50_ms` | – |
| `data.query.recv_to_searchable.p95_ms` | `latency.recv_to_searchable_p95_ms` | – |
| `data.query.event_loss_ratio` | `latency.event_loss_ratio` | – |

`recv_to_searchable`은 수신부터 검색 가능까지 **파이프라인 전체**를 가로지르지만, 값을 재는
쪽이 server(검색 가능 시점을 아는 쪽)이므로 `data.query.*`에 둔다.

`stream.aborted_total`(S4)은 `200`과 첫 바이트를 보낸 **뒤** 서버 쪽 실패로 연결을 끊은 응답 수다
(data-query.yaml `searchLogs` "스트리밍 중 오류"). 그 전에 problem으로 거절한 요청은 `rejected_total`이다 —
둘은 겹치지 않는다. 클라이언트가 이 실패를 problem으로 받지 못하므로, 운영자가 볼 수 있는 곳은 이 지표와
서버 로그(`request_id`)뿐이다. 질의 지표는 `ProcessMetrics.query`에도 자리가 있다(질의 실행이 별도 프로세스가 될 때).

**개별 질의의 응답 시간(Q1~Q12 p50/p95)은 이 API가 아니다.** `data-query.yaml`의
`meta.took_ms`를 bench(I)가 모아 분위수를 낸다.

### 3.5 프로세스·호스트 자원 — `platform.*`

| 지표 이름 | JSON 필드 | 라벨 |
|---|---|---|
| `platform.process.cpu_percent` | `resources[].cpu_percent` | `process`, `instance` |
| `platform.process.rss_bytes` | `resources[].rss_bytes` | 위와 같다 |
| `platform.process.virtual_bytes` | `resources[].virtual_bytes` | 위와 같다 |
| `platform.process.off_heap_bytes` | `resources[].off_heap_bytes` | 위와 같다 |
| `platform.process.jvm.heap_used_bytes` | `resources[].jvm_heap_used_bytes` | 위와 같다. `runtime: jvm`만 |
| `platform.process.jvm.heap_max_bytes` | `resources[].jvm_heap_max_bytes` | 위와 같다 |
| `platform.process.jvm.gc_pause_p99_ms` | `resources[].jvm_gc_pause_p99_ms` | 위와 같다 |
| `platform.process.jvm.gc_pause_total_ms` | `resources[].jvm_gc_pause_total_ms` | 위와 같다 |
| `platform.process.go.heap_bytes` | `resources[].go_heap_bytes` | `runtime: go`만 |
| `platform.process.go.gc_pause_p99_ms` | `resources[].go_gc_pause_p99_ms` | 위와 같다 |
| `platform.process.threads` | `resources[].threads` | `process`, `instance` |
| `platform.process.open_fds` | `resources[].open_fds` | 위와 같다 |
| `platform.process.last_recovery_ms` | `processes[].last_recovery_ms` | `process` |
| `platform.host.cpu_cores` | `host.cpu_cores` | – |
| `platform.host.cpu_percent` | `host.cpu_percent` | – |
| `platform.host.load_avg_1m` | `host.load_avg_1m` | – |
| `platform.host.mem_total_bytes` | `host.mem_total_bytes` | – |
| `platform.host.mem_available_bytes` | `host.mem_available_bytes` | – |
| `platform.db.status` | `databases[].status` | `kind`(`postgresql`·`clickhouse`) (S5, server가 잰다) |
| `platform.db.latency_ms` | `databases[].latency_ms` | `kind` (S5) |
| `platform.db.connections_in_use` | `databases[].connections_in_use` | `kind` (S5) |

런타임에 없는 지표(Go 프로세스의 JVM heap)는 `resources[].runtime`으로 구분한다.
이것은 **"수집 실패"가 아니다.** 수집 실패는 `processes[].status`가 나타낸다.

### 3.6 로그 전송 — `data.forwarding.*` (S24)

forwarder가 `ProcessMetrics.forwarding`으로 낸다(forwarding.md §4.12). 규칙별 행이고 라벨은 `rule_id`다 — **대상 주소·규칙 이름을 라벨로 쓰지 않는다**(바뀌면 시계열이 끊긴다).

| 지표 이름 | JSON 필드 | 라벨 |
|---|---|---|
| `data.forwarding.state` | `forwarding.rules[].state` | `rule_id` |
| `data.forwarding.sent.records_total` | `forwarding.rules[].sent_records_total` | `rule_id` |
| `data.forwarding.sent.bytes_total` | `forwarding.rules[].sent_bytes_total` | `rule_id` |
| `data.forwarding.sent.eps` | `forwarding.rules[].eps` | `rule_id` |
| `data.forwarding.sent.bytes_per_sec` | `forwarding.rules[].bytes_per_sec` | `rule_id` |
| `data.forwarding.lag_records` · `lag_seconds` | `forwarding.rules[].lag_records` · `lag_seconds` | `rule_id` (같은 값이 `data.journal.consumer.lag_*`의 `consumer=forward-<rule_id>`에도 있다) |
| `data.forwarding.hold_ratio` | `forwarding.rules[].hold_ratio` | `rule_id` |
| `data.forwarding.send.errors_total` | `forwarding.rules[].send_errors_total` | `rule_id` |
| `data.forwarding.truncated_total` · `sanitized_total` · `filtered_total` | `forwarding.rules[].truncated_records_total` · `sanitized_records_total` · `filtered_records_total` | `rule_id` |
| `data.forwarding.gaps_total` | `forwarding.rules[].gaps_total` | `rule_id` |
| `data.forwarding.e2e_latency.p95_ms` | `forwarding.rules[].e2e_latency_p95_ms` | `rule_id` |
| `data.forwarding.config.applied_revision` | `forwarding.applied_revision` | – |

`state`·`disconnected_since`·`gaps[]`·`last_error`는 화면·알람용 값이지 시계열이 아니다(Prometheus 내보내기는 O3).

### 3.7 알람 처리·통지 — `data.alerting.*` (S28)

알람 저장소·통지 발송기를 가진 프로세스(v0는 server)가 `ProcessMetrics.alerting`으로 낸다(`PipelineSnapshot.alerting`도 같은 모양). 잰 구간은
**server가 발동을 받은 순간 → 그 통지가 처음 어느 채널에 넘어간 순간**(AL-D25 "끝"의 정의: 화면 송신·Webhook 2xx·SMTP `250`)이다.
수신부터의 끝에서 끝 지연(AL-N5 5초)은 bench가 잰다 — 이 지표는 그 가운데 server 몫(alerting.md §4.2.2 5·6단계)이다.

| 지표 이름 | JSON 필드 | 라벨 |
|---|---|---|
| `data.alerting.firings_received_total` | `alerting.firings_received_total` | – |
| `data.alerting.alerts_opened_total` | `alerting.alerts_opened_total` | – |
| `data.alerting.deliveries_total` | `alerting.deliveries_total` | – |
| `data.alerting.delivery_failures_total` | `alerting.delivery_failures_total` | – |
| `data.alerting.first_handover.count_total` · `sum_ms_total` | `alerting.first_handover_total` · `first_handover_sum_ms` | – |
| `data.alerting.first_handover.max_ms` | `alerting.first_handover_max_ms` | – |
| `data.alerting.first_handover.p50_ms` · `data.alerting.first_handover.p95_ms` | `alerting.first_handover_p50_ms` · `first_handover_p95_ms` | – (히스토그램 칸으로 어림) |
| `data.alerting.first_handover.bucket` | `alerting.first_handover_buckets[]` | `le_ms` |

채널 종류별로 나누지 않는다 — 채널별 넘김 시간은 통지 기록(`NotificationRecord`, alerting.yaml)에 남는다.

### 3.8 실시간 룰 평가 — `data.realtime.*` (S29)

realtime이 `ProcessMetrics.realtime`으로 낸다. 소비자 지연은 `consumers[]`(`consumer=realtime`)에 있고 `data.journal.consumer.lag_*`로 읽는다. 누적값은 프로세스 시작부터다.

| 지표 이름 | JSON 필드 | 라벨 |
|---|---|---|
| `data.realtime.records_evaluated_total` · `batches_total` | `realtime.records_evaluated_total` · `batches_total` | – |
| `data.realtime.batch.avg_ms` · `data.realtime.batch.max_ms` | `realtime.batch_ms_avg` · `batch_ms_max` | – |
| `data.realtime.firings_total` | `realtime.fires_total` · `updates_total` · `clears_total` | `kind` = `fire`·`update`·`clear` |
| `data.realtime.keys_dropped_total` | `realtime.keys_dropped_total` | – |
| `data.realtime.handover.total` | `realtime.handover_total` | – |
| `data.realtime.handover.last_ms` · `data.realtime.handover.max_ms` | `realtime.handover_ms_last` · `handover_ms_max` | – |
| `data.realtime.send_failures_total` · `updates_dropped_total` · `batches_rejected_total` | `realtime.send_failures_total` · `updates_dropped_total` · `batches_rejected_total` | – |
| `data.realtime.records_skipped_total` | `realtime.records_skipped_total` | – |
| `data.realtime.recv_lag_ms` | `realtime.recv_lag_ms` | – |

## 4. 누가 무엇을 쓰나

| 흐름 | 쓰는 것 |
|---|---|
| H | `data-query.yaml` 구현. `common.yaml`의 오류·페이징·시간 규약을 따른다. 사전·프리셋 API는 H3. 본문 상한 초과는 `413`(S4). `query.stream_aborted_total`을 센다(S4). S5(H9): `device-registry.yaml` 전부, `/api/v1/ops/listeners*` 저장·테스트 로그, `ingest-config.yaml`의 server 쪽(스냅샷·적용 보고·리비전), 격리분 조회·재처리 중계, `PipelineSnapshot.databases`·`config`, 미등록·후보·장비별 수신 합산 |
| B (loggen) | `ingest.yaml`의 본문으로 보낸다. 기본 경로를 `/api/v1/ingest/raw`로 바꾼다 |
| F, G | `/internal/metrics`의 `io.store_*`, `stages[]`의 `store_insert`를 노출 |
| G | `remote-query.yaml` 양쪽 구현(store-lucene의 조회 API, server의 원격 어댑터) |
| C | `/internal/metrics`의 `journal`, `consumers[]`, `io.journal_*`·`spill_*`을 노출 |
| D, E | `/internal/metrics`의 `ingest`, `stages[]`의 `recv`·`parse`를 노출. `ingest.yaml` 구현. `GET /internal/listeners`(조회만, S5). 함께 띄울 때 `instance`(`go`·`java`)와 지표 포트(9101·9102) 권고를 따른다(S4). S5(D4): 스냅샷 가져가기·적용 보고(`ingest-config.yaml`), 장비 토큰(ingest.yaml), 격리 보관·`/internal/quarantine*`, `include` 지표 |
| I (bench) | `meta.took_ms`·`store_took_ms`·`scanned_rows`, `POST /api/v1/query/compare`, `/api/v1/ops/pipeline`. 부하는 `/api/v1/ops/loadgen`을 쓰지 않고 부하 생성 코드를 직접 불러 쓴다(`run-bench.sh`는 loggen을 따로 띄운다). 네트워크 포함 비교는 `took_ms`, 제외 비교는 `store_took_ms` |
| J (콘솔) | 전부. 특히 `/api/v1/ops/pipeline/stream`(SSE)와 `processes[].status` |
| H (S24) | `alerting.yaml` 공개 경로 전부·`/internal/alerting/{rules/snapshot,firings}`, 상태 평가기가 `/internal/metrics?include=devices&devices_since=`(바뀐 장비만, 1초)로 로그 끊김 판정, `forwarding.yaml`의 server 쪽(T5) |
| R (realtime, S24) | `/internal/alerting/rules/snapshot`을 가져가고 `/internal/alerting/firings`로 넘김, `/internal/alerting/state`·`/internal/metrics`(포트 9301)를 연다 |
| forwarder (S24) | `/internal/forwarding/{snapshot,applied}`를 부르고 `/internal/forwarding/{preview,test}`·`/internal/metrics`(`forwarding`, 포트 9401)를 연다 |
| D (S24) | `/internal/metrics`의 `devices_since`·`by_device_mode`·`by_device_cursor`(바뀐 장비만) |
| P (S28) | `access.yaml` 전부(P3 `platform-iam`), 경로 → 분류 표 생성과 `allows`(P4 `platform-authz`, common.yaml §5), `audit.yaml` 조회·CSV·무결성 검사(P5) |
| H (S28) | 인증·권한 필터, `RequestIdentity` 세션 구현(H-a), `alerting.yaml` 유지보수 창, `ProcessMetrics.alerting` |
| J (S28) | 로그인·비밀번호 변경, System › Users·Audit, 보안 설정, `GET /api/v1/session`의 `permissions`로 메뉴·단추 숨기기(J-a) |

**web은 ingest·journal에 직접 붙지 않는다.** 항상 clips-server를 거친다. `/internal/`은
외부 노출 금지다 (ADR-0008).

## 5. 미결정

v0에서 **일부러 정하지 않은** 것이다. 구현 흐름이 여기에 걸리면 추측하지 말고 보고한다.

| ID | 내용 | 임시 처리 | 결정 시점·주체 |
|---|---|---|---|
| O1 | 엔진 목록 조회 엔드포인트(`GET /api/v1/query/engines`)가 없다. `EngineName`은 열거로 닫지 않았다 | 콘솔(J)은 `clickhouse`·`lucene` 두 이름을 안다고 가정한다 | J1이 엔진 선택 UI를 붙일 때. `spec/interfaces/query-engine.md` 미결정 Q1(capability 조회)과 **같은 결정이다.** 함께 정한다 |
| O2 | 서버 측 **지표 이력 조회** 엔드포인트가 없다 | 화면의 "최근 5분"은 클라이언트가 SSE 스트림을 누적해서 그린다. 새로고침하면 이력이 사라진다 | J1 모니터링 화면 구현 중, 새로고침 후에도 이력이 필요하다고 판명되면. J가 제안한다 |
| O3 | `/internal/metrics`를 Prometheus 텍스트 형식으로도 낼지 | v0는 JSON만 쓴다 | 단계 2 운영 배포(deploy) 설계 시 |
| O4 | 검색 프리셋에서 한 범위 축에 **여러 값**(장비 유형 칩 두 개)을 골랐을 때 프리셋을 합치는 규칙 | 화면이 그 축을 생략해 보낸다(넓은 범위 프리셋을 받는다) | J2가 범위 선택을 구현하면서 불편이 확인되면. J가 제안한다 |
| O5 | 사전 `display_name`·프리셋의 **다국어(ko/en)** | `display_name`은 언어 하나(콘텐츠에 적힌 그대로). 언어별 자리를 미리 두지 않았다 — 나중에 선택 필드(예: `display_names: {ko, en}`)를 더해도 추가 변경이다 | 단계 2 web i18n 설계 시. A(콘텐츠)와 함께 |
| O6 | HTTP 수집의 **중복 제거 키**(요청·줄 단위 멱등성) | 전달 보장은 최소 한 번. 응답 전에 연결이 끊겨 다시 보내면 중복이 생길 수 있다 | 단계 2 Edge·외부 송신기 연동 설계 시 |
| O7 | HTTP 수집에서 **UTF-8이 아닌 원본**(CP949 등)을 싣는 방법 | `raw`는 JSON 문자열(UTF-8)만 받는다. 송신자가 변환한다 | D1·E1이 실제 장비 인코딩을 확인할 때. 필요하면 선택 멤버(예: `raw_base64`)를 더한다 |
| O8 | 원격 조회 스트림(remote-query.yaml)의 **전송 최적화** — 압축(gzip), HTTP/2, 바이너리 행 형식 | v0는 압축 없는 NDJSON. 줄 형식은 키 하나짜리 객체라 새 줄 종류·새 형식을 추가로 더할 수 있다 | G1·I1이 측정해 직렬화·전송 비용이 `took_ms`와 `store_took_ms`의 차이를 지배하면. G가 제안한다 |
| O9 | 원격 조회 API에 `poc` 태그를 달지 | **달지 않았다.** 저장소 이름에 묶지 않은 내부 계약이고, `/internal/`은 이미 외부 문서에서 빠진다. 단계 2에서 Lucene이 빠져도 계약은 다음 저장소 프로세스의 자리로 남는다 | 단계 2 저장소 결정 후. 저장소 프로세스가 하나도 남지 않으면 그때 제거한다(구현이 없는 내부 경로라 외부 호환 문제가 없다) |
| O10 | `GET /api/v1/logs/device-types`를 **장비 관리(등록 장비)와 합치는 규칙** — 기본을 교집합으로 할지, 등록됐지만 로그가 없는 유형을 0건으로 보일지 | 장비 관리가 없어 요약 표만 쓴다(`registry: none`, `registered: null`). `registered_only`는 무시한다 | 장비 대장 계약은 S5(`device-registry.yaml`)로 생겼다. 합치는 규칙은 H9 구현 때 H7·J9 담당과 함께 정한다 (A8) |
| O11 | 사용자 정의 장비 유형의 형식(`DeviceTypeDefinition`) — 이름 패턴, 코드 범위(내장 1~999·사용자 1000~), `OTHER` 묶음, OCSF `device.type_id` 대응 | **결정됨(사용자 확정 2026-12-06, A9).** ID는 `A`–`Z`·`0`–`9`·`_`·`-`, 2~32자, 대문자 저장(소문자 입력은 정규화), 유일성은 대소문자 무시·`-`와 `_` 같은 글자. 코드는 시스템 발급(내장 1~999·사용자 1000~, 재사용 금지), 지우기는 `retired`. 엔드포인트는 S5에서 더했다(`device-registry.yaml` `/api/v1/device-types*`, 사용자 정의 상한 1,000) | 해결 (S5) |
| O12 | **벽걸이 세션을 화면으로 넘기는 방법** — access.md AC-D8은 "최상위 관리자가 읽기 관리자 계정에 벽걸이 세션을 발급"까지만 정했다 | **S28 제안(lead 결정 필요):** 발급 응답에 1회용 `kiosk_code`(10분)를 주고, 벽걸이 브라우저가 `POST /api/v1/session`(`KioskLoginRequest`)으로 바꾼다(access.yaml). 세션 식별자를 발급자 화면에 싣지 않으려는 것. 다른 길: 발급자 브라우저에서 바로 새 창으로 넘기기 | J-a 착수 전. 사용자·lead가 정하면 이 행을 고친다(계약은 선택 경로라 바꿔도 추가·제거가 작다) |

대량 내보내기(Q6)의 전송 형식은 여기가 아니라 `spec/interfaces/query-engine.md` 미결정 Q4다.
v0의 응답 본문 형식은 JSON 하나이고 CSV·Excel 변환은 범위 밖이다.

다른 디렉터리의 미결정: `spec/ir/README.md` §10 (I1~I10),
`spec/journal/segment-format.md` §11 (J1~J4), `spec/journal/streams.md` §5 (S1~S4),
`spec/interfaces/query-engine.md` §8 (Q1~Q6), `spec/interfaces/store-writer.md` §9 (W1~W5).
