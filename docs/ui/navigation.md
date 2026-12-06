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
└─ Overview                    #/dashboard                   보안 장비 요약 (빈 상태 — 단계 2)
Search
└─ Logs                        #/search                      로그 검색 (J8 Discover, 검색 탭)
Analysis
└─ Statistics                  #/analysis/stats              집계·엔진 비교
Monitor
├─ Devices                     #/monitor/devices             보안 장비별 수신(로그가 들어오고 있나)
└─ System                      #/monitor/system              어플라이언스 상태(프로세스·CPU·메모리·디스크·DB) + 파이프라인 요약
Report
└─ Reports                     #/report                      정기·요청 보고서 (빈 상태 — 단계 2)
System
├─ Ingestion
│  ├─ Listeners                #/system/ingestion/listeners  리스너 관리 + 테스트 로그 보내기
│  ├─ Log types                #/system/ingestion/log-types  로그 유형 등록 (J5)
│  └─ Status                   #/system/ingestion/status     수신 → 파싱 → Journal → 저장 전 구간
├─ Devices                     #/system/devices              관리 장비 등록 (목 화면 — §3)
└─ Tools                       (조건부)
   └─ Log generator            새 탭: loggen serve           부하 생성 (B3 단독 도구)
```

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
- 화면이 아직 없는 Dashboard·Report는 빈 상태(아이콘·제목·무엇이 들어올지 한 줄·지금 볼 수 있는 화면 링크)다.

## 2. 경로 규칙

| 규칙 | 내용 |
|---|---|
| 모양 | `#/<대메뉴>/<묶음>/<화면>`. 대메뉴에 화면이 하나면 `#/<대메뉴>`(Search·Dashboard·Report) 또는 `#/<대메뉴>/<화면>` |
| 화면 상태 | `?` 뒤(검색 `?s=`, Log types `?c=`·`?t=`·`?tab=`, Devices `?unregistered=1`, Status `?stage=`). 경로 판별에 섞지 않는다 |
| 옛 경로 | `#/monitor` → `#/system/ingestion/status`, `#/system/health` → `#/monitor/system`(J10 PR 중에 잠깐 있던 경로), `#/stats` → `#/analysis/stats`, `#/ingest` → `#/system/ingestion/listeners`, `#/ingest/onboarding` → `#/system/ingestion/log-types`. `?` 뒤는 그대로 옮기고, 뒤로 가기에 옛 주소가 남지 않게 바꾼다(`location.replace`) |
| 기본 화면 | `#/dashboard`(첫 대메뉴) |
| 이름 | 경로·메뉴에 제품명을 쓰지 않는다(ADR-0008) |

## 3. 장비 ↔ 리스너 ↔ 로그 유형

### 3.1 세 가지가 답하는 질문

| 대상 | 질문 | 가진 것 | 어디서 관리 |
|---|---|---|---|
| **장비**(device) | 누가 보내나 | 이름, 장비 유형(A8: NGFW·IPS·DDOS·ATP·EPP·SYSTEM), site, **로그 매칭**(출발지 IP 목록·로그 헤더 장비 ID), 관리 연결·능력(ADR-0004) | System › Devices |
| **리스너**(listener) | 어디로 받나 | 프로토콜·포트·바인드·TLS 프로필 | System › Ingestion › Listeners |
| **로그 유형**(log type) | 어떻게 해석하나 | 파서 정의 + OCSF 매핑(ADR-0011). 장비 유형이 기본값을 준다 | 기본 제공(schema) + System › Ingestion › Log types(J5) |

```
               받는다(포트·프로토콜)                 해석한다(파서+매핑)
   [장비] ───────────────────────────▶ [리스너] ─────────────────────────▶ [로그 유형] ──▶ Journal → 저장
     │  로그 매칭: 출발지 IP · 헤더 장비 ID          ▲                                ▲
     │                                           장비가 고른 리스너(없으면 아무 리스너)   장비가 고른 로그 유형
     └─ 장비 유형 ── 기본 로그 유형을 준다 ───────────────────────────────────────────┘
```

### 3.2 연결 규칙

1. **장비 → 리스너:** 장비 등록에서 그 장비의 로그를 받을 리스너를 고른다. 고르지 않으면 어느 리스너로 와도 그 장비로 맞춘다.
   고른 리스너가 있으면 다른 리스너로 온 같은 출발지의 로그는 그 장비로 맞추지 않는다(포트를 바꿔 끼어드는 것을 막는다) — 백엔드가 정할 일이라 §3.5 문제 2.
2. **장비 → 로그 유형:** 장비 유형이 기본 로그 유형을 준다(NGFW → NGFW 기본). 사용자가 다른 유형(J5에서 등록한 사용자 유형 등)을 고르면 그것을 쓴다.
   화면은 사용자가 직접 고르기 전까지 장비 유형을 바꾸면 기본값도 따라 바꾼다.
