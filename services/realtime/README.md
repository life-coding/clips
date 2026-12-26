# realtime — 실시간 룰 평가 (작업 R1)

Journal `received`를 소비자 `realtime`으로 읽어 **실시간 룰**을 평가하고, 발동을 server에 **바로** 넘긴다.
기준: [docs/spec/alerting.md](../../docs/spec/alerting.md) 확정 v2 §4.1·§4.2·§4.3.2·§4.3.3, [spec/interfaces/realtime-alerting.md](../../spec/interfaces/realtime-alerting.md),
[spec/openapi/alerting.yaml](../../spec/openapi/alerting.yaml) `internal` 경로. 실시간 통계·상태 관리·Live Tail(architecture.md §4.5)은 아직 없다.

```
server ── GET /internal/alerting/rules/snapshot (long-poll) ──▶ RuleLoader ─▶ RuleSnapshotReader(digest·IR 검사·컴파일)
Journal received ─▶ RealtimeConsumer(묶음 512줄) ─▶ RuleEngine(헤더 → 필터 → 키 → 1초 칸) ─▶ FiringSender ── POST /internal/alerting/firings ──▶ server
                                     └ 발동을 server가 받은 뒤 위치 확정(CommitCandidates)
GET /internal/alerting/state · /internal/metrics (루프백 9301) ◀── server
```

## 1. 구성

| 클래스 | 하는 일 |
|---|---|
| `RealtimeService`·`RealtimeMain` | 조립·입구. 설정 키 `data.journal.root`·`data.realtime.*`(`RealtimeSettings`). `realtime [--journal-config <journal.json>] [<속성 파일>]` |
| `SharedJournalSettings` | 공유 Journal 설정 파일(`/etc/clips/journal.json`, `data.journal.*`만)을 자기 설정보다 먼저 읽는다. 같은 키가 자기 설정에 있으면 기동 거절(operations.md §4.4, journal/go/shared.go와 같은 규칙) |
| `RuleLoader` | long-poll(`since`·`wait=30`), 503·연결 실패 백오프 1→30초, 받은 본문을 로컬 파일로(임시 파일 + rename), 기동 때 digest가 맞으면 복원 |
| `RuleSnapshotReader`·`FilterCompiler`·`Condition` | digest(JCS + SHA-256) 확인, 룰마다 IR 범위 검사(§4.3.2) → 평가용 노드. 범위 밖은 그 룰만 `error` |
| `RuleEngine`·`KeyTable`·`GroupKey` | 미끄럼 창(키마다 1초 칸 고리), M번째 레코드에서 `fire`, 억제 창 동안 10초마다 `update`, 연속 2번 평가 아래면 `clear`(AL-D7), `clear_filter`면 `clear`+memo(AL-D24), 키 상한·메모리 예산 |
| `FiringSender` | 큐(상한 10,000 — 넘치면 오래된 `update`부터 버림, `fire`·`clear`로 차면 읽기를 막음), 묶음 1,000개/1 MiB, 같은 `firing_id`로 재전송(0.2→30초) |
| `RealtimeConsumer`·`CommitCandidates`·`GapLog` | 묶음 읽기·평가(읽기 한도 `written`), 발동 확인 뒤 1초마다 커밋, 지워진 구간(열 때·읽는 중)은 Journal 알림을 기록(근사 시각 포함, 같은 세대·`from_offset`은 합침) 후 건너뜀 |
| `InternalServer` | `GET /internal/alerting/state`(RealtimeRuleState — 내부 토큰 필요), `GET /internal/metrics`(ProcessMetrics `consumers[]` — 토큰 없이) |
| 내부 토큰(FX10) | 환경 변수 `PLATFORM_INTERNAL_TOKEN`(없으면 개발 기본값 + 경고, `PLATFORM_INTERNAL_TOKEN_REQUIRED=true`면 기동 거절). 룰 스냅샷·발동 넘김에 `X-Internal-Token`을 보낸다. 401은 버리지 않고 다시 보낸다 |

## 2. 결정 (작업 R1)

