# 콘솔 메뉴 구조와 장비·리스너·로그 유형 관계

> 작업: [J10](../plan/tasks/J10.md) (사용자 결정 2026-12-06)
> 관련: [ADR-0004 장비 모델](../adr/0004-device-model-and-connector.md), [ADR-0009 장비 중립성](../adr/0009-data-engine-device-neutrality.md),
> [log-onboarding.md](log-onboarding.md)(Log types 화면), [monitoring-analysis.md](monitoring-analysis.md)(Ingestion › Status·Monitor › System의 원래 요구),
> [search.md](search.md)(Search 화면)

콘솔 전체의 메뉴 트리(§1~§2)와, System › Devices에서 다루는 **장비 ↔ 리스너 ↔ 로그 유형**의 관계(§3)를 정한다.
화면 배치 규칙은 J8 레이아웃 규칙, 겉모습은 J4/J6 다크 테마를 따른다.

## 1. 메뉴 트리

대메뉴 6개(영문 표기). 상단 전역 바(GNB) = 대메뉴, 좌측 메뉴(LNB) = 지금 대메뉴의 화면. 묶음(Ingestion·Tools)은 좌측 메뉴의 작은 제목이다.

```
Dashboard
└─ Overview                    #/dashboard?view=all|<유형>    보안 요약. 장비 유형 고르개(전체 · 방화벽 · IPS · DDoS …) — SC2-D17
Search
└─ Logs                        #/search                      로그 검색 (J8 Discover, 검색 탭)
Analysis
├─ 조사                        #/analysis/investigate?entity=ip|zone|signature|attack|device&v=…   개체 중심 조사 — SC2-D18
├─ DDoS 공격 이력              #/board/analysis.ddos_history  (콘텐츠 화면, SC-D7)
└─ Statistics                  #/analysis/stats              통계 빌더·지난 기간 대비 (엔진 비교는 `VITE_ENGINE_TOOLS=1`일 때만 — SS-D24)
Monitor
├─ 보안 관제                   #/monitor/security?tab=overview|firewall|ips|ddos|…   화면 하나 + 탭(첫 탭 통합) — SC2-D15·D16
├─ 알람                        #/monitor/alerts              알람 목록 + 옆 패널(침해 확인 흐름) — CF-D1, J31. 전역 종도 이 화면으로
├─ Devices                     #/monitor/devices             보안 장비별 수신(로그가 들어오고 있나, 장비 단위 — J11)
└─ System                      #/monitor/system              어플라이언스 상태(프로세스·CPU·메모리·디스크·DB) + 파이프라인 요약
Report
└─ Reports                     #/report                      보안 요약·방화벽·IPS·DDoS 보고서(기간 고르기) · 이력(`#/report/history`) · 예약 · PDF·Excel 받기
System
├─ Ingestion
│  ├─ Listeners                #/system/ingestion/listeners  리스너 관리 + 테스트 로그 보내기
│  ├─ Log types                #/system/ingestion/log-types  로그 유형 등록 (J5)
│  └─ Status                   #/system/ingestion/status     수신 → 파싱 → Journal → 저장 전 구간
├─ Devices                     #/system/devices              관리 장비 등록 (장비 대장 API, J11 — §3)
└─ Tools                       (조건부)
   └─ Log generator            새 탭: loggen serve           부하 생성 (B3 단독 도구)
