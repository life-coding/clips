# realtime ↔ server 알람 규약 v0 (작업 S24)

> 상태: **v0** (S24, 2026-12-21). 기준 명세: [docs/spec/alerting.md](../../docs/spec/alerting.md) **확정 v2** §4.1·§4.2·§4.3.2·§4.3.3·§4.9 #5, 결정 AL-D7·D17·D19·D21·D24.
> 본문 모양(HTTP)은 [spec/openapi/alerting.yaml](../openapi/alerting.yaml)의 `internal` 태그 경로다. 이 문서는 **동작 규약**만 적는다(두 곳에 모양을 적지 않는다).
> 구현: R(realtime — `services/realtime/`, Java), H(server 알람 저장소).

> 쉬운 요약: realtime은 server에서 **실시간 룰 묶음**을 가져가(long-poll), Journal `received`를 읽으며 룰마다 "N분에 M건"을 세고,
> 넘는 순간 server에 **발동**을 바로 넘긴다. server는 그것을 알람으로 저장하고 통지한다. realtime은 DB를 모르고, server는 Journal을 읽지 않는다.

## 1. 경계

| 쪽 | 한다 | 하지 않는다 |
|---|---|---|
| realtime | 룰 스냅샷 적용, IR 필터 평가(§4.3.2 범위), 묶음 키별 1초 칸 미끄럼 창, 키 상한(AL-N8), 조건 해소 판정(AL-D7·D24), 발동 넘김, 스냅샷·복원(재시작 뒤 이어 세기) | 묶기·억제 창의 **최종 판단**, 유지보수 창, 처리 상태, 통지, PostgreSQL 접근 |
| server | 룰 저장·검증·`kind` 결정(AL-D22), 스냅샷 제공, 발동 받아 묶기·억제·유지보수 창·알람 저장, 통지, 룰 상태 표시 | Journal 읽기(실시간 룰 평가), 이벤트 단위 처리 |

알림은 Journal `event` 스트림을 거치지 않는다(alerting.md §4.1 — commit 간격 + polling 한 바퀴가 더 붙는다). 이력 사본은 server가 `event` 스트림에 쓴다.

## 2. 룰 적재 — `GET /internal/alerting/rules/snapshot`

