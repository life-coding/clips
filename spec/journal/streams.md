# Journal 스트림과 소비자 v0

> 상태: v0 · **3판** (작업 F4 → S23: 쓰인 위치 읽기, 보류 소비자, 잃은 구간 → C9: 아직 없는 필수 소비자, 가득 참 지표). 변경 기록은 §4.1. 구현은 C 흐름(`journal/go`, `journal/java`).
> 기준 문서: docs/architecture.md §3.4, §4.3, §4.7 · docs/spec/alerting.md 확정 v2 AL-D19 · docs/spec/forwarding.md 확정 v1 FW-D1·FW-D2·§4.5

[segment-format.md](segment-format.md)가 **바이트**를 정하고, 이 문서가
**스트림 이름, 소비자 이름, 삭제 조건**을 정한다.

---

## 1. 스트림

스트림은 디렉터리 하나이고, 그 안에 writer가 하나다. 보관 정책과 소비자를 따로
관리하기 위해 스트림을 나눈다.

| 스트림 | 내용 | 생산자 | 단계 |
|---|---|---|---|
| `received` | 장비에서 수신한 로그 | ingest(수신·파싱·정규화) | 1 |
| `event` | clips 자체 분석 로그: 알람, 인시던트, 상태 변화, 통계 요약, 감사로그 (docs/architecture.md §4.7) | realtime(로컬 append), server(ingest 내부 API 경유) | 2 |

- 스트림 이름은 이 두 개로 고정한다. 새 스트림을 추가하려면 `spec/` 변경 PR이 필요하다.
- 스트림 이름 문자 규칙: `[a-z][a-z0-9_]{0,31}` (디렉터리 이름이 된다).
- `event` 스트림의 레코드는 `FLAG_SYNTHETIC`을 세운다(record.proto).
- 단계 1(PoC)에서 실제로 쓰는 스트림은 `received` 하나다. `event`는 디렉터리와
  이름만 미리 고정해 둔다. 생산자 구현은 단계 2다.

---

## 2. 소비자

소비자 이름은 `consumers/<name>.offset` 파일 이름이 된다.
문자 규칙: `[a-z0-9][a-z0-9_-]{0,63}`.

| 소비자 | 역할 | 필수 여부 | 기본 시작 위치 | 읽기 한도 (§2.1) | 범위 초과 (§3.5) |
|---|---|---|---|---|---|
| `store` | 저장소에 넣는다(store-clickhouse 또는 store-lucene). spec/interfaces/store-writer.md | **필수** | `earliest` | `head`만 | 오류 |
| `archive` | 닫힌 세그먼트를 압축·해시체인을 붙여 아카이브로 옮긴다 | `received`에서 **필수** / `event`에서는 미결정(§5 S1) | `earliest` | `head`만 | 오류 |
| `realtime` | 실시간 탐지·상태 갱신 | 선택 | `latest` | **`written`**(기본) 또는 `head` | **건너뛰기**(기본, S5 결정) |
| `forward-<대상>` | 외부로 전송. 전송 규칙마다 소비자 하나(docs/spec/forwarding.md) | 선택, **보류 소비자**(§3.4) | `latest` | `head`만 | **건너뛰기**(기본) |

- **필수 소비자**는 세그먼트 삭제 조건에 들어가는 소비자다(§3). 단 `archive`는 그 스트림에 `consumers/archive.offset`이
  **생긴 뒤부터** 삭제 조건에 든다(§3.1 조건 2, C9). `store`는 파일이 없어도 든다(아직 아무것도 저장하지 않았다는 뜻이다).
- **보류 소비자**(`forward-*`)는 한도 안에서만 일반 삭제를 막는다(§3.4, FW-D1).
- 그 밖의 선택 소비자(`realtime`)가 멈춰 있으면 세그먼트는 삭제될 수 있다. 그 소비자는 따라잡지 못한
  구간을 잃는다. `realtime`은 멈추지 않고 건너뛰며 잃은 구간을 받는다(§3.5, S5 결정). 보류 소비자도 한도를 넘으면 같다(§3.5).
- `FLAG_SKIP_STORE` / `FLAG_SKIP_ARCHIVE` / `FLAG_SKIP_FORWARD`가 세워진 레코드는
  해당 소비자가 **건너뛴다**. 건너뛴 레코드도 offset은 진행한다.