3. **리스너 → 로그 유형:** 리스너는 해석 방법을 갖지 않는다. 한 리스너로 여러 장비 유형이 들어올 수 있다(syslog 514 하나에 방화벽·IPS). 해석은 장비가 정한다.
4. **장비 중립성(ADR-0009):** 위 관계는 모두 **설정 데이터**(장비 대장의 행, 로그 유형 정의)다. ingest 코드에 장비 유형별 분기를 두지 않는다.

### 3.3 ingest가 장비를 식별하는 방법

ingest는 받은 로그마다 **장비 식별 표**(장비 대장에서 만든 정수 표, 배치 경계에서 바꿔 끼움 — D3의 매핑 표와 같은 방식)로 `device_id`를 정한다.

| 순서 | 키 | 맞으면 | 근거 |
|---|---|---|---|
| 1 | 로그 헤더의 장비 ID(파서가 읽은 값) | 그 장비 | 같은 IP 뒤 여러 장비(NAT)를 가른다. 출발지 IP보다 구체적이다 |
| 2 | 출발지 IP(+ 장비가 리스너를 골랐으면 그 리스너) | 그 장비 | 대부분의 장비는 IP 하나로 보낸다 |
| – | 어느 것도 맞지 않음 | **미등록 장비**로 센다(`ingest.unregistered_devices`) + 미등록 출발지 목록에 출발지 IP·헤더 장비 ID·리스너·건수·마지막 시각을 남긴다 | 저장 여부는 로그 유형 매칭 규칙(log-onboarding.md §2.1)을 따른다 |

- 한 출발지 IP나 헤더 장비 ID는 장비 하나에만 속한다(등록 때 막는다). 둘이 가지면 ingest가 고를 수 없다.
- 식별된 장비의 `tenant_id`·`site_id`·`device_id`가 레코드에 붙는다(ADR-0002). 장비 유형·로그 유형도 장비에서 온다.

### 3.4 화면 흐름

1. **미등록 장비 알림:** Monitor › Devices·System › Ingestion › Status의 "미등록 장비" 타일 → `#/system/devices?unregistered=1`(미등록 출발지 표가 먼저 보인다).
2. **이 장비 등록:** 미등록 출발지 행의 동작 → 장비 등록 플라이아웃이 출발지 IP·헤더 장비 ID·받은 리스너·짐작한 장비 유형(→ 기본 로그 유형)을 채워서 열린다.
3. **장비 등록 플라이아웃:**
   - 누가 보내나: 이름, 장비 유형, site, 출발지 IP(여럿), 로그 헤더 장비 ID
   - 어디로 받나 · 어떻게 해석하나: 리스너(실제 리스너 목록 + "모든 리스너"), 로그 유형(장비 유형 기본값)
   - **로그 전송 설정 적용**(ADR-0004 `logging.configure`): 장비 관리 API로 장비의 로그 전송 대상을 고른 리스너 주소로 바꾼다. 커넥터가 없어 **꺼진 자리만** 있다.
   - 검사: 이름 1~64자·중복 없음, 출발지 IP나 헤더 장비 ID 중 하나 필수, IP 모양, IP 32개 상한, 헤더 ID 모양(영숫자·`_`·`-` 1~32자), 다른 장비와 매칭 키가 겹치지 않음
4. **등록 뒤:** 등록 장비 표에 "받은 적 없음"으로 들어가고, 그 출발지는 미등록 목록에서 빠진다. 로그가 들어오면 Monitor › Devices에서 수신 상태로 보인다.

장비 표: 이름 · 장비 유형 · site · 로그 매칭 · 리스너 · 로그 유형 · 마지막 수신 · 상태(수신 중·끊김·받은 적 없음). 행 상세는 플라이아웃(표·JSON).

### 3.5 지금 없는 것 (후속 작업)

| # | 내용 | 누가 |
|---|---|---|
| 1 | **device-registry 백엔드:** 장비 대장 저장(PostgreSQL `device` 스키마, ADR-0004·0005), 등록·수정·삭제 API(spec 먼저), 미등록 출발지 목록 API, ingest의 장비 식별 표 공급 | server(device-*)·spec·D |
| 2 | 장비가 리스너를 고른 경우 다른 리스너로 온 같은 출발지를 어떻게 셀지(거절·미등록·그 장비) | 사람(결정) |
| 3 | 장비 단위 수신 상태(마지막 수신 시각을 서버가 기록). 지금 Monitor › Devices는 장비 유형 단위이고 마지막 수신은 화면이 본 값이다 | H·D |
| 4 | `logging.configure` 커넥터와 작업 실행(ADR-0004·0007) | device-connector |
| 5 | 미등록 출발지의 장비 유형 짐작(로그 모양으로) — 목 화면은 값만 보인다 | D(J5 제안 규칙과 함께) |