```

**보안 화면 정보 구조 (2026-12-09, 사용자 결정 — [security-content-v2.md](../spec/security-content-v2.md) SC2-D15~D21, 화면 규칙 [security-boards-design.md](security-boards-design.md) §1~§2)**

| 항목 | 정한 것 |
|---|---|
| Monitor | 장비 유형별 하위 메뉴(Firewall·IPS·DDoS, J14·v1 SC-R3)를 **"보안 관제" 화면 하나 + 탭**으로 바꾼다. 첫 탭 "통합"(장비를 가로지르는 콘텐츠), 그다음 등록된 장비 유형마다 탭 하나(콘텐츠 `order`). 장비가 없는 유형은 탭을 숨기고 탭 줄 끝에 "＋ 다른 장비 유형" 한 칸(SC2-D16 — v1 SC-D4 흐린 메뉴를 대신함). 기간·화면 필터는 탭 사이에 이어지고 장비 고르개는 탭마다 따로, 보이는 탭만 질의 |
| Dashboard | 화면 하나 + 장비 유형 고르개. 상태 띠는 늘 전체, 숫자 띠·주 추이·유형 고유 카드는 보기마다 바뀌고 공통 카드는 유형으로 걸러진다. 기본 "전체"(SC2-D17) |
| Analysis | 장비 유형이 아니라 **조사 대상 중심**: 조사(IP·존·공격명·공격·장비) · DDoS 공격 이력 · Statistics. v1 "대상 조사"는 조사의 IP 보기가 된다(SC2-D18) |
| 값 누르기 | 다른 화면으로 넘어가지 않는다. 기본 = 그 화면을 그 값으로 거르기(필터 알약 + 되돌리기), 메뉴로 빼기·옆 패널·검색·새 탭. 개체 상세는 오른쪽 옆 패널(SC2-D19~D21) |
| 상태 주소 | Monitor `?tab=`, Dashboard `?view=`, 공통 `range`·`from`·`to`·`device`·`f`(필터 알약)·`peek`(옆 패널) |


| 대메뉴 | 누구의 관점인가 | 내용의 근원 |
|---|---|---|
| Dashboard·Monitor | **보안 관리 장비**(방화벽·IPS·DDoS 등)를 운영하는 사람 | 장비가 보낸 로그와 장비 상태 |
| Search·Analysis·Report | 로그를 찾고 집계하는 사람 | 저장된 로그 |
| System | 이 제품을 운영하는 사람 | 수신·저장 파이프라인, 장비 등록, 도구 |

- **Monitor › Devices vs System › Devices:** 앞은 "장비 로그가 들어오고 있나"(보안 운영), 뒤는 "어떤 장비를 어떻게 받나"(설정)다.
  Monitor는 읽기만 하고, 등록·수정은 System에서 한다.
- **Monitor vs System:** Monitor는 **계속 지켜보는** 화면(보안 장비 수신, 어플라이언스 상태), System은 **설정**(리스너·로그 유형·장비 등록)과
  설정한 수신 경로의 상태다.
- **System › Ingestion › Status = 파이프라인 전 구간 한 화면**(사용자 결정 2026-12-06). 파이프라인을 두 화면으로 끊지 않는다 —
  monitoring-analysis.md §2.1(한 화면에서 구성 관계와 상세), §2.2(장애가 나면 그 자리에서 분석). 구성:
  - KPI: 수신·저장 EPS, 수신→검색 가능 p95(처음부터 끝까지), 유실(UDP drop + 단계 버림, 유실률), 미등록 장비(→ System › Devices), 로그 종류(모듈·장비 유형 수)
  - 흐름: 단계도(수신 → 파싱 → Journal → 저장, 단계마다 처리량·지연 p99·오류·버림·큐·적체) | 파이프라인 이상 신호
  - 상세: **단계를 누르면 그 단계로 바뀐다.** 수신 = 리스너별·장비 유형별, 파싱 = 파싱 실패·부분 파싱·격리·모듈별, Journal = 쓰기(p99·fsync·IOPS·spill)·스트림·소비자 지연,
    저장 = 오류·배치·병합·소비자 지연. 고르지 않으면 가장 나쁜 단계(역압 > 저장 적체 > 큐 경고)를, 모두 정상이면 수신을 보인다. 고른 단계는 `?stage=`로 링크에 남는다
  - 추이: 단계별 처리량·소비자 적체
- **Monitor › System = 어플라이언스 자체만:** 프로세스 생존·CPU·메모리, 디스크(Journal·저장소·tmpfs·spill·일 사용량·디스크 여유 예상 일수·보관 삭제),
  DB·저장소(저장 엔진 프로세스 상태·병합), 시스템 이상 신호(프로세스 수집 실패·tmpfs·spill). 수신 파이프라인은 **요약 카드 하나**(수신·저장 EPS, p95, 적체, 가장 나쁜 신호)이고
  누르면 Ingestion › Status로 간다.
- 이상 신호는 범위로 나뉜다: 파이프라인(역압·큐·적체·유실·Journal 강제 삭제·미등록 장비) → Status, 시스템(프로세스·tmpfs·spill) → Monitor › System,
  지표 스트림 끊김은 둘 다. 전역 바 알림 벨은 전부 보이고 "더 보기"는 가장 나쁜 신호가 있는 화면으로 간다.
- **Log generator**는 개발 빌드이거나 빌드 설정 `VITE_LOGGEN_URL`이 있을 때만 보인다. 제품 콘솔에서 부하 도구로 가는 길을 기본으로 열지 않는다.
- 화면이 아직 없는 메뉴는 빈 상태(아이콘·제목·무엇이 들어올지 한 줄·지금 볼 수 있는 화면 링크)다. (2026-12-26: Report는 이제 화면이 있다 — J38·J40, 최종 점검 §2.15.) Dashboard는 보안 콘텐츠(J14 → 위 정보 구조)로 채운다.

### 1.1 셸 모양 (J10 셸 스타일 3차, 사용자 결정 2026-12-06)

경위: 1차(상단 바에 대메뉴 없음, 좌측 메뉴 맨 위 메인 색 브랜드 막대) → 2차(남색 GNB에 대메뉴) → **2차를 사용자가 되돌리고 1차를 기준으로 3차.**

```
┌ GNB(고정, 52px — J12부터 바탕 회색 #f6f6f6 / 다크 #4c4c4c) ─────────────────────────┐
│ [T] PoC 콘솔                                                       🔔 ● ⛶ ☾ 👤      │
├ 네비게이션 막대(본문과 같은 밝은 바탕, 44px) ───────────────────────────────────────┤
│ ≡  (System)›(Ingestion)›[Status]                      화면 도구 · (🕒 기간 알약)     │
├──────────────┬───────────────────────────────────────────────────────────────────────┤
│ Dashboard     │ 본문                                                                 │
│ Search        │                                                                      │
│ …             │                                                                      │
│ System        │  ← 고른 대메뉴는 강조 글자, 고른 화면은 옅은 메인 색 바탕 + 왼쪽 막대     │
│ ▌ Status      │                                                                      │
└──────────────┴───────────────────────────────────────────────────────────────────────┘
```

- GNB: 제품 표지(J12 BrandMark — 메인 파란색 둥근 정사각형 위 흰 "T", 직접 그린 모양, 파비콘과 같다) + 제품명(한 곳에만) · 전역 도구 아이콘. 대메뉴 탭은 없다(메뉴 이동은 좌측 메뉴).
- 네비게이션 막대: ≡(좌측 메뉴 접기·펼치기, 상태 기억) · 알약 경로(마지막이 화면 이름) · 화면 도구 · 기간 알약.
- 좌측 메뉴: 네비게이션 막대 아래에서 시작. 대메뉴 6개 + 지금 대메뉴의 하위 메뉴(묶음 제목 + 항목), 일하는 메뉴와 System 사이 구분선, 접으면 아이콘 레일.
- 고른 화면은 메인 색 옅은 바탕 + 강조 글자 + 왼쪽 3px 막대, 고른 대메뉴는 강조 글자만(J10 마지막 수정). 주 단추는 메인 색 채움.
- 본문 글자는 토큰으로 키웠다(본문·표 14px, 패널 제목 16px, 표 행 약 37px, 입력·단추 34px). 값과 대비는 [J10](../plan/tasks/J10.md) "셸 스타일 3차".
- **색감(J12, 2026-12-07):** 배치·메뉴·글자·아이콘은 위 그대로 두고 색만 사용자 제공 참고 화면에서 뽑아 바꿨다 — 메인 파랑 #4673d2(글자·링크 강조 #3d68c8),
  라이트 바탕 #f6f6f6·본문 면 #ffffff, 다크 바탕 #4c4c4c·본문 면 #303030(강조 #8aacf3). 인디고 #5659eb는 버렸다. 값과 대비·차트 검사는 [J12](../plan/tasks/J12.md).
- 근거: 사용자 제공 참고 화면(저장소에 넣지 않음, 그 화면의 로고·제품명은 쓰지 않음).

## 2. 경로 규칙

| 규칙 | 내용 |
|---|---|
| 모양 | `#/<대메뉴>/<묶음>/<화면>`. 대메뉴에 화면이 하나면 `#/<대메뉴>`(Search·Dashboard·Report) 또는 `#/<대메뉴>/<화면>` |
| 화면 상태 | `?` 뒤(검색 `?s=`, Log types `?c=`·`?t=`·`?tab=`, Devices `?unregistered=1`, Status `?stage=`, 보안 관제 `?tab=`, Dashboard `?view=`, 보안 화면 공통 `f`·`peek`). 경로 판별에 섞지 않는다 |
| 옛 경로 | `#/monitor` → `#/system/ingestion/status`, `#/system/health` → `#/monitor/system`(J10 PR 중에 잠깐 있던 경로), `#/stats` → `#/analysis/stats`, `#/ingest` → `#/system/ingestion/listeners`, `#/ingest/onboarding` → `#/system/ingestion/log-types`, `#/board/monitor.firewall`·`monitor.ips`·`monitor.ddos` → `#/monitor/security?tab=<유형>`(SC2-D15), `#/board/dashboard.overview` → `#/dashboard`, `#/board/analysis.target` → `#/analysis/investigate?entity=ip`. `?` 뒤는 그대로 옮기고, 뒤로 가기에 옛 주소가 남지 않게 바꾼다(`location.replace`), `#/board/report.daily`·`weekly`·`monthly` → 보고서 화면(`report.summary`)의 어제·지난주·지난달(J38 #368, 공유 링크의 기간은 그대로), Dashboard `?view=<type>` → `?tab=<type>`, `#/board/monitor.security` → `#/monitor/security?tab=…`, `#/board/analysis.ddos_history` → Analysis DDoS 탭(J39 #383 — 메뉴 × 유형 탭 보드, [type-tabs.md](type-tabs.md)) |
| 기본 화면 | `#/dashboard`(첫 대메뉴) |
| 이름 | 경로·메뉴에 제품명을 쓰지 않는다(ADR-0008) |

## 3. 장비 ↔ 리스너 ↔ 로그 유형

상세 규칙(요구사항 번호, 저장, 전달)은 수신 설정 명세 [docs/spec/ingest-config.md](../spec/ingest-config.md)(PR #130)가 기준이다. 여기는 화면 쪽 요약이다.

### 3.1 세 가지가 답하는 질문

| 대상 | 질문 | 가진 것 | 어디서 관리 |
|---|---|---|---|
| **장비**(device) | 누가 보내나 | 이름, 장비 유형(A8: NGFW·IPS·DDOS·ATP·EPP·SYSTEM), site, **식별 방법·식별 키**(출발지 IP 목록, 켠 장비만 syslog 호스트 이름·헤더 장비 ID + 허용 출발지), 로그 유형, **시간대**, 관리 연결·능력(ADR-0004) | System › Devices |
| **리스너**(listener) | 어디로 받나 | **포트·프로토콜**(+ 바인드·TLS 프로필·수신 버퍼)만. 장비 유형·로그 형식을 갖지 않는다 | System › Ingestion › Listeners |
| **로그 유형**(log type) | 어떻게 해석하나 | 파서 정의 + OCSF 매핑(ADR-0011). 장비 유형이 기본값을 준다 | 기본 제공(schema) + System › Ingestion › Log types(J5) |

```
   [장비] ──(어느 리스너로 보내도 같은 장비)──▶ [리스너: 포트·프로토콜] ──▶ [장비 식별] ──▶ [로그 유형] ──▶ Journal → 저장
     │  식별 키: 호스트 이름·헤더 장비 ID(켠 장비만) → 출발지 IP                                 ▲
     └─ 로그 유형(정하지 않으면 장비 유형의 기본값) · 시간대 ───────────────────────────────────┘
```

### 3.2 연결 규칙

1. **장비는 리스너에 묶이지 않는다.** 리스너 = 포트·프로토콜이고, 장비는 어느 리스너로 보내도 같은 장비다. 장비 등록에 리스너를 고르는 칸이 없다.
   포트를 바꿔 끼어드는 위험은 출발지 IP·허용 출발지·HTTP 토큰으로 막는다(ingest-config.md IC-N5·IC-R17).
2. **장비 → 로그 유형:** 장비 유형이 기본 로그 유형을 준다(NGFW → NGFW 기본). 사용자가 다른 유형(J5에서 등록한 사용자 유형 등)을 고르면 그것을 쓴다(장비 단위).
   화면은 사용자가 직접 고르기 전까지 장비 유형을 바꾸면 기본값도 따라 바꾼다.
3. **리스너 → 로그 유형: 관계없다.** 리스너는 해석 방법을 갖지 않는다. 한 리스너로 여러 장비 유형이 들어올 수 있다(syslog 514 하나에 방화벽·IPS). 해석은 장비가 정한다.
4. **시간대:** 장비마다 정한다. 시각에 시간대가 없는 형식(RFC 3164 등)을 그 시간대로 읽는다. 비우면 어플라이언스 시간대(IC-R8).
5. **장비 중립성(ADR-0009):** 위 관계는 모두 **설정 데이터**(장비 대장의 행, 로그 유형 정의)다. ingest 코드에 장비 유형별 분기를 두지 않는다.

### 3.3 ingest가 장비를 식별하는 방법

ingest는 받은 로그마다 **장비 식별 표**(장비 대장에서 만든 정수 표, 배치 경계에서 바꿔 끼움 — D3의 매핑 표와 같은 방식)로 `device_id`를 정한다(ingest-config.md §4.2).

| 순서 | 키 | 맞으면 | 근거 |
|---|---|---|---|
| 1 | **syslog 호스트 이름** 또는 **로그 헤더 장비 ID** — 그 식별 방법을 켠 장비만, 허용 출발지에서 온 것만 | 그 장비 | 중계 서버·NAT 뒤 여러 장비가 같은 IP로 보낼 때. 로그 안의 값이라 위조할 수 있어 장비별로 켠다 |
| 2 | 출발지 IP (HTTP는 장비 토큰) | 그 장비 | 대부분의 장비는 IP 하나로 보낸다 |
| – | 어느 것도 맞지 않음 | **미등록 장비**: `device_id = 0`으로 저장하고 미등록 출발지 목록(출발지 IP·호스트 이름·헤더 장비 ID·받은 리스너·건수·마지막 시각)에 남긴다 | ingest-config.md IC-R5 |

- 식별 방법은 장비마다 하나: **출발지 IP만**(기본) / **호스트 이름 우선, 없으면 IP** / **헤더 장비 ID 우선, 없으면 IP**.
- 한 키(IP·호스트 이름·헤더 ID)는 장비 하나에만 속한다(등록 때 막는다, 호스트 이름·헤더 ID는 대소문자 무시). 둘이 가지면 ingest가 고를 수 없다.
- 식별된 장비의 `tenant_id`·`site_id`·`device_id`가 레코드에 붙는다(ADR-0002). 장비 유형·로그 유형·시간대도 장비에서 온다.

### 3.4 화면 흐름

1. **미등록 장비 알림:** Monitor › Devices·System › Ingestion › Status의 "미등록 장비" 타일 → `#/system/devices?unregistered=1`(미등록 출발지 표가 먼저 보인다).
2. **이 장비 등록:** 미등록 출발지 행의 동작 → 장비 등록 플라이아웃이 출발지 IP를 채워서 열린다(J11). 호스트 이름·헤더 장비 ID가 보였으면
   그 칸에도 채워 두고 허용 출발지를 그 출발지로 둔다 — 다만 **식별 방법은 "출발지 IP만" 그대로 둔다**. 중계·NAT 뒤인지 화면은 모르고,
   호스트 이름 식별은 위조할 수 있어 사람이 고르게 한다(IC-N5). 짐작한 장비 유형은 server가 주면(지금은 늘 `null`) 처음 값으로만 쓴다.
3. **장비 등록·수정 플라이아웃:**
   - 누가 보내나 · 어떻게 알아보나: 이름, 장비 유형(`GET /api/v1/device-types`), site(번호, 비우면 0), 식별 방법, 출발지 IP(여럿),
     (식별 방법에 따라) syslog 호스트 이름 또는 헤더 장비 ID(여럿) + 허용 출발지(IP·CIDR, 필수)
   - 어떻게 해석하나: 로그 유형(비우면 **장비 유형 기본** — `log_type_id: null`, 선택지는 장비 유형 기본값들 + Log types의 사용자 유형), 시간대(IANA 이름, 비우면 어플라이언스)
   - **로그 전송 설정 적용**(ADR-0004 `logging.configure`): 장비 관리 API로 장비의 로그 전송 대상을 이 제품의 주소·포트로 바꾼다. 커넥터가 없어 **꺼진 자리만** 있다.
   - 화면 검사(편의): 이름 1~64자·중복 없음, 고른 식별 방법의 키와 허용 출발지 필수, IP·CIDR 모양, 식별 키 + 허용 출발지 32개 상한(IC-N3),
     호스트 이름·헤더 ID는 공백 없는 ASCII, 이미 읽은 장비와 키가 겹치지 않음, 시간대는 IANA 이름. **server가 같은 규칙을 다시 본다** —
     키 중복 `409 key-conflict`는 "10.10.0.1는 이미 hq-fw-01의 것이다"처럼 가진 장비 이름으로 보인다.
4. **등록 뒤:** server가 리비전을 올리고, 그 출발지는 미등록 목록에서 빠진다(server가 뺀다). 등록 전 로그는 `device_id = 0`으로 이미 저장돼 있고
   다시 붙이지 않는다. 로그가 들어오면 Monitor › Devices에서 "수신 중"이 된다. ingest 반영 여부는 Ingestion › Status의 "설정 리비전"에서 본다.
5. **HTTP 수집 토큰(IC-R17):** 행의 "토큰 N" → 토큰 플라이아웃. 발급하면 원문을 **그 자리에서 한 번만** 보인다(복사 단추, "다시 볼 수 없다" 안내).
   원문은 플라이아웃 상태에만 두고 닫으면 버린다(URL·저장소·로그에 남기지 않는다, IC-N6). 장비당 활성 토큰 2개(교체하는 동안 둘), 폐기는 행마다.
6. **삭제(IC-R19):** 확인 플라이아웃이 무엇이 풀리는지(식별 키·이름·토큰) 먼저 말한다. 행을 지우지 않고 **"삭제됨"**으로 남긴다 — 저장된 로그와
   검색의 장비 이름은 그대로다. 표 머리줄의 "삭제된 장비 포함"을 켜면 "삭제됨" 배지와 함께 보인다(고칠 수 없다).

장비 표: 이름 · 장비 유형 · site · 식별 방법 · 식별 키 · 로그 유형(실제로 쓰는 것, 유형 기본이면 표시) · 시간대 · 마지막 수신 · 상태(수신 중·끊김·받은 적 없음·모름 / 삭제됨) · 동작(수정·토큰·삭제).
미등록 출발지 표: 출발지 IP · 호스트 이름 · 헤더 장비 ID · 받은 리스너 · 짐작한 유형 · 건수 · 처음·마지막 수신. 호스트 이름은 장비가 보낸 값이라 글자로만 그린다.
수신 상태는 5초, 미등록 출발지는 10초마다 다시 읽는다(ops-metrics.yaml 권고 주기).

**Monitor › Devices(J11):** 장비 단위(`GET /api/v1/devices/status`). 마지막 수신은 server가 ingest 지표로 모은 시각이고, 재기동 뒤 아직 받지 않았으면
ClickHouse 일 요약의 날짜를 보인다. `unknown`(ingest 지표를 못 받는 중)은 "끊김"으로 그리지 않는다. 끊긴 장비가 위로.

### 3.5 지금 없는 것 (후속 작업)

| # | 내용 | 누가 |
|---|---|---|
| 1 | (해소) device-registry 백엔드 — S5 spec(#134), H9 server(#137), 화면 연결 J11. ingest의 장비 식별 표 공급은 D4 | – |
| 2 | (해소) 장비가 리스너를 고른 경우 다른 리스너로 온 출발지 처리 — 장비를 리스너에 묶지 않기로 해 생기지 않는다(ingest-config.md §4.1) | – |
| 3 | (해소, 화면) 장비 단위 수신 상태 — Monitor › Devices가 `GET /api/v1/devices/status`를 쓴다(J11). 값의 원천인 ingest 장비별 지표는 D4 | D |
| 4 | `logging.configure` 커넥터와 작업 실행(ADR-0004·0007) | device-connector |
| 5 | 미등록 출발지의 장비 유형 짐작(로그 모양으로) — 목 화면은 값만 보인다 | D(J5 제안 규칙과 함께) |
