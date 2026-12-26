# 로그 전송 명세 (forwarding)

| 항목 | 값 |
|---|---|
| 상태 | **확정 v1** (2026-12-21) — 사용자 승인: 미결정 FW-Q1~Q13 모두 추천안대로(FW-D1~D13). 구현해도 된다. S28(2026-12-21): syslog 심각도 대응표 FW-D14(**lead 결정**), 권한·감사 문구를 [access.md](access.md) 확정 v1에 맞춤 |
| 판 | v1.1 (2026-12-26, FX6 결정 FW-D15·D16 — 아래 §6) |
| 접두어 | `FW` (기능 `FW-R*`, 비기능 `FW-N*`, 미결정 `FW-Q*` → 결정되면 `FW-D*`). mvp-goals의 `FW-G*`·`FW-K*`(목표·기준)와 번호가 겹치지 않게 R·N·Q·D만 쓴다 |
| 작업 | [S22](../plan/tasks/S22.md) (이슈 #275) |
| 기준 | [mvp-goals.md](mvp-goals.md) v2 §3.12 `MG-FW`(FW-G1·G2·K1·K2 ●, G3 ○, G4 –), MG-D7·MG-D10, [mvp-gap/a-datapath.md](mvp-gap/a-datapath.md) §3 |
| 관련 문서 | [architecture.md](../architecture.md) §3.4·§4.3·§4.6·§4.7·§6.8·§9, [ingest-config.md](ingest-config.md) §4.5~4.7(설정 저장·전달), [ui/navigation.md](../ui/navigation.md), [alerting.md](alerting.md) |
| 관련 계약 | [spec/journal/streams.md](../../spec/journal/streams.md)(소비자·삭제), [record.proto](../../spec/journal/record.proto)(레코드·플래그), [spec/ir/](../../spec/ir/README.md)(필터) |
| 틀 | [README.md](README.md) §2 |

용어 (처음 한 번 풀어 둔다)

| 용어 | 뜻 |
|---|---|
| **전송 규칙**(forwarding rule) | "무엇을 어디로 어떤 모양으로 보낼지" 한 묶음. 사용자가 만드는 단위다. 규칙 하나 = 대상 하나 |
| **대상**(destination) | 로그를 받는 외부 시스템의 주소(호스트:포트)와 프로토콜(UDP·TCP·TLS). 보통 SIEM |
| **범위**(scope) | 보낼 로그를 고르는 조건. 전체 / 장비 / 장비 유형 / 로그 유형 / 검색 조건 |
| **형식**(format) | 보낼 때의 모양. 원본 그대로 / 정규화 JSON / syslog 감싸기 |
| **forwarder** | 전송만 하는 별도 프로세스(Go). Journal을 읽어 대상으로 보낸다 |
| **Journal** | ingest가 받은 로그를 먼저 적어 두는 로컬 기록. 저장·실시간·전송이 각자 자기 속도로 읽는다(architecture.md §4.3) |
| **소비자**(consumer) / **offset** | Journal을 읽는 쪽 하나와, 그 소비자가 "여기까지 읽었다"고 적어 둔 위치 |
| **적체**(lag) | Journal에 쌓였지만 아직 보내지 못한 양(건수·초) |
| **보류**(hold) | 아직 못 보낸 구간을 Journal이 **한도 안에서** 지우지 않고 남겨 두는 것(이 문서 §4.5) |
| **잃은 구간**(gap) | 보류 한도를 넘어 Journal에서 지워져 그 대상으로 끝내 못 보낸 구간 |

---

## 1. 목적과 범위

> 쉬운 요약: 받은 로그를 외부 SIEM 등으로 **쉽게** 보내고, 보내는 일이 **수신·저장을 절대 느리게 하거나 잃게 하지 않도록** 구조와 규칙을 정한다.
> MVP는 "대상·범위·형식 세 가지 고르기 + 테스트 전송 + 끊겨도 이어 보내기"까지다. 필드 편집·CEF·Kafka 같은 것은 다음으로 넘긴다.

| 다룬다 (MVP) | 넘긴다 |
|---|---|
| 수신 로그(`received` 스트림) 전송 | clips 자체 이벤트(알람·감사, `event` 스트림) 전송 — FW-G3 ○. 규칙 모델에 스트림 칸만 미리 둔다 |
| 출력: UDP·TCP·TLS(syslog 전송 규약) | HTTP(S)·Webhook·Kafka·S3·Splunk HEC·Elasticsearch 출력 (architecture.md §4.6 ④) |
| 형식: 원본 그대로 · 정규화 JSON(OCSF 이름) · syslog 감싸기(RFC 5424/3164) | CEF·LEEF·CSV·사용자 정의 JSON, 필드 선택·이름 바꾸기·마스킹 — FW-G4 – (architecture.md §4.6 ②③) |
| 범위: 전체 / 장비 / 장비 유형 / 로그 유형 / 검색 조건(IR) | 정규식·와일드카드 조건(FW-Q8) |
| 끊김 → Journal 보류 한도 안에서 이어 보내기, 잃은 구간 표시 | 대상별 별도 디스크 큐(architecture.md §4.6 "대상별 spill") — FW-Q1에서 뺐다 |
| 전송 상태 지표·기본 알람 정의 | 알람 발송 경로 자체(alerting.md가 정한다) |
| 설정 저장·전달, API 경로 목록 | API 본문(`spec/openapi/` 별도 PR), 화면 배치·문구(`docs/ui/` 별도 문서) |
| | 연동 REST API(EDR/XDR/SOAR가 당겨 가는 것) — MG-D7에서 MVP 밖 |

---

## 2. 사용자 시나리오

> 쉬운 요약: 보안 담당자가 화면 하나에서 2분 안에 "방화벽 로그만 SIEM으로"를 만들고, 테스트 전송으로 확인하고, SIEM이 잠시 죽었다 살아나도 빠진 로그 없이 이어 받는 모습이다.

### 2.1 SIEM으로 방화벽 로그만 보내기 (FW-G2, FW-K1)

| 단계 | 사람이 하는 일 | 시스템이 하는 일 |
|---|---|---|
| 1 | System › Forwarding → **새 전송** | 한 화면에 세 칸(대상·무엇을·형식)이 나온다. 기본값이 이미 채워져 있다: TCP, 포트 514, 전체, 원본 그대로 |
| 2 | ① 대상: SIEM 주소 `10.0.5.20` 입력. 포트·프로토콜은 그대로 | 주소 모양을 바로 검사한다(빈칸·잘못된 포트) |
| 3 | ② 무엇을: "장비 유형" → `NGFW` 선택 | 오른쪽에 **최근 1분 일치 건수와 예상 전송량**(예: "약 3,200 EPS")이 나온다 |
| 4 | ③ 형식: 원본 그대로(기본) | 아래 **미리 보기**에 실제로 나갈 세 줄이 나온다 |
| 5 | **테스트 전송** | forwarder가 그 대상에 연결해 미리 보기 줄을 테스트 표시와 함께 보낸다. "연결 성공, 3건 보냄 (12 ms)" 또는 "연결 거부 — 대상의 514/TCP가 열려 있는지 확인하세요" |
| 6 | **저장** | 규칙이 켜지고 **지금부터의 로그**를 보내기 시작한다. 목록에 상태 "전송 중", 전송률·지연이 보인다 |

입력이 필요한 칸은 주소 하나, 고르는 칸 하나다. 2분 기준(FW-K1)은 이 경로로 잰다.

### 2.2 대상이 끊겼다 돌아오기 (FW-K2)

| 시각 | 일 | 화면·알람 |
|---|---|---|
| 10:00 | SIEM이 재부팅으로 내려간다 | forwarder가 재연결을 시도한다(늘어나는 간격). 상태 "다시 연결 중", 적체가 늘어난다 |
| 10:01 | 실패가 60초 이어진다 | 기본 알람 **"전송 대상 끊김: SIEM-방화벽"**(FW-Q11) |
| 10:00~10:25 | 수신·저장은 **그대로**. 보내지 못한 구간은 Journal이 **보류 한도**(기본 4시간, FW-Q1) 안에서 지우지 않고 남긴다 | 상태 화면에 "적체 25분 · 보류 한도의 10%" |
| 10:25 | SIEM이 살아난다 | forwarder가 **마지막으로 확인한 위치부터** 이어 보낸다. 따라잡기 속도는 상한(FW-R9) 안에서. "따라잡는 중 — 약 6분 남음" |
| 10:31 | 적체가 0이 된다 | 상태 "전송 중". 알람이 해소된다 |
| (만약 5시간 끊겼다면) | 보류 한도를 넘은 앞부분이 Journal에서 지워진다 | forwarder가 남은 가장 오래된 곳으로 건너뛰고 **잃은 구간**(시각 범위·추정 건수)을 기록한다. 심각 알람 + 규칙 상세에 "10:00~10:58 약 1,140만 건 못 보냄 — 필요하면 검색에서 내보내기" |

### 2.3 테스트 전송이 실패할 때 (P3 "화면이 다음 행동을 알려 준다")

| 실패 | 화면 문구 (예) |
|---|---|
| 이름 풀이 실패 | "`siem.local`을 찾을 수 없습니다. IP로 넣거나 DNS 설정을 확인하세요" |
| 연결 거부 / 시간 초과 | "10.0.5.20:514(TCP)에 연결할 수 없습니다. 대상이 이 포트에서 받는지, 방화벽이 막는지 확인하세요" |
| TLS 인증서 검증 실패 | "대상 인증서를 믿을 수 없습니다(발급자 모름). 대상의 CA 인증서를 올리세요" + 인증서 요약(주체·만료) |
| UDP | "보냈습니다. **UDP는 도착을 확인할 수 없습니다** — 대상에서 받았는지 확인하세요. 확인이 필요하면 TCP를 쓰세요" |

---

## 3. 요구사항 (SRS)

> 쉬운 요약: 기능 요구사항은 "세 가지 고르기, 테스트, 이어 보내기, 상태 보이기"이고, 비기능 요구사항의 핵심은 **전송이 수신·저장 성능과 유실 0을 건드리지 않는 것**이다.

### 3.1 기능 요구사항

| 번호 | 요구사항 | 근거 |
|---|---|---|
| FW-R1 | 전송 규칙은 **대상·범위·형식** 세 가지로 정의한다. 그 밖의 값(재연결 간격, 따라잡기 속도, 메시지 크기 상한 등)은 기본값이 있고 "고급"에 접어 둔다 | FW-G2 |
| FW-R2 | 대상은 호스트(IP 또는 이름)·포트·프로토콜(UDP·TCP·TLS)이다. TLS는 CA 인증서 올리기, 선택으로 클라이언트 인증서(mTLS)를 받는다 | FW-G2 |
| FW-R3 | 범위는 전체 / 장비(여러 대) / 장비 유형 / 로그 유형 / 검색 조건 중 하나 이상을 AND로 조합한다. 내부 표현은 IR 필터 하나다(§4.6) | FW-G2 |
| FW-R4 | 형식은 원본 그대로 / 정규화 JSON / syslog 감싸기 중 하나다(§4.7) | FW-G2 |
| FW-R5 | **미리 보기:** 저장 전에 실제로 나갈 메시지 최대 3건, 최근 1분 일치 건수, 예상 전송량(EPS·바이트/초)을 보여 준다 | FW-G2 |
| FW-R6 | **테스트 전송:** 저장 전 초안 그대로 대상에 연결해 미리 보기 메시지를 보내고, 결과(성공·실패 이유·걸린 시간)를 사람 말로 보여 준다 | FW-G2, P3 |
| FW-R7 | 새 규칙은 **저장한 순간 이후의 로그**부터 보낸다(시작 위치 `latest`) | streams.md §2 |
| FW-R8 | 대상이 끊기면 재연결을 계속 시도하고, 돌아오면 **마지막으로 확인한 위치부터** 이어 보낸다. 보류 한도 안에서는 빠짐이 없다 | FW-K2 |
| FW-R9 | 따라잡기는 규칙별 속도 상한(기본: 평소 전송률의 3배, 최소 1만 EPS — 추정값, 측정 뒤 정함) 안에서 한다 | FW-G1 |
| FW-R10 | 보류 한도를 넘어 못 보낸 구간은 **잃은 구간**으로 기록하고(시각 범위·offset 범위·추정 건수) 규칙 상세와 알람에 보인다. 자동으로 남은 가장 오래된 곳에서 이어 간다 | FW-K2, mvp-gap ③ |
| FW-R11 | 규칙별 지표: 상태, 전송률(EPS·바이트/초), 지연(초), 적체(건·초), 보류 한도 사용률, 실패 수·마지막 오류, 버린 수(크기 초과 등), 잃은 구간. System › Forwarding 목록과 Monitor › System 요약에 보인다 | FW-K2, SY-G1 |
| FW-R12 | 기본 알람: 대상 끊김, 보류 한도 경고, 잃은 구간 발생(조건은 FW-Q11). 사용자가 끄지 않는 한 켜져 있다 | FW-K2, AL-G1 |
| FW-R13 | 규칙 켜기·끄기(일시 정지)·수정·삭제. 일시 정지 중에도 보류 한도 안에서 위치를 지켜 다시 켜면 이어 보낸다 | FW-K2 |
| FW-R14 | 규칙 수정: 범위·형식은 다음 배치부터 적용하고 위치를 지킨다. 대상 변경도 위치를 지킨다(끊김 없이 새 대상으로 이어 감) | FW-R8 |
| FW-R15 | 규칙 생성·수정·삭제·테스트 전송은 감사 기록에 남긴다. **일반 관리자 이상**(`change`)만 할 수 있다 — 조회는 세 계정 종류 모두(access.md AC-D2, S28) | §4.11 |
| FW-R16 | 레코드의 `FLAG_SKIP_FORWARD`가 서 있으면 보내지 않는다(위치는 진행) | record.proto |
| FW-R17 | 규칙에 원본 스트림 칸(`received` / `event`)을 둔다. MVP 화면은 `received`만 보여 준다 | FW-G3 ○ 대비 |

### 3.2 비기능 요구사항

| 번호 | 요구사항 | 잴 방법 |
|---|---|---|
| FW-N1 | **수신·저장 무영향:** 규칙 상한 수가 켜져 있고 대상이 느리거나 죽어 있어도 S 프로파일 2만 eps에서 ST-K1(24시간 밀림 없음)·ST-K2(검색 가능 p95 10초)가 그대로다 | 측정 패키지 항목(§5 T9): 대상 정지·지연 중 수신·저장 지표 비교 |
| FW-N2 | **유실 0 무영향:** 전송은 Journal 쓰기를 막지 않는다. 보류는 일반 삭제만 늦추고 **강제 삭제·쓰기를 절대 막지 않는다**(G2 "Journal이 차도 수신 계속"과 같은 방향) | 디스크 한도 근처에서 대상 정지 시험 |
| FW-N3 | **규칙 상한:** 어플라이언스 S에 켜진 규칙 **8개**(FW-Q4, 측정 뒤 조정). 상한을 넘기면 저장 단계에서 거절하고 이유를 보여 준다 | 8개 × 2만 eps 측정 |
| FW-N4 | **자원 상한:** forwarder는 cgroup 가중치 "전송"(수신 > 저장 > 실시간 > **전송** > 검색) + CPU 상한(S: 0.5 core 추정) + 메모리 상한(S: 700 MiB, architecture.md §9.2) 안에서 돈다. 상한에 걸리면 **전송이 느려질 뿐** 다른 프로세스는 영향이 없다 | cgroup 설정 확인 + T9 |
| FW-N5 | **대상 장애 격리:** 한 규칙(대상)이 멈춰도 다른 규칙의 전송률·지연이 변하지 않는다 | 대상 2개 중 하나 정지 시험 |
| FW-N6 | **지연:** 대상이 정상일 때 수신 → 대상 송신 p95 **5초 이내**(추정 목표, 실시간 알림 5초 MG-D12와 맞춤) | `lag_seconds` p95 |
| FW-N7 | **데이터 경로 성능 규칙**(AGENTS.md §5.6): 레코드마다 객체·문자열을 만들지 않는다. 배치 단위로 읽고, 형식은 미리 잡은 버퍼에 이어 쓴다. "원본 그대로"·"syslog 감싸기"는 본문 칸을 해석하지 않는다(헤더 + `raw`만) | 벤치마크(할당 수/레코드) |
| FW-N8 | **적대적 입력:** 원본에 든 줄바꿈·제어 문자·긴 줄이 메시지 경계를 깨지 않는다(§4.8). 메시지 크기 상한을 넘으면 자르고 센다 | 골든 테스트 |
| FW-N9 | **비밀정보:** TLS 개인 키는 응답·로그·지표·감사 본문에 나오지 않는다(쓰기 전용). 저장은 암호화(FW-Q9) | 코드 리뷰 + 테스트 |
| FW-N10 | **재시작:** forwarder가 죽었다 살아나도(systemd 재시작) 마지막 확인 위치부터 이어 간다. 중복은 허용, 빠짐은 없다(보류 한도 안) | kill -9 시험 |

---

## 4. 설계 (SDS)

### 4.1 개념 모델과 구조

> 쉬운 요약: 규칙 하나가 Journal의 소비자 하나(`forward-<규칙 번호>`)다. forwarder 프로세스 하나가 켜진 규칙마다 독립된 읽기 줄을 돌린다. ingest와 저장은 forwarder를 전혀 기다리지 않는다.

```
장비 ─▶ ingest ─▶ Journal(received) ─┬─▶ store (필수 소비자, ingest 안)        ─▶ ClickHouse
                                      ├─▶ realtime (선택)
                                      └─▶ forwarder (별도 프로세스, Go)
                                            ├─ forward-12 : 읽기 → 범위 → 형식 → TCP  ─▶ SIEM-A
                                            └─ forward-13 : 읽기 → 범위 → 형식 → TLS  ─▶ SIEM-B
server(PostgreSQL: 규칙) ─(스냅샷 가져가기)─▶ forwarder ─(지표)─▶ server ─▶ 화면·알람
```

| 결정 | 내용 | 이유 |
|---|---|---|
| 프로세스 | `clips-forwarder` 별도 프로세스, **Go**, `services/forwarder/go/` | FW-G1(별도 프로세스). 작업 문서 S22가 Go로 둔다. Journal reader(`journal/go`)를 그대로 쓴다. 자원 상한을 프로세스 단위(cgroup)로 걸 수 있다 |
| 소비자 이름 | `forward-<ruleId>`. `ruleId`는 server가 매기는 **다시 쓰지 않는 정수** | 소비자 문자 규칙 `[a-z0-9][a-z0-9_-]{0,63}`(streams.md §2). 이름을 쓰면 이름 변경 때 offset을 잃고, 번호를 다시 쓰면 지운 규칙의 옛 offset이 새 규칙에 붙는다 |
| 규칙 = 대상 하나 | 한 규칙은 대상 하나로만 보낸다. 같은 대상에 다른 범위를 보내려면 규칙을 하나 더 만든다 | 대상별 offset·장애 격리(architecture.md §4.6)가 규칙 단위와 같아진다. 화면·지표가 단순하다 |
| 읽기 줄 | 켜진 규칙마다 고루틴 하나 + `StreamReader` 하나. 규칙끼리 버퍼·연결을 공유하지 않는다 | FW-N5. 공유 읽기(한 번 읽어 여러 대상에 나눔)는 CPU를 아끼지만 느린 대상 하나가 나머지를 잡는다 — 규칙 상한(FW-N3)으로 비용을 묶고 독립 읽기를 택한다 |
| 같은 호스트 | forwarder는 Journal 디렉터리(tmpfs `/dev/shm`·spill 디스크)를 **읽기**와 `consumers/forward-*.offset` **쓰기**만 한다 | Journal은 파일 공유 버스다(architecture.md §3.4). writer는 ingest 하나(doc.go: writer 프로세스는 하나) |
| 실행 계정 | 별도 계정 + Journal 디렉터리 읽기 권한 + `consumers/` 쓰기 권한(그룹) | 최소 권한. 세그먼트를 지우거나 고칠 수 없게 |

### 4.2 규칙 데이터 모델

> 쉬운 요약: 규칙은 PostgreSQL 한 행이다. 사용자가 고르는 세 칸과 접힌 "고급" 칸, 그리고 상태 칸이 있다.

| 칸 | 타입 | 기본값 | 뜻 |
|---|---|---|---|
| `rule_id` | bigint, 다시 쓰지 않음 | (발급) | 소비자 이름의 번호 |
| `tenant_id` | int | 0 | ADR-0002. forwarder는 레코드 `tenant_id`가 같은 것만 보낸다(SaaS 대비, 온프레미스는 0) |
| `name` | 문자열 ≤ 64 | "<대상 호스트> 전송" | 화면 이름 |
| `enabled` | bool | true | 끄면 읽기를 멈추고 위치를 지킨다(FW-R13) |
| `stream` | `received`·`event` | `received` | FW-R17 |
| **대상** `dest.host`·`dest.port`·`dest.protocol` | 문자열·정수·`udp`/`tcp`/`tls` | –·514·`tcp` | FW-R2. TLS 기본 포트 6514 |
| `dest.tls.ca_pem` · `dest.tls.client_cert_pem` · `dest.tls.client_key_ref` · `dest.tls.server_name` | – | 없음 | 키는 참조만(FW-N9, FW-Q9) |
| **범위** `scope` | IR 필터(JSON AST) 또는 비어 있음(=전체) | 전체 | FW-R3, §4.6 |
| **형식** `format.kind` | `raw`·`json`·`syslog` | `raw` | FW-R4, §4.7 |
| `format.syslog.rfc` · `facility` | `5424`/`3164` · 0~23 | `5424` · 16(local0) | syslog 감싸기만 |
| `format.json.include_raw` | bool | false | 정규화 JSON에 `raw_data` 포함 |
| 고급 `framing` | `lf`·`octet` | TCP `lf`, TLS `octet` | RFC 6587 줄바꿈 구분 / 길이 접두(RFC 5425) |
| 고급 `max_message_bytes` | 정수 | UDP 8,192 · TCP/TLS 65,536 | 넘으면 잘라 보내고 센다(FW-N8) |
| 고급 `catchup_max_eps` | 정수 | 0(=자동, FW-R9) | 따라잡기 상한 |
| `created_at/by`, `updated_at/by` | – | – | 감사 연결 |

- PostgreSQL 스키마: `data`(데이터 플랫폼 계층, ADR-0005·ADR-0010). 서버 모듈은 `services/server/data-forwarding`(새, `dev.clipsplatform.data.forwarding`) — **추정**: 모듈 이름은 server 흐름이 정한다.
- 이름에 `clips`를 쓰지 않는다(ADR-0008). 설정 키 접두는 `data.forwarding.*`.

### 4.3 시작 위치 · 순서 · 중복 (전달 보장)

> 쉬운 요약: 새 규칙은 "지금부터" 보낸다. 순서는 받은 순서 그대로다. TCP·TLS는 **빠짐 없이 최소 한 번**(재연결 때 조금 겹칠 수 있음), UDP는 **보내기만 하고 도착은 보장하지 않는다.**

| 항목 | 규칙 |
|---|---|
| 시작 위치 | offset 파일이 없는 새 규칙은 `latest`(streams.md §2 기본값, `journal/go/reader.go` `defaultStartFor`). MVP에 "과거부터 보내기" 선택은 없다(FW-Q6) |
| 순서 | 규칙 하나 = 연결 하나 = Journal offset 순서(받은 순서). 대상이 같은 연결에서 받은 순서를 지키면 수신 순서와 같다. 장비 발생 시각 순서가 아니다 |
| 위치 확정(commit) | 배치를 **소켓에 다 쓰고**, 그 뒤 연결이 건강한 채로 다음 확정 시점(1초)을 지나면 그 배치 끝을 offset으로 확정한다. 확정은 임시 파일 + rename(Journal 규칙) |
| 재연결 | 연결이 끊기면 버퍼를 버리고 **마지막 확정 위치로 되돌려**(`Seek`) 다시 보낸다 |
| TCP·TLS 보장 | **최소 1회(at-least-once).** syslog 전송 규약에는 응용 수준 확인 응답이 없어, 끊기기 직전 커널 송신 버퍼에 있던 것이 대상에 갔는지 모른다 → 되돌려 다시 보내므로 **중복은 생길 수 있고 빠짐은 없다**(보류 한도 안) |
| UDP 보장 | **최선 노력(best effort).** 보낸 뒤 바로 확정한다. 대상이 죽어도 송신은 "성공"하므로 끊김을 알 수 없다(ICMP 도달 불가를 받으면 오류로 세지만 믿을 수 없다 — 추정). 화면에 이 한계를 적고 TCP를 기본으로 둔다 |
| 중복 식별 | 정규화 JSON에는 `metadata.uid`로 `<stream>:<offset>`을, syslog 5424에는 구조화 데이터 `[fwd@0 off="…"]`를 넣어 받는 쪽이 중복을 걸러낼 수 있게 한다. 원본 그대로는 원문을 바꾸지 않으므로 넣지 않는다 |
| 펼침 레코드 | 한 줄이 여러 레코드로 펼쳐진 경우(`expand_count`>1, record.proto) "원본 그대로"·"syslog 감싸기"는 머리(`expand_seq`=0)만 보낸다 — 원문을 한 번만 보낸다. 정규화 JSON은 펼친 행마다 보낸다 |

### 4.4 프로토콜

> 쉬운 요약: syslog로 받는 SIEM이면 다 받을 수 있게 표준 규약(RFC 5426·6587·5425)을 따른다. TLS는 인증서 검증을 끄지 않는다.

| 프로토콜 | 규약 | 세부 |
|---|---|---|
| UDP | RFC 5426: 데이터그램 하나 = 메시지 하나 | `max_message_bytes`(기본 8,192) 넘으면 자른다. 송신 속도는 규칙 상한으로 묶어 대상·네트워크를 넘치게 하지 않는다 |
| TCP | RFC 6587. 구분 기본 **줄바꿈(LF)**, 선택 길이 접두 | 연결 하나, 쓰기 시간 제한 10초, keepalive. 쓰기 시간 초과 = 끊김으로 본다(느린 대상이 forwarder를 무한정 잡지 않게) |
| TLS | RFC 5425(길이 접두), TLS 1.2 이상 | 서버 인증서 검증 **늘 켬**: 올린 CA 또는 시스템 CA, `server_name` 확인. 선택 mTLS. 검증 끄기는 없다(FW-Q9) |
| 재연결 | 1초 → 2 → 4 … 최대 30초 + 무작위 흔들기 | 대상이 돌아왔을 때 몇 초 안에 이어 간다. 여러 규칙이 한꺼번에 몰리지 않게 |
| 이름 풀이 | 연결할 때마다 다시 푼다(캐시는 OS) | 대상 IP가 바뀌어도 따라간다 |

### 4.5 끊김 대비: Journal 보류 (FW-K2의 핵심)

> 쉬운 요약: 지금 Journal은 저장이 지나간 구간을 **약 10분 뒤** 지울 수 있다. 전송 대상이 10분 넘게 죽으면 그 사이 로그를 못 보낸다.
> 그래서 Journal이 전송 소비자를 **한도 안에서만** 기다리게 한다(보류). 한도를 넘으면 지우고 "잃은 구간"을 알린다. 어떤 경우에도 **수신은 멈추지 않는다.**

**지금 사실** (코드·명세에서 확인)

| 사실 | 근거 |
|---|---|
| `forward-*`는 **선택 소비자**다. 일반 삭제 조건에 들어가지 않는다 | streams.md §2, `journal/go/config.go` `RequiredConsumersFor` |
| 일반 삭제 = sealed + 필수 소비자(store·archive)가 지나감 + `min_retention`(received **10분**) | streams.md §3.1, `journal/go/config.go` `MinRetentionFor` |
| 그러므로 store가 제때 따라가면 **전송 대상이 견딜 수 있는 끊김은 약 10분**이다(archive 미구현이라 지금은 늘 강제 삭제로만 지워진다는 점검 추정은 mvp-gap A ST-K5 참고) | 위 두 줄에서 따름 |
| 뒤처진 소비자는 offset 범위 초과 오류를 받고 **자동으로 건너뛰지 않는다** | streams.md §3.2, `journal/go/reader.go` `ErrOffsetOutOfRange` |
| Journal이 차도 수신은 계속하고 오래된 것부터 지운다(결정) | mvp-gap README §4 G2 |

**설계: 보류 소비자(hold consumer)** — `spec/journal/streams.md` 변경이 필요하다(§5 T1, 계약 우선).

| 항목 | 규칙 |
|---|---|
| 대상 | 이름이 `forward-`로 시작하는 소비자(offset 파일이 있는 것) |
| 일반 삭제 조건에 추가 | 세그먼트는 기존 조건 1~3에 더해 **모든 보류 소비자가 지나갔거나**, 아래 한도 중 하나를 넘었을 때 지운다 |
| 시간 한도 `data.journal.streams.received.hold_max_age` | 기본 **4시간**(FW-Q1). 세그먼트가 sealed된 지 이만큼 지나면 보류를 무시한다. architecture.md §4.3의 디스크 보관 목표 4~12시간의 아래쪽 |
| 크기 한도 `…hold_max_bytes` | 기본 **spill 한도의 50%**(FW-Q1). 보류 때문에 남긴 바이트가 이를 넘으면 오래된 것부터 보류를 무시한다 |
| 강제 삭제와의 관계 | **강제 삭제는 보류를 보지 않는다**(지금처럼 필수 소비자도 무시). 보류는 디스크를 다 채우지 못한다 — 크기 한도가 spill 한도보다 작기 때문이다 |
| tmpfs(성능 모드) | 보류된 sealed 세그먼트는 기존 규칙대로 디스크로 spill된다. 뒤처진 전송이 spill된 세그먼트를 읽으면 RAID 5에서 Journal 쓰기와 디스크를 다툴 수 있다 → 측정 항목(mvp-gap A FW-G1 ①) |
| 잃은 구간 | forwarder가 `ErrOffsetOutOfRange`를 받으면 **`forward-*`에 한해** 남은 가장 오래된 위치로 건너뛰고, 건너뛴 offset 범위·시각 범위(`.idx`의 시간)·건수(offset 차)를 잃은 구간으로 기록해 지표·알람으로 낸다. streams.md §3.2 "자동으로 건너뛰지 않는다"에 `forward-*` 예외를 둔다(FW-Q2) |
| 지운 규칙 | 규칙을 지우면 forwarder가 offset 파일을 지운다 → 보류가 바로 풀린다. 남은 offset 파일(forwarder가 죽은 뒤 지운 규칙 등)은 server가 스냅샷과 비교해 정리 대상으로 알린다 |
| 꺼 둔 규칙 | offset 파일을 지키므로 **보류도 한다**(다시 켜면 이어 보냄). 한도는 같다 |

**보류가 수신·저장을 흔들지 않는 이유:** 보류는 "지울 수 있는 것을 늦게 지우는 것"뿐이고 writer 경로·store 경로를 건드리지 않는다. 디스크 비용은 크기 한도로 묶이고, 넘치면 강제 삭제가 이긴다(FW-N2).

### 4.6 범위 필터를 IR로

> 쉬운 요약: "무엇을 보낼지"는 검색에서 쓰는 조건 형식(IR)을 그대로 쓴다. 그래서 검색 화면의 조건을 그대로 전송 규칙으로 만들 수 있다. 장비·유형 조건은 레코드 머리만 보고 빨리 거른다.

| 화면 선택 | IR 표현 (spec/ir filter.schema.json) | 평가 위치 |
|---|---|---|
| 전체 | 범위 없음 | – |
| 장비 | `device_id in [...]` | 레코드 헤더 |
| 장비 유형 | `device_type in [...]` | 레코드 헤더 |
| 로그 유형 | `module_id in [...]` | 레코드 헤더 |
| 검색 조건 | 검색과 같은 필터 AST(필드 조건, and/or/not) | 본문 칸(필요할 때만 해석) |

| 규칙 | 내용 |
|---|---|
| 평가 순서 | 헤더 조건을 먼저 보고, 통과한 레코드만 본문 칸을 푼다(architecture.md §4.6 ① "헤더 조건을 먼저") |
| Go 평가기 | 지금 IR 평가기는 Java 기준 구현(`services/server/data-query/.../ir`)뿐이다. forwarder용 **Go 평가기를 새로 만든다**. MVP 지원 연산은 FW-Q8 범위로 줄이고, 지원하지 않는 조건은 **저장할 때 서버가 거절**하고 이유를 보여 준다 |
| 같은 답 보장 | `spec/ir/examples`와 IR 의미 규칙(대소문자·비교 키, spec/ir/README.md §3)으로 Java 기준 구현과 대조 테스트를 둔다 — 검색에서 본 결과와 전송된 것이 어긋나지 않게 |
| 미등록 장비·파싱 실패 | "전체"에는 포함한다. 장비·유형 조건이 있으면 `device_id=0`·`FLAG_PARSE_FAILED` 레코드는 조건에 맞지 않아 빠진다(FW-Q10) |
| 장비 중립 | 평가기에 장비 종류 분기가 없다(ADR-0009). 장비 유형은 값으로만 비교한다 |
| 상한 | 조건 노드 ≤ 64, `in` 값 ≤ 1,000(추정값). 넘으면 저장 거절 |

### 4.7 형식

> 쉬운 요약: "원본 그대로"는 장비가 보낸 줄을 바꾸지 않는다(SIEM이 이미 그 장비를 해석할 줄 알 때). "정규화 JSON"은 우리가 해석한 결과를 OCSF 이름으로 보낸다. "syslog 감싸기"는 원본 앞에 표준 syslog 머리를 붙여 **어느 장비에서 왔는지**를 SIEM이 알게 한다.

| 형식 | 나가는 모양 | 언제 | 비용 |
|---|---|---|---|
| **원본 그대로** (`raw`) | 레코드 `raw` 바이트 그대로 | SIEM에 그 장비용 파서가 이미 있을 때 | 가장 쌈(본문 해석 없음) |
| **정규화 JSON** (`json`) | 한 메시지에 JSON 객체 하나. 키는 OCSF 경로(생성 표 `schemagen.ModelFields`의 `OCSFPath`), 값은 타입대로. 헤더(시각·장비·유형)와 `metadata.uid`(§4.3) 포함. `include_raw`면 `raw_data` | SIEM이 장비 파서 없이 공통 모델로 받을 때 | 본문 해석 + 인코딩 |
| **syslog 감싸기** (`syslog`) | RFC 5424: `<PRI>1 <event_time> <HOSTNAME> <APP-NAME> - - [fwd@0 off="…"] <raw>` / RFC 3164 선택. HOSTNAME = 등록 장비 이름(없으면 출발지 IP), APP-NAME = 장비 유형 코드명, PRI = facility(기본 local0) × 8 + 심각도(정규화 `severity_id`를 아래 대응표 FW-D14로, 없으면 informational 6) | SIEM이 **출발지로 장비를 구분**하는데 우리가 중간에 끼어 출발지가 이 어플라이언스로 보일 때 | 헤더만 + 원본 |

| 규칙 | 내용 |
|---|---|
| syslog 심각도 (FW-D14) | OCSF `severity_id` → syslog 심각도(RFC 5424 §6.2.1) 대응표는 아래. 표에 없는 값(0 Unknown·99 Other·그 밖)과 값이 없는 레코드는 **6 Informational** |
| 출발지 문제 | 원본 그대로를 보내면 대상에는 **출발지 IP가 이 어플라이언스**로 보인다. 출발지 위조(UDP spoofing)는 하지 않는다(권한·보안 문제). 미리 보기 아래에 이 점을 한 줄로 알리고, 장비 구분이 필요하면 syslog 감싸기를 권한다(FW-Q5) |
| 파싱 실패 레코드 | 정규화 JSON은 헤더 + `raw_data` + `metadata.flags`만 담은 최소 JSON으로 보낸다(빠뜨리지 않는다) |
| `FLAG_RAW_TRUNCATED` | 잘린 원본을 그대로 보내고 "잘린 원본" 수를 센다 |
| 시간 | JSON·syslog의 시각은 RFC 3339 UTC(마이크로초). 시간대 변환은 FW-G4(–) |
| 필드 이름 표 | `schema/gen/go/generated/schemagen`의 생성 표를 쓴다. 사용자 등록 로그 유형의 필드는 설정 스냅샷의 로그 유형 묶음에서 이름을 얻는다(§4.9) |

**syslog 심각도 대응표 (FW-D14, lead 결정 2026-12-21 — 사용자 확인 전).** K1 구현의 추정값을 그대로 결정으로 올렸다.
OCSF는 높을수록 심각하고 syslog는 낮을수록 심각하다. syslog 0(Emergency, "시스템을 쓸 수 없다")은 장비 로그 한 줄이 아니라 **이 어플라이언스 자신**의
상태에 쓰는 값이라 쓰지 않는다 — 가장 심한 Fatal도 1(Alert)이다.

| OCSF `severity_id` | 이름 | syslog 심각도 | 이름 |
|---|---|---|---|
| 1 | Informational | 6 | Informational |
| 2 | Low | 5 | Notice |
| 3 | Medium | 4 | Warning |
| 4 | High | 3 | Error |
| 5 | Critical | 2 | Critical |
| 6 | Fatal | 1 | Alert |
| 0 Unknown, 99 Other, 그 밖, 값 없음 | – | 6 | Informational |

- 7(Debug)은 쓰지 않는다 — 수신 로그는 디버그 출력이 아니다.
- 대응을 바꾸면 SIEM 쪽 경보 규칙이 달라진다. 그래서 규칙마다 바꾸는 칸을 두지 않는다(MVP). 바꿔야 하는 고객이 나오면 `ForwardFormat.syslog`에 선택 칸을 더한다(추가 변경).

### 4.8 적대적 입력과 메시지 경계

> 쉬운 요약: 장비가 보낸 원본에는 무엇이든 들어 있을 수 있다. 원본 안의 줄바꿈이 SIEM 쪽에서 메시지를 둘로 쪼개거나, 다른 메시지를 지어내지 못하게 한다.

| 위험 | 대응 |
|---|---|
| 원본에 LF가 들어 TCP 줄바꿈 구분을 깸(메시지 끼워 넣기) | LF 구분일 때 원본 안의 CR·LF를 공백으로 바꾸고 센다. 원문 그대로가 필요하면 길이 접두 구분(`octet`)을 쓰라고 화면에 안내 |
| 원본의 제어 문자·잘못된 UTF-8 | 원본 그대로·syslog: 바이트 그대로(LF 처리만). JSON: 표준 이스케이프, 잘못된 UTF-8은 U+FFFD |
| 아주 긴 줄 | `max_message_bytes`에서 자르고 "잘라 보냄" 수를 센다. 버리지 않는다 |
| syslog HOSTNAME·APP-NAME에 공백·제어 문자 | RFC 5424 PRINTUSASCII만 남기고 길이 상한(255·48) |

### 4.9 설정 저장과 전달

> 쉬운 요약: 규칙은 server의 PostgreSQL에 저장하고, forwarder는 수신 설정과 **같은 방식**(번호 붙은 묶음을 가져가고, 바뀌면 바로 다시 가져감)으로 받는다. 다만 묶음과 번호는 수신 설정과 따로 둔다.

| 항목 | 설계 | 근거 |
|---|---|---|
| 원본 | PostgreSQL `data` 스키마 | ADR-0010, IC 단일 기준 |
| 전달 | **가져가기 + 변경 알림 long-poll**: `GET /internal/forwarding/snapshot?since=<리비전>&wait=30s` | ingest-config IC-D6을 그대로 재사용. forwarder가 DB를 모른다 |
| 리비전 | 전송 설정 전용 리비전(증가만) — 수신 설정 리비전과 **따로**(FW-Q7) | 수신 리비전은 레코드 `schema_version`에 찍힌다(IC-D11·D12). 전송 규칙을 바꿀 때마다 수신 해석 번호가 오를 이유가 없다 |
| 스냅샷 내용 | `revision`, `rules[]`, 이름 표(장비 id → 이름·출발지 IP, 장비 유형 코드 → 이름, 사용자 로그 유형의 field_id → 이름·OCSF 경로) | syslog HOSTNAME·JSON 키에 필요. forwarder가 수신 스냅샷까지 따로 읽지 않게 필요한 것만 싣는다 |
| 적용 | 받기 → 검증(IR 지원 범위·TLS 자료) → 규칙별 차이 반영: 새 규칙 시작(`latest`), 지운 규칙 멈춤 + offset 파일 삭제, 바뀐 규칙은 **다음 배치 경계에서** 교체(위치 유지). 실패한 규칙만 앞판 유지 + 이유 보고 | IC §4.6 "배치 경계 교체"와 같은 생각 |
| 보고 | `POST /internal/forwarding/applied`(리비전·규칙별 적용 결과) | IC `/internal/config/applied`와 같은 모양 |
| 기동 복원 | server → 실패하면 로컬에 남긴 마지막 스냅샷(해시 포함) → 둘 다 없으면 아무것도 보내지 않는다 | IC §4.7. 설정을 모르면 보내지 않는 쪽이 안전하다(데이터 외부 유출) |

### 4.10 미리 보기·테스트 전송 경로

> 쉬운 요약: 형식을 만드는 코드는 forwarder(Go)에 한 벌만 둔다. 화면에서 미리 보기·테스트 전송을 누르면 server가 forwarder에 부탁하고 결과를 돌려준다.

| 단계 | 동작 |
|---|---|
| 1 | web → server `POST /api/v1/forwarding/preview` 또는 `…/test`(규칙 초안) |
| 2 | server가 권한·입력을 검사하고 → forwarder 내부 API `POST /internal/forwarding/preview`·`…/test`(루프백·mTLS) |
| 3 | preview: forwarder가 Journal 꼬리(최근 최대 60초 또는 10만 건)를 **위치를 확정하지 않는 읽기**로 훑어 범위에 맞는 것을 세고, 최대 3건을 형식대로 만들어 돌려준다. 예상 EPS = 일치 건수 ÷ 훑은 시간 |
| 4 | test: 초안 대상에 새로 연결해 preview 메시지(맨 앞에 테스트 표시 한 줄, 예: `forward test rule=<이름>`)를 보낸다. 결과 분류: 성공 / 이름 풀이 / 거부 / 시간 초과 / TLS 검증 / 쓰기 실패 + 걸린 시간 |
| 상한 | 테스트 전송은 규칙 초안당 5초에 1번, 최대 10건. 결과는 감사에 남긴다(어디로 보냈나). **감사는 2건이다 — 보내기 전 "시도"(대상 주소 포함)와 보낸 뒤 "결과".** 시도 감사를 못 쓰면 보내지 않는다(`503`, FX6, FW-D15) |

- "위치를 확정하지 않는 읽기"는 지금 `journal/go` Reader에 없다(Reader는 소비자 이름·offset 파일을 전제) → journal 작업 필요(§5 T2). **추정:** `SeekToLatest` 뒤 뒤로 가는 API 또는 시간 기준 seek(`.idx`)로 만들 수 있다.
- 다른 길(server가 ClickHouse에서 샘플을 뽑고 Java로 형식을 만든다)은 형식 코드가 두 벌이 되어 미리 보기와 실제가 어긋날 수 있다 → FW-Q12.

### 4.11 보안

| 항목 | 규칙 |
|---|---|
| 권한 | 전송 규칙 관리·미리 보기·테스트 전송은 **일반 관리자 이상**(`change` — 로그 전체를 외부로 내보내는 기능이지만 사용자 결정으로 일반 관리자도 바꾼다, 통제는 감사가 맡는다). 조회는 세 계정 종류 모두(`view`). access.md §4.2·AC-D2 (S28, v0 "관리자만·운영자도 조회"를 v1 계정 종류로 고쳐 읽음) |
| 감사 | 생성·수정·삭제·켜기/끄기·테스트 전송을 감사 기록에 남긴다(대상 주소 포함, 키 제외). MVP 감사 대상이다(access.md AC-R15 "전송 규칙(테스트 전송 포함)") |
| 테스트 전송 남용 | 일반 관리자 이상 + 횟수 상한 + 감사. 내부 포트 탐색 도구가 되지 않게 결과는 분류만 주고 대상의 응답 본문은 돌려주지 않는다 |
| TLS 자료 | CA·클라이언트 인증서는 공개 자료로 저장. 클라이언트 **개인 키는 쓰기 전용**, 저장 암호화(FW-Q9), 스냅샷에는 forwarder 전용 채널(mTLS)로만 |
| 내부 API | `/internal/*`는 루프백 + mTLS(IC와 같음) |
| 테넌트 | 규칙의 `tenant_id`와 레코드 `tenant_id`가 같을 때만 보낸다 |

### 4.12 지표와 기본 알람

> 쉬운 요약: 규칙마다 "잘 가고 있나(전송률·지연)", "얼마나 밀렸나(적체·보류 한도)", "무엇을 잃었나(잃은 구간)"를 보이고, 끊기면 알람을 낸다.

| 지표 (규칙별, `data.forwarding.*`) | 뜻 |
|---|---|
| `state` | `sending` 전송 중 / `catching_up` 따라잡는 중 / `reconnecting` 다시 연결 중 / `paused` 꺼 둠 / `error` 설정 오류 |
| `sent_records`·`sent_bytes` (누적) → EPS·B/s | 보낸 양 |
| `lag_records`·`lag_seconds` | 적체. Journal 소비자 지표 `data.journal.consumer.lag_*`(`journal/go/metrics.go`)와 같은 정의 |
| `hold_ratio` | 보류 한도 사용률(시간·크기 중 큰 쪽) |
| `send_errors`, `last_error`, `last_error_at` | 실패 |
| `truncated_records`, `sanitized_records`, `filtered_records` | 잘라 보냄·경계 문자 바꿈·범위 밖 |
| `gaps[]` | 잃은 구간(시작·끝 시각, offset 범위, 건수), 최근 20개 |
| `e2e_latency_p95` | 수신 → 송신 지연 p95(FW-N6) |

- forwarder가 `/metrics`(Prometheus)·`/internal/metrics`를 열고, server가 모아 `GET /api/v1/forwarding/status`로 낸다. 화면: System › Forwarding 목록 칸, Monitor › System에 "전송" 요약 카드(가장 나쁜 규칙 상태).

| 기본 알람 (FW-Q11) | 조건 | 심각도 |
|---|---|---|
| 전송 대상 끊김 | 연결 실패·쓰기 시간 초과가 **60초** 이어짐(UDP 제외) | 높음 |
| 전송 적체 경고 | `hold_ratio` ≥ 80% | 중간 |
| 전송 구간 유실 | 잃은 구간 발생 | 심각 |
| forwarder 멈춤 | 프로세스 지표가 30초 안 옴 | 높음(Monitor › System 프로세스 알람과 같은 경로) |

알람을 만들고 보내는 경로는 [alerting.md](alerting.md)가 정한다(시스템 알람). 이 문서는 조건만 정한다.

### 4.13 API 경로 목록

> 경로·동작만. 요청·응답 본문과 오류 코드는 `spec/openapi/forwarding.yaml`(새, 별도 spec PR)에서 정한다. 경로에 제품명을 쓰지 않는다(ADR-0008).

| 경로 | 동작 | 여는 쪽 |
|---|---|---|
| `GET/POST /api/v1/forwarding/rules` | 규칙 목록·만들기(상한 검사, IR 지원 범위 검사) | server |
| `GET/PUT/DELETE /api/v1/forwarding/rules/{ruleId}` | 조회·수정·삭제 | server |
| `POST /api/v1/forwarding/rules/{ruleId}/enable` · `…/disable` | 켜기·끄기 | server |
| `POST /api/v1/forwarding/preview` | 초안 미리 보기(샘플 ≤3, 일치 건수, 예상 EPS) | server → forwarder |
| `POST /api/v1/forwarding/test` | 초안 테스트 전송 | server → forwarder |
| `GET /api/v1/forwarding/status` | 규칙별 지표·상태·잃은 구간, 적용 리비전 | server |
| `GET /internal/forwarding/snapshot?since=&wait=` | forwarder가 설정을 가져간다 | server |
| `POST /internal/forwarding/applied` | forwarder가 적용 결과를 보고 | server |
| `POST /internal/forwarding/preview` · `…/test` | 미리 보기·테스트 실행 | forwarder |
| `GET /internal/metrics`, `GET /health`, `GET /ready`, `GET /metrics` | 지표·생존 | forwarder |

### 4.14 화면 연결

| 화면 | 내용 |
|---|---|
| **System › Forwarding** (새 메뉴, mvp-goals §3.12 제목) | 목록(이름·대상·범위 요약·형식·상태·EPS·지연·적체) + **새 전송** 한 화면(①대상 ②무엇을 ③형식, 미리 보기, 테스트 전송, 저장). 고급은 접어 둔다. 규칙 상세에 잃은 구간 |
| Search | 결과 위 "이 조건으로 전송 만들기" → 새 전송 화면의 ②에 조건이 채워진다(P5, FW-R3) |
| Monitor › System | "전송" 요약 카드 하나 |
| navigation.md | System 아래에 Forwarding 줄 추가 — 화면 문서 작업에서(§5 T6) |

---

## 5. 현재 구현과의 차이

> 쉬운 요약: 구조(Journal을 각자 읽는 소비자)는 이미 맞다. forwarder 코드·화면·API는 없고, Journal이 전송 소비자를 기다리지 않아 끊김을 약 10분밖에 못 버틴다.

| 현재 | 문제 | 영향 | 바꿀 것 | 작업 후보 |
|---|---|---|---|---|
| `services/forwarder/`는 README뿐, "단계 3에서 시작" | MG-D10(MVP에서 만든다)과 어긋남 | FW-G2·K1·K2 없음 | forwarder 최소판(Go) | T3 |
| `forward-*`는 선택 소비자, received `min_retention` 10분 | 대상이 10분 넘게 끊기면 잃는다 | FW-K2 불충족 | 보류 소비자(§4.5) | T1(spec) → T2(journal) |
| 뒤처진 소비자는 자동으로 건너뛰지 않는다(streams.md §3.2) | forwarder가 잃은 구간 뒤로 못 넘어가고 멈춘다 | 끊김 뒤 영영 멈춤 | `forward-*` 예외 + 잃은 구간 기록 | T1 → T2·T3 |
| Reader는 소비자 이름·offset 파일 전제 | 미리 보기용 "확정 없는 꼬리 읽기"가 없다 | FW-R5 | 확정 없는 읽기 API | T2 |
| IR 평가기는 Java 기준 구현뿐 | Go forwarder가 범위 조건을 평가 못 함 | FW-R3 | Go IR 평가기(부분 집합) + 대조 테스트 | T3 (또는 별도 T3b) |
| 전송 API·스키마 없음 | – | 화면을 못 만든다 | `spec/openapi/forwarding.yaml`, server 모듈 | T1 → T5 |
| 화면·메뉴 없음(navigation.md에 Forwarding 없음) | – | FW-K1 | System › Forwarding | T6 |
| cgroup 가중치·CPU 상한 없음(mvp-gap A FW-G1 ②) | 전송이 CPU를 먹으면 수신과 다툼 | FW-N1·N4 | systemd 단위·cgroup | T7 |
| 알람 구현 없음(alerting.md는 모델만) | 기본 알람을 못 냄 | FW-R12 | 알람 구현 뒤 시스템 알람 연결 | T8 |
| `tools/logsink`에 `--delay`·`--fail-rate`가 이미 있다("forwarder 시험용") | – | 시험 대상으로 쓸 수 있다 | TCP·TLS 수신·중복 세기 확인 | T9 |
| architecture.md §4.6·§3.3은 "Go 또는 Java", 출력·형식 목록이 MVP보다 넓다 | 문서 어긋남 | – | 확정 뒤 architecture.md·forwarder README 고침 | T10 |

**작업 후보 표** (번호는 이 문서 안에서만 쓴다. 작업 ID는 lead가 매긴다)

| # | 일 | 흐름(제안) | 디렉터리 | 선행 |
|---|---|---|---|---|
| T1 | 계약: streams.md 보류 소비자·`forward-*` 건너뛰기 예외·설정 키, `spec/openapi/forwarding.yaml`(공개·내부), 지표 이름 | spec(S) | `spec/journal/`, `spec/openapi/` | 이 명세 확정 |
| T2 | Journal: 보류 삭제 조건, 잃은 구간 정보(offset·시각), 확정 없는 꼬리 읽기 | C | `journal/go/` (Java reader는 읽기만이라 영향 없음 — 추정) | T1 |
| T3 | forwarder 최소판: 규칙별 소비자, UDP·TCP·TLS, 3형식, Go IR 평가기(부분), 재연결·따라잡기 상한, 스냅샷 따라가기, 지표, 내부 preview·test | 새 흐름(forwarder) 또는 D | `services/forwarder/go/` | T1, T2 |
| T4 | 이름 표: 사용자 로그 유형 필드의 OCSF 경로를 스냅샷에 싣는 형식 | A | `schema/` | T1 |
| T5 | server: 규칙 저장(`data` 스키마), 검증(상한·IR 범위), 스냅샷·적용 보고, preview·test 중계, 상태 모으기, 감사 | H 또는 F | `services/server/data-forwarding`(새) | T1 |
| T6 | 화면: System › Forwarding, Search "이 조건으로 전송", Monitor › System 카드. 화면 시안 먼저(mvp-goals §5) | J | `web/`, `docs/ui/` | T5 |
| T7 | 설치: systemd 단위, cgroup 가중치·CPU·메모리 상한, 실행 계정·Journal 권한 | deploy | `deploy/` | T3 |
| T8 | 기본 알람 4종 연결 | 알람 흐름 | server | 알람 구현, T5 |
| T9 | 측정: 2만 eps + 규칙 8개, 대상 정지·지연·복귀(보류 4시간), RAID 5 spill 읽기 경합, FW-N1~N6 | I | `tools/bench`, `docs/poc/` | T3, T7 |
| T10 | 문서: architecture.md §3.3·§4.6·§6.8, forwarder README, plan 단계 표기, navigation.md | lead | `docs/` | 확정 |

---

## 6. 결정 기록

> 쉬운 요약: 이미 정해진 것들이다. 이 문서는 이것들을 따른다.

| 결정 | 내용 | 출처 |
|---|---|---|
| 전송을 MVP에서 만든다 | FW-G2·K1·K2 ● | MG-D10 (2026-12-21) |
| 편의성 보장, 연동 REST API는 MVP 밖 | | MG-D7 (2026-12-21) |
| 구조: Journal을 읽는 별도 프로세스, 대상이 죽어도 ST-K1·K2·K3 유지 | | mvp-goals FW-G1 |
| 대상별 소비자 `forward-<대상>`, 선택 소비자, 기본 시작 `latest` | | streams.md §2 (F4) |
| 대상별 offset, 대상 장애 격리, 헤더 조건 먼저 | | architecture.md §4.6 |
| 자원 우선순위: 수신 > 저장 > 실시간 > 전송 > 검색 | | architecture.md §9 |
| Journal이 차도 수신을 멈추지 않는다 | | mvp-gap G2 (MG-D13) |
| 실시간·장애 알림 5초 | FW-N6 목표의 기준 | MG-D12 |
| 필드 편집·CEF·LEEF는 MVP 밖, 자체 이벤트 전송은 ○ | | mvp-goals FW-G3·G4 |
| 설정은 PostgreSQL 단일 기준, 가져가기 + long-poll | 전송 설정도 같은 방식 | ingest-config IC-D6, ADR-0010 |
| forwarder 언어 Go | | 작업 문서 S22 §담을 것 3 |

**사용자 결정 (2026-12-21) — §7 질문 모두 추천안대로**

| 결정 | 내용 | 출처 |
|---|---|---|
| FW-D1 | 끊김은 **Journal 보류**로 버틴다 — 한도(기본 4시간 또는 디스크 여유분 50%) 안에서는 못 보낸 구간을 지우지 않는다. 디스크가 차면 보류를 무시하고 지운다(수신 우선) | FW-Q1 (b) |
| FW-D2 | 보류 한도를 넘어 지워진 구간은 자동으로 건너뛰고 잃은 구간(시각·건수)을 기록·알람 | FW-Q2 (b) |
| FW-D3 | TCP·TLS 최소 1회(중복 가능, 중복 식별자 포함), UDP 최선 노력 | FW-Q3 (a) |
| FW-D4 | 켜진 규칙 상한 8개(S 프로파일), 측정 뒤 조정 | FW-Q4 |
| FW-D5 | 기본 형식 = 원본 그대로 + 출발지 안내 문구 | FW-Q5 (a) |
| FW-D6 | 새 규칙은 지금부터만 보낸다 | FW-Q6 (a) |
| FW-D7 | 전송 전용 리비전·스냅샷 | FW-Q7 (a) |
| FW-D8 | 범위 조건 연산: 헤더·본문 칸의 eq·ne·in·범위·CIDR·exists, and/or/not (정규식·와일드카드 제외) | FW-Q8 (a) |
| FW-D9 | TLS 검증 끄기 없음, 개인 키는 server 비밀 저장 방식으로 암호화 | FW-Q9 (a) |
| FW-D10 | "전체"에 미등록 장비·파싱 실패 로그 포함 | FW-Q10 (a) |
| FW-D11 | 기본 알람: §4.12 표대로(끊김 60초, 보류 80%, 잃은 구간, forwarder 멈춤 30초) | FW-Q11 |
| FW-D12 | 미리 보기·테스트 전송은 server가 forwarder 내부 API를 부른다 | FW-Q12 (a) |
| FW-D13 | 일반 대상 템플릿 3개(syslog TCP 514, syslog TLS 6514, JSON over TCP) | FW-Q13 (b) |

**S28 (2026-12-21)**

| 결정 | 내용 | 출처 |
|---|---|---|
| FW-D14 | syslog 감싸기의 심각도: OCSF `severity_id` Low(2)→5, Medium(3)→4, High(4)→3, Critical(5)→2, Fatal(6)→1, 그 밖·없음→6 (§4.7 대응표) | **lead 결정**(K1 #295 추정값, 사용자 확인 전). 사용자가 다르게 정하면 이 행만 고친다 |
| (권한 문구) | "관리자만" → 일반 관리자 이상, "운영자도 조회" → 세 계정 종류 모두 | access.md 확정 v1 AC-D2 (사용자 결정) |

**FX6 (2026-12-26)**

| 결정 | 내용 | 출처 |
|---|---|---|
| FW-D15 | **테스트 전송은 감사 먼저**: 대상을 담은 "시도" 감사를 보내기 전에 남기고(못 쓰면 `503`, 안 보냄), 결과 감사는 보낸 뒤에 남긴다. 규칙 미리 보기·테스트가 server를 거쳐 forwarder로 중계되는 경로는 그대로 | FX6 (alerting.md AL-D32와 같은 규칙) |
| FW-D16 | **전송 대상 주소의 링크 로컬·미지정 거절**은 규칙을 **저장할 때** server가 검사한다(루프백은 같은 장비의 수집기·릴레이를 위해 허용). **forwarder가 연결 때 다시 푼 주소는 검사하지 않는다 — MVP 다음** | FX6 추천안, mvp-gap/final §6 |

---

## 7. 미결정

**없음.** 아래 질문은 2026-12-21 모두 추천안대로 결정됐다(§6 FW-D1~D13). 질문 당시의 표를 남긴다.

> 쉬운 요약: 사용자에게 물을 것들이다. 각 질문에 **추천안**을 달았다. 추천대로면 "추천대로"라고만 답하면 된다.

| # | 질문 | 선택지 | 추천안 (이유) |
|---|---|---|---|
| FW-Q1 | **끊김을 얼마나 버티게 할까** (FW-K2) | (a) 지금대로 — 약 10분 (b) **Journal 보류**: 한도 안에서 지우지 않고 기다림 (c) forwarder가 대상별 디스크 큐를 따로 둠 | **(b), 기본 한도 4시간 또는 spill 한도의 50% 중 먼저 닿는 것.** (a)는 SIEM 재부팅·점검도 못 버틴다. (c)는 같은 데이터를 디스크에 한 번 더 써서 RAID 5에서 Journal 쓰기와 다툰다. (b)는 이미 있는 데이터를 늦게 지울 뿐이고 강제 삭제가 늘 이긴다 |
| FW-Q2 | 보류 한도를 넘어 지워진 구간 | (a) 운영자가 위치를 조정할 때까지 멈춤(지금 규칙) (b) **자동으로 건너뛰고 잃은 구간을 기록·알람** | **(b).** 편의성 — 사람이 손대지 않아도 이어 간다. 무엇을 잃었는지는 시각·건수로 보이고, 필요하면 검색에서 그 구간을 내보낸다 |
| FW-Q3 | 전달 보장 수준 | (a) **TCP·TLS 최소 1회(중복 가능), UDP 최선 노력** (b) 정확히 한 번 | **(a).** syslog 규약에는 확인 응답이 없어 (b)는 불가능하다. 대신 JSON·syslog 5424에 중복 식별자(`<stream>:<offset>`)를 넣는다 |
| FW-Q4 | 켜진 규칙(대상) 상한 | 4 / **8** / 16 | **8 (S 프로파일), 측정 뒤 조정.** 규칙마다 Journal을 따로 읽어 CPU가 규칙 수에 비례한다. forwarder 몫 0.3~0.5 core(architecture.md §9.2)에 맞춘 추정값 |
| FW-Q5 | 기본 형식 | (a) **원본 그대로** (b) syslog 감싸기 | **(a), 그리고 미리 보기 아래에 "대상에는 출발지가 이 장비로 보입니다 — 장비 구분이 필요하면 syslog 감싸기" 안내.** SIEM에 있는 장비 파서가 그대로 동작하는 쪽이 가장 흔하다. 감싸기는 SIEM 파서가 이중 머리를 못 읽을 수 있다 |
| FW-Q6 | 새 규칙의 시작 위치 | (a) **지금부터만** (b) "Journal에 남은 만큼 과거부터" 선택 추가 | **(a).** 과거분을 한꺼번에 보내면 대상·CPU에 부담이고 화면이 한 칸 늘어난다. 과거분은 검색 내보내기로 |
| FW-Q7 | 전송 설정의 리비전 | (a) **전송 전용 리비전·스냅샷** (b) 수신 설정 스냅샷에 합침 | **(a).** 수신 리비전은 레코드 `schema_version`에 찍힌다. 전송 규칙을 바꿀 때 수신 해석 번호가 오를 이유가 없고, ingest가 전송 규칙을 알 필요도 없다 |
| FW-Q8 | MVP 범위 조건(Go IR 평가기)이 지원할 연산 | (a) **헤더 칸 + 본문 칸의 `eq`·`ne`·`in`·범위·CIDR·`exists`, and/or/not** (b) 검색 IR 전부(와일드카드·정규식 포함) | **(a).** 장비·유형·IP·포트·심각도·동작으로 거르는 실제 쓰임을 덮는다. 정규식은 레코드마다 비싸고 적대적 무늬 방어(spec/ir/README.md 4.19)까지 Go로 다시 만들어야 한다. 지원 밖 조건은 저장할 때 이유와 함께 거절 |
| FW-Q9 | TLS 인증서 검증 끄기를 허용할까, 개인 키 저장 | (a) **검증 끄기 없음**, 자체 서명은 CA로 올림. 개인 키는 server 비밀 저장 방식으로 암호화 (b) "검증 안 함" 선택 허용 | **(a).** 검증을 끄면 중간자가 로그 전체를 받을 수 있다. 자체 서명 인증서도 CA로 올리면 된다. 비밀 저장 방식이 아직 없으면 그 결정을 따로 받는다(추정: 공통 비밀 저장은 미정) |
| FW-Q10 | "전체"에 미등록 장비·파싱 실패 로그를 넣을까 | (a) **넣는다** (b) 뺀다 | **(a).** "전체"를 고른 사용자는 빠짐없이 받기를 기대한다. 원본은 그대로 있고, JSON은 최소 JSON으로 간다 |
| FW-Q11 | 기본 알람 조건 | §4.12 표대로(끊김 60초, 보류 80%, 잃은 구간, forwarder 멈춤 30초) / 다른 값 | **§4.12 표대로.** 60초는 순간 재연결을 알람으로 만들지 않으면서 SIEM 재부팅은 잡는다. 알람이 울리는 데까지는 조건 성립 후 5초(MG-D12) |
| FW-Q12 | 미리 보기·테스트 전송을 누가 만드나 | (a) **server가 forwarder 내부 API를 부른다** (b) server(Java)가 ClickHouse 샘플로 직접 만든다 | **(a).** 형식 코드가 한 벌이라 미리 보기와 실제가 같다. forwarder가 꺼져 있으면 미리 보기도 안 되지만 그때는 전송 자체가 안 되므로 그 사실을 보여 주는 편이 맞다 |
| FW-Q13 | 대상 템플릿(미리 채움) | (a) 없음 (b) **일반 템플릿 3개**: "syslog TCP 514", "syslog TLS 6514", "JSON over TCP" (c) 제품별(예: 특정 SIEM 이름) 템플릿 | **(b).** 2분 기준(FW-K1)에 도움이 되고 제품 호환 확인 없이 만들 수 있다. 제품별 템플릿은 고객이 쓰는 SIEM을 확인한 뒤 |