- 소비자가 같은 이름으로 둘 이상 동시에 돌 수 없다(offset 파일이 하나다).
  병렬 처리가 필요하면 소비자 안에서 한다.

### 2.1 읽기 한도: `head`와 `written` (S23, AL-D19)

**왜:** 디스크(durable) 모드에서 `head`는 fsync가 끝나야 움직이고, fsync가 1초~33초 멈춘 기록이 있다.
realtime이 `head`를 기다리면 실시간 알람 5초를 못 지킨다(docs/spec/alerting.md §4.2.4 #1). AL-D19는 realtime이
fsync를 기다리지 않고 **writer가 쓴 위치**까지 읽게 하고, 그 대가로 전원·OS 장애 때 "알람은 났는데 로그는 없다"를
받아들였다(MG-D11).

| 항목 | 규칙 |
|---|---|
| reader 옵션 | `read_limit` = `head`(지속된 위치까지, **기본**) 또는 `written`(쓰인 위치까지, 유실 감수). 위치 파일은 segment-format.md §8(`head`)·§8.2(`written`) |
| 허용하는 소비자 | **`realtime`만.** reader는 다른 소비자 이름으로 `written`을 요청하면 **열기를 거부**한다(설정 실수가 조용한 중복·유실이 되지 않게) |
| 왜 store·archive·forward-\*는 안 되나 | 장애로 사라진 레코드의 offset은 복구 뒤 **다른 레코드에 다시 붙는다**(아래). store는 멱등 키 `(stream, generation, offset)`로 중복을 거르므로 사라진 레코드를 넣었다면 새 레코드를 "이미 넣음"으로 **조용히 버린다**. archive는 보관본이 원본과 달라진다. forward-\*는 외부로 이미 보낸 것을 되돌릴 수 없다 |
| realtime 기본값 | `written`. performance 모드(tmpfs)에서는 `written`과 `head`가 사실상 같아 손해가 없으므로 모드와 상관없이 같은 값을 쓴다 |
| `written`이 없을 때 | `head`로 물러선다(옛 writer, Java writer가 아직 공개하지 않을 때, 파일이 깨졌을 때). 오류가 아니다 |

**전원·OS 장애 때 무엇이 보이고 무엇이 사라지나**

| 경우 | `head`까지 (store 등) | `written`까지 (realtime) |
|---|---|---|
| ingest 프로세스만 죽음 | 잃지 않는다 | **잃지 않는다.** 쓰인 블록은 커널 페이지 캐시에 남아 결국 디스크에 간다. 재시작한 writer의 복구(segment-format.md §6)가 그 블록을 그대로 찾는다 |
| OS 멈춤·전원 장애 | 마지막 commit 뒤 레코드를 잃을 수 있다(performance 모드는 지금도 그렇다) | 위에 더해 **realtime이 이미 본 레코드**가 사라질 수 있다 — 마지막 fsync 이후 쓰인 블록(durable 모드에서 보통 commit 간격 200ms어치, fsync가 멈췄다면 그 시간만큼) |

**읽은 레코드가 나중에 사라질 수 있음을 realtime이 다루는 법**

1. `head` 뒤에서 읽은 레코드는 **잠정**이다. 전원·OS 장애 뒤 writer는 지속된 끝(복구된 `next_offset`)에서 다시 쓰므로, 사라진 레코드의
   offset은 **다른 레코드에 다시 붙는다**(segment-format.md §3의 "재사용하지 않는다"는 지속된 레코드에 대한 약속이다).
2. 그래서 realtime은 `(stream, generation, offset)`을 알람의 **영구 식별자·근거로 쓰지 않는다.** 알람 근거는 시각 범위·조건(IR)으로
   남긴다(docs/spec/alerting.md §4.9 #5의 첫/마지막 `recv_time`). 근거 구간을 검색했을 때 로그가 비어 있을 수 있음을 받아들인다(AL-D19).
3. realtime은 `head`보다 앞선 offset을 커밋할 수 있다. 장애 뒤 writer 복구가 그 offset 파일을 복구값으로 되돌리고 경고한다
   (segment-format.md §6 7번). realtime은 되돌아간 위치부터 **새 레코드**를 다시 받는다. 같은 조건이면 알람이 다시 날 수 있고,
   중복 통지는 realtime·server의 묶음 키 규칙이 거른다(알람 쪽 책임).
4. realtime의 메모리 상태(미끄럼 창 카운트)는 OS 장애 때 어차피 사라지므로 사라진 레코드를 빼는 보정은 하지 않는다.

---

## 3. 세그먼트 삭제

삭제 조건은 두 가지다. **일반 삭제**가 기본이고, **강제 삭제**는 디스크·tmpfs를
지키기 위한 안전장치다.

### 3.1 일반 삭제

세그먼트는 다음을 **모두** 만족할 때 삭제한다.

1. `sealed`다(쓰고 있는 세그먼트는 삭제하지 않는다).
2. 모든 **필수 소비자**의 `committed_next_offset > 그 세그먼트의 마지막 레코드 offset`.
   offset 파일이 없는 필수 소비자는 0으로 본다(삭제를 막는다). **예외(C9):** `archive`는 offset 파일이 없으면 이 조건에서 뺀다.
   왜: 아카이브는 아직 구현되지 않았다(§5 S1, segment-format.md §11 J1). 아무도 돌리지 않는 소비자를 필수로 두면 일반 삭제가
   영원히 멈추고, Journal은 강제 삭제(§3.2)로만 비워진다 — 평소에도 한도까지 차 있다가 저장이 밀리면 곧바로 미저장분을 잃는다(D7·C9 확인).
   아카이브가 처음 붙을 때 offset 파일을 만들면(시작 위치 `earliest`) 그 순간부터 지금처럼 삭제를 막는다. 그 전에 지워진 구간은
   아카이브가 받지 못한다 — 아카이브가 없던 구간이므로 잃는 것이 아니다
3. 최소 보관 시간을 넘겼다(`min_retention`). 기본값은 구현이 정하고
   docs/architecture.md §4.3의 목표(디스크 4~12시간)를 따른다.
4. **(S23, FW-D1)** 모든 **보류 소비자**(§3.4)가 지나갔다(조건 2와 같은 비교). 또는 그 세그먼트가 보류 한도를 넘었다(§3.4).

`.idx`는 `.seg`와 함께 삭제한다.

### 3.2 강제 삭제

총 사용량이 한도를 넘으면 조건 2와 4를 무시하고 **가장 오래된 sealed 세그먼트부터**
삭제한다. **보류도 무시한다**(FW-D1, G2 "Journal이 차도 수신은 계속하고 오래된 것부터 지운다" — 수신 우선).

| 항목 | 규칙 |
|---|---|
| 판단 기준 | performance 모드: tmpfs 사용률 상한 70%(spill 시작), 하한 50%(spill 중지). 디스크(spill 위치)는 설정된 총 바이트 한도 |
| 순서 | ① sealed 세그먼트를 디스크로 spill → ② 그래도 넘으면 오래된 것부터 삭제 |
| 경고 | 삭제한 세그먼트의 offset 범위, 뒤처진 소비자 이름과 lag을 **경고 로그 + 메트릭**으로 남긴다. 뒤처진 보류 소비자가 있으면 §3.4의 "보류 해제 경고"도 남긴다(이유 `forced`) |
| 뒤처진 소비자 | 다음 읽기에서 offset 범위 초과 오류를 받는다. 자동으로 건너뛰지 않는다(운영자가 조정한다). **예외: `forward-*`(FW-D2)와 `realtime`(S5 결정)은 건너뛰고 잃은 구간을 받는다**(§3.5) |
| 쓰기 실패 | spill 위치까지 가득 차면 writer는 쓰기를 **실패**시킨다(조용히 버리지 않는다). ingest는 역압으로 대응한다(docs/architecture.md §4.1) |
| 지우는 순서와 분량 (G2, C9) | 강제 삭제는 언제나 가장 오래된 것부터(접두사) 지운다. 필수 소비자는 offset 순서로 읽으므로 **저장이 끝난 세그먼트가 먼저 지워지고**, 그래도 넘으면 미저장분이 지워진다(G2 "DB에 저장된 것부터, 그래도 차면 가장 오래된 미저장분"). writer는 지운 분량을 지표로 남긴다: 지운 바이트, 그리고 **필수 소비자가 지나가지 않은 채 지운 레코드 수**(미저장 유실의 크기, 경고). 이름은 §5.1 S4 |

### 3.3 재처리

- `.idx`의 `min/max_event_time_us`로 시간 기준 위치를 찾아 소비자 offset을 되돌린다
  (segment-format.md §5.1).
- 되돌릴 수 있는 범위는 **현존하는 세그먼트**까지다. 그보다 과거는 아카이브에서
  다시 넣어야 한다(아카이브 형식은 미결정, §5 S1).

### 3.4 보류 소비자 (S23, FW-D1)

**왜:** 지금은 store가 지나가고 `min_retention`(received 10분)이 지나면 세그먼트를 지울 수 있다. 전송 대상(SIEM 등)이 10분 넘게
끊기면 그 사이 로그를 끝내 못 보낸다(docs/spec/forwarding.md §4.5, FW-K2). FW-D1은 Journal이 전송 소비자를 **한도 안에서만**
기다리게 하고, 디스크가 차면 보류를 무시하게 했다 — 전송 끊김이 수신을 멈추면 안 된다(G2).

| 항목 | 규칙 |
|---|---|
| 보류 소비자 | `consumers/` 안에 offset 파일이 **있는** `forward-*` 소비자. 이름으로 정한다(설정 목록이 따로 없다) — 전송 규칙이 생기면 forwarder가 offset 파일을 만들고, 지우면 forwarder가 지운다(forwarding.md §4.5). 꺼 둔 규칙도 offset 파일이 있으므로 보류한다 |
| 무엇을 막나 | **일반 삭제만**(§3.1 조건 4). spill(performance 모드의 tmpfs → 디스크 이동)은 막지 않는다 — 보류된 세그먼트는 지금 규칙대로 디스크로 옮겨진다 |
| 시간 한도 | `data.journal.hold_max_age`(전역), `data.journal.streams.<stream>.hold_max_age`(스트림별 우선). 기본 **4시간**(FW-D1). 세그먼트가 sealed된 지(꼬리의 `sealed_time_us`) 이만큼 지나면 그 세그먼트의 보류를 무시한다. 왜 4시간: docs/architecture.md §4.3의 디스크 보관 목표 4~12시간의 아래쪽 |
| 크기 한도 | `data.journal.hold_max_bytes`(전역), `data.journal.streams.<stream>.hold_max_bytes`(스트림별 우선). 기본 **보류 세그먼트가 놓이는 위치의 바이트 한도의 50%**(FW-D1 "디스크 여유분 50%"를 forwarding.md §4.5가 이렇게 풀었다): performance 모드는 `data.journal.spill_max_bytes`, durable 모드는 `data.journal.primary_max_bytes`. 그 한도가 0(파일시스템 용량을 본다)이면 그 파일시스템 용량의 50%. 왜 50%: 보류만으로는 강제 삭제 한도에 닿지 못하게 해서, 보류가 수신을 흔들 일을 없앤다 |
| 보류 바이트 | 조건 1~3은 만족하는데 조건 4의 "보류 소비자가 지나갔다"만 못 채워 남은 세그먼트(`.seg`+`.idx`)의 바이트 합. 크기 한도를 넘으면 **가장 오래된 것부터** 보류를 무시하고 한도 아래가 될 때까지 지운다 |
| offset 파일을 못 읽을 때 | 그 보류 소비자는 가장 오래된 위치에 있다고 본다(덜 지우는 쪽). 경고를 남긴다. 한도가 디스크를 지킨다 |
| 강제 삭제 | 보류를 보지 않는다(§3.2). |
| 보류 해제 경고 | 보류 소비자가 아직 지나가지 않은 세그먼트를 지우면(이유: `hold_max_age`, `hold_max_bytes`, `forced`) writer가 **경고 로그 + 메트릭**을 남긴다: 스트림, 소비자 이름, 지운 offset 범위, 그 세그먼트 `.idx`의 `min/max_event_time_us`, 이유. 지우기 **전에** `.idx`를 읽어 남긴다(지우면 시각을 알 수 없다). 메트릭 이름은 §5 S4를 따른다 |
| 다른 소비자에 미치는 영향 | 없다. 보류는 "지울 수 있는 것을 늦게 지우는 것"이라 writer·store 경로를 건드리지 않는다(forwarding.md §4.5 FW-N2) |

### 3.5 잃은 구간: `forward-*`·`realtime`의 자동 건너뛰기 (S23, FW-D2, S5 결정)

**왜:** 보류 한도를 넘어 세그먼트가 지워지면, 지금 규칙(§3.2 "자동으로 건너뛰지 않는다")으로는 forwarder가 offset 범위 초과
오류에서 **영영 멈춘다**. FW-D2는 사람이 손대지 않아도 이어 가게 하고, 무엇을 잃었는지는 시각·건수로 보이게 했다.
`realtime`도 같다(**S5 결정**, lead 2026-12-21, MG-D12·G2 근거): realtime이 멈추면 **모든 실시간 알람이 멈춘다.** 알림은 실시간이어야 하고(MG-D12)
수신이 우선이므로(G2) 강제 삭제 등으로 추월당해도 멈추지 않고 건너뛰며, 건너뛴 구간을 "실시간 알람 누락 구간"으로 알린다.

| 항목 | 규칙 |
|---|---|
| reader 옵션 | `on_out_of_range` = `error`(**기본**, 지금 동작) 또는 `skip`. `skip`은 **`forward-*`와 `realtime`만** 허용하고 두 소비자의 기본값이다. 다른 소비자 이름으로 `skip`을 요청하면 reader가 **열기를 거부**한다(store·archive가 조용히 건너뛰면 저장·보관 유실이 숨는다) |
| 언제 | 다음에 읽을 offset이 현존하는 가장 오래된 `base_offset`보다 작을 때. 열 때(커밋된 offset)와 읽는 도중(읽던 세그먼트가 지워짐) 모두 |
| 동작 | reader는 읽기 위치를 가장 오래된 `base_offset`으로 옮기고, 그 뒤 첫 레코드를 넘기기 **전에** 소비자에게 **잃은 구간 알림**을 한 번 넘긴다(Go·Java에서는 레코드 대신 돌려주는 별도 결과. 모양은 구현이 정한다) |
| 커밋 | reader는 건너뛴 위치를 **스스로 커밋하지 않는다.** 소비자가 잃은 구간을 기록(지표·server 보고)한 **뒤** 커밋한다. realtime은 이 기록을 "실시간 알람 누락 구간" 시스템 알람의 근거로 쓴다(S5 결정). 그 전에 죽으면 다시 열 때 같은 잃은 구간을 다시 받는다(`to_offset`은 그사이 더 지워졌으면 커진다) — 잃은 구간 보고도 최소 1회다. 소비자는 `(stream, generation, from_offset)`으로 중복을 합친다(큰 `to_offset`을 쓴다) |

**잃은 구간 알림의 내용**

| 칸 | 값 | 정확도 |
|---|---|---|
| `stream`, `consumer`, `generation` | 스트림, 소비자 이름, 세대(segment-format.md §8.1) | 정확 |
| `from_offset` | 잃은 첫 offset = 건너뛰기 전 읽기 위치 | 정확 |
| `to_offset` | 다시 읽기 시작한 offset(배타적) = 가장 오래된 `base_offset` | 정확 |
| `record_count` | `to_offset − from_offset` | Journal 레코드 수로는 정확. 그 전송 규칙의 범위 필터·`FLAG_SKIP_FORWARD`로 원래 안 보낼 레코드도 들어 있으므로 **"못 보낸 건수"로는 상한(추정)**이다(realtime도 같다: 룰에 걸리지 않을 레코드가 섞여 있으므로 "평가 못 한 건수"의 상한) — 화면에는 "약 N건"으로 보인다(forwarding.md §2.2) |
| `from_time_us` | 그 소비자 offset 파일의 `last_event_time_us`(마지막으로 처리한 레코드의 발생 시각). 0이면 모른다 | 근사 |
| `to_time_us` | 다시 읽기 시작한 세그먼트 `.idx` 첫 항목의 `min_event_time_us`(`.idx`가 없으면 첫 레코드의 `event_time_us`) | 근사 |
| `detected_time_us` | reader가 잃은 구간을 알아챈 시각 | 정확 |

- 시각은 `event_time_us`(장비 시계) 기준이라 근사다. 지워진 세그먼트별 정확한 시각 범위는 writer의 보류 해제 경고(§3.4)에 있다.
  Journal이 지워진 구간 기록을 따로 파일로 남기지 않는 이유: 정보가 하나 더 지속되는 형식이 늘고, 경고 로그·메트릭과 forwarder의
  잃은 구간 기록(forwarding.md §4.12 `gaps[]`)으로 운영자가 볼 것은 충분하다.
- 잃은 구간 지표·알람(최근 20개, 심각 알람)은 forwarder·server 책임이다(forwarding.md §4.12, FW-D11).
- realtime의 "실시간 알람 누락 구간" 시스템 알람(조건·심각도·문구)은 알람 명세(docs/spec/alerting.md)와 realtime·server 구현 몫이다.
  Journal 계약은 위 알림 내용까지만 정한다.

---

## 4. 버전과 변경 규칙

- 버전: **v0**(3판).
- 같은 메이저 버전에서 **허용**: 선택 소비자 추가, 소비자 기본값 추가,
  경고·메트릭 추가.
- 같은 메이저 버전에서 **금지**: 스트림 이름 변경·삭제, 필수 소비자 목록에서 제거,
  삭제 조건을 느슨하게 바꾸는 변경(유실 위험).
- 스트림 추가는 **추가**이므로 같은 버전에서 가능하지만, 보관·삭제 정책이 함께
  필요하므로 반드시 `spec/` 변경 PR로 처리한다.

### 4.1 변경 기록

| 판 | 날짜 | 작업 | 변경 | 같은 v0 안에서 되는 이유 |
|---|---|---|---|---|
| 1판 | – | F4 | 처음 | – |
| 2판 | 2026-12-21 | S23 | §2.1 읽기 한도 `written`(AL-D19), §3.1 조건 4·§3.4 보류 소비자(FW-D1, G2), §3.5 `forward-*`·`realtime` 자동 건너뛰기와 잃은 구간(FW-D2, S5 결정), §6 구현 영향 | 보류는 삭제 조건을 **조이는** 변경이다. `written`·`skip`은 소비자가 고르는 옵션이고 기본값은 지금 동작(`head`, `error`)이다. 다만 `realtime`·`forward-*`의 기본값이 바뀌므로 §6의 이행 순서를 따른다 |
| 3판 | 2026-12-21 | C9 | §2·§3.1 조건 2: `archive`는 offset 파일이 생긴 뒤부터 필수(아직 없는 아카이브가 일반 삭제를 막던 문제), §3.2 지우는 순서와 분량(G2), §5.1 S4 메트릭 이름 | 필수 소비자 목록은 그대로다. `archive` 예외는 **돌고 있지 않은** 소비자만 뺀다 — 돌기 시작하면(offset 파일) 지금과 같이 막는다. 아카이브가 없으므로 이 변경으로 잃는 보관본은 없다. 다만 "삭제 조건을 느슨하게"의 경계에 있으므로 lead 확인이 필요하다 |

---

## 5. 미결정

| # | 항목 | 결정 시점 |
|---|---|---|
| S1 | `event` 스트림에 `archive`를 필수 소비자로 둘지 | 아카이브 설계 착수 시(단계 2). 자체 분석 로그의 법적 보관 요건을 확인한 뒤 정한다 |
| S2 | `event` 스트림 생산자가 둘(realtime 로컬 append, server→ingest 내부 API)인데 writer는 하나여야 한다. 어느 프로세스가 writer를 소유할지 | 단계 2 realtime·server 착수 시. docs/architecture.md §4.7의 그림은 ingest를 writer로 둔다 |
| S3 | 스트림별 `min_retention` 기본값과 설정 키 | C1 |

### 5.1 결정 (미결정에서 옮김)

| # | 결정 | 근거 |
|---|---|---|
| S4 | 메트릭 이름. 소비자 lag은 C1이 `data.journal.consumer.lag_records`·`lag_seconds`(라벨 `stream`, `consumer`)로 정했다. **S23·G2 몫(C9):** `data.journal.segments.deleted_bytes_total`·`data.journal.segments.force_deleted_bytes_total`(지운 `.seg`+`.idx` 바이트, 라벨 `stream`), `data.journal.records.force_deleted_unconsumed_total`(필수 소비자가 지나가지 않은 채 강제 삭제한 레코드 수, 라벨 `stream`), `data.journal.hold.bytes`·`data.journal.hold.limit_bytes`(보류 바이트와 크기 한도, 라벨 `stream`), `data.journal.hold.released_total`(보류 해제한 세그먼트 수, 라벨 `stream`, `consumer`, `reason` = `hold_max_age`·`hold_max_bytes`·`forced`). 지표 등록부(spec/openapi/README.md §3.2)는 별도 spec 변경으로 옮긴다 | C1, C9 |
| S5 | `realtime`이 강제 삭제 등으로 추월당하면(범위 초과) **멈추지 않고 자동으로 건너뛴다.** `forward-*`와 같은 잃은 구간 알림(offset 범위·상한 건수·근사 시각, §3.5)을 받고, 기록한 뒤 offset을 커밋하며, 그것을 "실시간 알람 누락 구간" 시스템 알람의 근거로 쓴다 | lead 2026-12-21, MG-D12·G2 근거. 알림은 실시간이어야 하고(MG-D12) 수신이 우선이다(G2). realtime이 멈추면 모든 실시간 알람이 멈춘다 |

---

## 6. Go·Java 구현 영향과 호환성 (S23)

### 6.1 구현 흐름(C)이 할 일

| 구성 | Go (`journal/go`) | Java (`journal/java`) |
|---|---|---|
| writer: `written` 공개(segment-format.md §8.2) | 블록 `WriteAt` 뒤 공개, fsync와 독립, 열 때 `head`로 덮어쓰기 | Java writer(ingest-java)도 같다. 넣기 전에는 `written`이 없으므로 realtime은 `head`로 물러선다(안전, 다만 durable 모드 5초 미보장) |
| reader: `read_limit` | `head`·`written` 중 큰 위치, `head`~`written` 사이 블록 검사 실패는 "아직 안 보임" | **필요** — realtime이 Java다(docs/spec/alerting.md §4.1) |
| writer: 보류(§3.4) | 일반 삭제에 조건 4, 보류 바이트 계산, 보류 해제 경고, 설정 키 4개 | Java writer에 보관(retention)이 있으므로 같이 넣는다 |
| reader: `on_out_of_range = skip`(§3.5) | **필요** — forwarder가 Go다(forwarding.md §5 T3) | **필요** — realtime이 Java다(S5 결정) |
| 이름 검사 | `written`은 `realtime`만, `skip`은 `forward-*`·`realtime`만 — 어기면 열기 거부 | 같다 |
| `journal-cli` | 권고: `written` 위치(와 `head`와의 차이), 보류 소비자·보류 바이트·한도 사용률을 보여 준다 | – |
| 측정 | C8에 "수신 → `written` 공개 지연"과 "fsync가 멈춘 동안 `written`이 계속 움직이는지"를 더한다(docs/spec/alerting.md §5.2 #2) | – |

### 6.2 호환성

| 경우 | 결과 |
|---|---|
| 기존 세그먼트·`.idx`·`head`·`generation`·소비자 offset 파일 | 바이트와 `format_version`이 그대로다. 변환하지 않는다 |
| 새 writer + 옛 reader | 옛 reader는 `written`을 모르므로 `head`까지 읽는다(지금 동작) |
| 옛 writer + 새 reader | `written`이 없으므로 `written`을 고른 소비자도 `head`로 물러선다 |
| 이미 있는 `forward-*.offset` 파일 | 새 writer로 올리는 순간 보류가 시작된다. 오래 방치된 파일이면 한도(4시간·50%)까지 디스크를 더 쓴다 — 한도가 묶는다. 지운 규칙의 남은 파일 정리는 server 몫이다(forwarding.md §4.5) |
| 기존 `realtime.offset` | 그대로 쓴다. `written`으로 바꿔도 offset 의미(다음에 읽을 offset)는 같다 |
| 옛 reader로 도는 `forward-*`·`realtime` | `skip`을 모르므로 지금처럼 범위 초과에서 멈춘다. forwarder·realtime은 새 reader로만 출시한다 |
| 이행 순서 | writer(`written`·보류)를 먼저, 그 뒤 reader(`read_limit`·`skip`)와 realtime·forwarder. 순서가 뒤바뀌어도 위 표대로 안전하다(물러서거나 지금 동작) |