| 결정 | 이유 |
|---|---|
| 칸은 레코드 **수신 시각**(`recv_time`)으로 고르고, 평가 시각 = 본 레코드의 가장 늦은 수신 초(로그가 없으면 벽시계) | 장비 시계는 틀릴 수 있다(§4.2.1). 재시작 뒤 따라잡을 때도 같은 칸에 들어가야 창이 맞다 |
| `fire`의 `first_recv_time`·`last_recv_time` = 임계를 넘긴 **그 로그**의 수신 시각 | 계약 §3 "t0 = 조건을 처음 참으로 만든 로그의 수신 시각" |
| 억제 창이 지난 뒤 아직 임계 위면 다시 `fire`, `clear` 뒤 다시 넘으면 `fire` | 계약 §3 "억제 창이 지난 뒤 realtime은 다시 fire" — 새 알람·다시 열기·묶기는 server가 정한다 |
| `clear_filter`로 해소하면 그 키의 창을 비운다 | 남은 건수로 다음 로그에서 곧바로 다시 발동하지 않게 |
| 묶음 키 문자열은 **원래 바이트**로 묶는다(접지 않는다). 값 1,024바이트까지 | 발동 값은 실제 철자여야 한다(§3.17 대표값 정신). ci 필드의 `Allow`·`allow`는 다른 키가 된다 — R1 PR "남은 문제" |
| 문자열 비교 키: ASCII는 버퍼에서 바로 접고, ASCII 밖 값만 `String.toLowerCase(Locale.ROOT)` | 레코드마다 객체를 만들지 않는다(AGENTS.md §5.6). 서버 기준 구현과 같은 키(미결정 I10) |
| `contains`는 KMP, 값 16 KiB까지만 본다 | 적대적 입력이 평가 시간을 늘리지 못하게(§6 "값 길이 상한 안에서") |
| 메모리 예산(기본 512 MiB, `data.realtime.state_memory_bytes`)을 `key_limit`과 함께 건다 | 15분 창(900칸) × 키 1만 = 룰 하나 36 MB. 룰이 많으면 key_limit 안에서도 힙을 넘는다 |
| 룰을 모르면 Journal을 **읽지 않는다** | 읽고 버리면 그 구간을 영영 평가하지 못한다(§2 "기동"). 지연 지표가 그대로 드러낸다 |
| 커밋은 1초마다, 발동이 server에 닿은 묶음까지만 | 커밋은 파일 쓰기 + rename이다. 확정 전 죽으면 다시 읽어 다시 판정한다(§4) |
| 공통·카테고리 필드만 평가한다(장비 고유 필드는 `error`) | 장비 고유 필드는 장비 유형마다 field_id가 다르다(Parsers 칸 표) — 1차 범위 밖 |

## 3. 아직 계약대로 못 한 것

| 항목 | 지금 | 막힌 곳 |
|---|---|---|
| `JournalGap.generation` | `null`(합치기 키로만 쓴다). `from_time`·`to_time`은 Journal 알림의 근사 시각(K2) | ops-metrics.yaml은 정수인데 세대는 16바이트 무작위 ID다 — 칸 모양은 spec(K2 남은 문제) |
| 창 상태 스냅샷·복원(§4 "창 상태") | 없다 — 재시작하면 커밋 위치부터 빈 창으로 다시 센다 | R1 범위 밖(작업 문서 할 일에 없다) |
| 평가 시간·발동 수·넘김 지연을 `/internal/metrics`로 | 프로세스 안(`RealtimeMetrics`)에만 — ProcessMetrics에 자리가 없다 | spec(ops-metrics.yaml) |

## 4. 테스트

```bash
./gradlew :services:realtime:test    # 단위 + 가짜 server 통합(루프백만). Journal은 임시 디렉터리에 실제 writer로 쓴다
```

`RuleEngineJournalTest`가 Journal 시험 세그먼트로 발동·update·clear·키 상한·범위 밖 룰을, `RealtimeHandoverTest`가 가짜 server로
long-poll 적재 → 발동 넘김 → 위치 확정과 server 장애 재전송을 보고 **레코드 → 넘김 지연**을 출력한다(`[R1 지연]`).