| 규칙 | 내용 |
|---|---|
| 방식 | **가져가기 + 변경 알림 long-poll**. ingest-config.yaml `GET /internal/config/snapshot`(IC-D6)과 같은 규칙: `since`=지금 적용한 리비전, `wait`=30 권고, 새 리비전이면 바로 `200`, 없으면 `304` |
| 변경 알림 | server 안에서 PostgreSQL `LISTEN/NOTIFY`로 룰·덮어쓰기 변경을 안다(alerting.md §4.9 #5 · ADR-0010 결정 1-2). realtime에는 long-poll로 전한다 — realtime이 DB 자격 증명·스키마를 알지 않게(ingest-config.md §4.5 (다)를 고르지 않은 이유와 같다) |
| 리비전 | 알람 룰 **전용**(증가만). 수신 설정·전송 설정 리비전과 따로다 |
| 내용 | 켜진 `realtime` 룰 전부(모든 테넌트), 덮어쓰기 적용 값, 장비 유형은 코드로, 억제 창은 초로(`RealtimeRule`). 키 상한 `key_limit` |
| 적용 | 받기 → `digest` 확인 → 룰마다 IR 검사(§4.3.2 범위). **범위 밖 룰은 그 룰만** 싣지 않고 상태 `error`로 보인다 — 나머지는 적용한다. 바뀐 룰은 **묶음(배치) 경계**에서 교체한다 |
| 판이 바뀐 룰 | `rule_version`이 바뀌면 그 룰의 창·키 상태를 **버리고** 새로 센다(조건이 바뀐 창의 건수를 이어 쓰면 틀린다). `rule_version`이 같고 덮어쓰기(임계·억제 창)만 바뀌었으면 창을 유지한다 |
| 기동 | 로컬 스냅샷 파일(마지막 적용분, `digest`가 맞을 때만) → 없으면 server를 기다린다. 룰을 모르면 **아무것도 평가하지 않는다**(`applied_revision: null`) |

## 3. 발동 넘김 — `POST /internal/alerting/firings`

| 규칙 | 내용 |
|---|---|
| `fire` | 미끄럼 창 합이 `count_gte`에 닿는 **그 로그를 본 순간** 바로 보낸다(텀블링 창 금지 — §4.2.2 끝). 묶음에 모으지 않는다 — 5초 예산의 5번 단계(300ms) |
| `update` | 발동 뒤 같은 키는 `suppress_seconds` 동안 `fire`를 다시 보내지 않고, 그동안 더 온 건수를 **10초마다** 모아 보낸다(§4.3.3 — server 호출이 이벤트 수만큼 늘지 않게) |
| `clear` | ① 연속 2번 평가(1초 칸 경계)에서 창 합이 `count_gte` 아래(AL-D7) ② `clear_filter`에 맞는 로그(AL-D24, `memo`에 사유). 열린 알람이 없으면 server가 무시한다 |
| 억제 창이 지난 뒤 | realtime은 다시 `fire`를 보낸다. 새 알람을 만들지, 해결된 알람을 다시 열지, 열린 알람에 묶을지는 **server가 정한다**(realtime은 처리 상태를 모른다) |
| t0 | `first_recv_time` = 조건을 처음 참으로 만든 로그의 **수신 시각**(`recv_time`, §4.2.1). 장비 시계(`event_time`)는 쓰지 않는다 |
| 대상·키 | `scope`가 `device`면 `device_id`, `site`면 `site_id`가 묶음 키 앞에 붙는다(그 단위 안에서 센다). `group_values`는 문자열로 정규화하고 256자에서 자른다(적대적 입력) |
| 멱등 | `firing_id`로. server는 최근 10분을 기억하고 같은 것을 `duplicate`로 답한다. realtime은 응답을 못 받으면 같은 묶음을 다시 보낸다(지수 백오프 — 권고 0.2초에서 시작, 최대 30초. R이 정한다) |
| 늦은 판정 | 재시작·밀림 뒤 따라잡으며 판정한 것은 `late: true`(§4.2.4 #4). 판정 기준: 그 로그의 `recv_time`이 판정 시각보다 **5초 넘게** 앞선다 |
| server 장애 | 넘기지 못한 발동은 메모리 큐(상한은 R이 정한다 — 권고 10,000건. 넘으면 오래된 `update`부터 버리고 센다 — `fire`·`clear`는 버리지 않는다)에 두고 다시 보낸다. 큐가 `fire`로 차면 Journal 읽기를 멈춘다(위치를 확정하지 않는다 — 다시 읽어 다시 판정한다) |
| 내부 토큰 | 두 경로 모두 `X-Internal-Token`을 보낸다(alerting.yaml `internalToken`, common.yaml §5). `401`은 토큰 설정이 어긋난 것이다 — 발동을 버리지 않고 server 장애처럼 큐에 두고 다시 보낸다 |

## 4. 위치·스냅샷과 전달 보장

| 규칙 | 내용 |
|---|---|
| 소비자 | Journal `received`의 소비자 `realtime`(spec/journal/streams.md §2 — 선택 소비자) |
| 읽는 끝 | 디스크 모드에서도 5초를 지키려고 **"쓰인 위치"(`written`)까지 읽는다**(AL-D19, spec/journal/streams.md §2.1 — realtime 기본값). `written`이 없으면 reader가 `head`로 물러선다 |
| 근거는 offset이 아니다 | `head` 뒤에서 읽은 레코드는 잠정이라 전원 장애 뒤 offset이 다른 레코드에 다시 붙는다(streams.md §2.1 1·2번). 그래서 발동(`Firing`)에 Journal 위치를 싣지 않는다 — 근거는 `first_recv_time`·`last_recv_time`과 룰 IR이다. 근거 구간을 검색했을 때 로그가 비어 있을 수 있다(AL-D19) |
| 잃은 구간 | realtime은 따라잡기 전에 지워진 구간을 **건너뛰고**(streams.md §3.5, `on_out_of_range = skip`) `GET /internal/alerting/state`의 `gaps`·`gaps_total`에 남긴 **뒤** 커밋한다. "실시간 알람 누락 구간" 시스템 알람의 조건은 alerting.md가 정할 몫이다(RA-Q2) |
| 위치 확정 | 묶음의 발동을 **모두 server가 받은 뒤**(응답 `200`)에 offset을 확정한다 — 확정 뒤 죽어도 발동을 잃지 않는다. 확정 전 죽으면 다시 읽어 다시 판정하고, 같은 키·같은 창이면 server가 열린 알람에 묶는다(중복 알람은 생기지 않고 건수가 조금 더 셀 수 있다) |
| 창 상태 | 1초 칸 고리·키 표를 스냅샷에 넣어 재시작 뒤 이어 센다(architecture.md §4.5). 스냅샷은 offset과 함께 원자적으로(임시 파일 + rename) 쓴다 |
| 유실 허용 | "쓰인 위치"까지 읽으면 전원 장애 때 알람은 났는데 로그는 사라지는 경우가 생긴다 — AL-D19·MG-D11이 허용했다 |

## 5. 룰 상태 — `GET /internal/alerting/state`

server는 1초마다 읽어 룰 목록 `AlertRule.status`를 채운다: `ok` / `key_limit_exceeded`(AL-N8 — 새 키를 세지 않는다, `keys_dropped_total`) / `error`(IR 범위 밖 등).
**소비자 지연**은 여기가 아니라 realtime `GET /internal/metrics`의 `consumers[]`(ops-metrics.yaml)이고, server 상태 평가기가 그것으로 `sys.realtime_lag`(> 2초가 3초)를 판정한다.
realtime이 죽으면 이 경로가 답하지 않고 `sys.process_down`이 난다 — 판정하는 쪽(server)과 판정 대상(realtime)이 다르다(alerting.md §4.1).

## 6. 성능 규칙 (AL-N7, AGENTS.md §5.6)

- 이벤트마다 객체·문자열을 만들지 않는다. 묶음 단위로 헤더 조건(`device_type`)을 먼저 보고, 통과한 레코드만 본문 칸을 푼다.
- 정규식 없음(AL-D21). 와일드카드는 앞 고정 + `*` 하나(§4.3.2). 문자열 비교는 값 길이 상한 안에서 바이트로 한다.
- 묶음 키 문자열은 **발동할 때만** 만든다 — 세는 동안은 키의 해시·바이트 조각으로 표를 찾는다.
- 목표: 2만 eps에서 소비자 지연 p95 ≤ 0.5초, 묶음(512줄)당 평가 ≤ 50ms(측정 필요 — alerting.md §4.2.2 #4).

## 7. 버전과 변경 규칙

같은 메이저 버전에서 **추가만**(새 선택 칸, 새 `outcome`·`state` 값). realtime과 server는 따로 올라갈 수 있다 — 모르는 칸은 무시하고, 모르는 `outcome`은 `ignored`로 다룬다.

## 8. 미결정

| # | 질문 | 임시 처리 |
|---|---|---|
| RA-Q1 | 룰 적재를 **long-poll 스냅샷**(이 문서)으로 할지, realtime이 PostgreSQL에 붙어 `LISTEN/NOTIFY`를 직접 받을지. alerting.md §4.9 #5는 "룰 변경 알림은 LISTEN/NOTIFY"라고만 적었다 | **long-poll 스냅샷.** 이 저장소의 앞선 결정(IC-D6 ingest, FW-D7·§4.9 forwarder)과 같은 모양이고, server 안에서 LISTEN/NOTIFY를 쓰므로 명세 문장과 어긋나지 않는다. 사용자 확인 필요(S24 PR) |
| RA-Q2 | "실시간 알람 누락 구간" 시스템 알람(streams.md §3.5가 알람 명세에 넘긴 것)의 조건·심각도·기본 켜짐 | 입력(`gaps`·`gaps_total`)만 계약에 두었다. 판정 이름·콘텐츠는 alerting.md 보완 뒤 |
