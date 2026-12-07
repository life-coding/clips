# 보안 콘텐츠 명세 (security-content)

| 항목 | 값 |
|---|---|
| 상태 | **초안** (2026-12-07) — 사용자 검토 전. **구현하지 않는다**(README §3) |
| 판 이력 | 초안 v0 (2026-12-07, 조사·명세 작업자) |
| 접두어 | `SC` (기능 `SC-R*`, 비기능 `SC-N*`, 미결정 `SC-Q*`) |
| 틀 | [README.md](README.md) |
| 관련 ADR | [0009 장비 중립](../adr/0009-data-engine-device-neutrality.md), [0011 OCSF](../adr/0011-ocsf-conformance.md), [0002 테넌트](../adr/0002-organization-tenant-hierarchy.md), [0008 이름](../adr/0008-api-and-naming-conventions.md) |
| 관련 문서 | [ui/navigation.md](../ui/navigation.md)(J10 메뉴, J12 색), [ui/monitoring-analysis.md](../ui/monitoring-analysis.md), [ui/search.md](../ui/search.md), [ingest-config.md](ingest-config.md) |
| 관련 계약 | [spec/ir](../../spec/ir/README.md)(집계 IR v0), [spec/openapi/data-query.yaml](../../spec/openapi/data-query.yaml)(`/api/v1/stats/query`, `/api/v1/logs/presets`) |
| 데이터 근거 | [schema/model/common-fields.json](../../schema/model/common-fields.json), [categories.json](../../schema/model/categories.json), [log-schema.json](../../schema/log-schema.json), [schema/ddl/clickhouse](../../schema/ddl/clickhouse/README.md)(롤업) |

용어

| 용어 | 뜻 |
|---|---|
| **콘텐츠** | 화면에 놓는 보안 정보 묶음. 위젯·화면 배치·드릴다운 규칙 |
| **위젯** | 질문 하나에 답하는 화면 조각(숫자 타일, 시계열, Top-N 표, 지도 등). 질의 하나(IR) + 그리는 방법 하나 |
| **드릴다운** | 위젯의 값을 눌러 더 자세한 화면(분석·검색)으로 조건을 들고 가는 것 |
| **롤업** | 미리 1분·1시간·1일로 묶어 둔 집계 표. 원본을 훑지 않아 빠르다(`rollup_stats_*`, `rollup_threat_*`) |
| **카운터 로그** | 장비가 주기적으로 보내는 누적·구간 통계(인터페이스·존·프로토콜별 바이트·패킷). 이벤트 한 건이 아니라 "지난 N초 동안의 양"이다 |
| **방향**(inbound/outbound) | 보호 대상 안쪽으로 들어오는 트래픽 / 안쪽에서 나가는 트래픽 |
| **존**(zone) | 장비가 묶은 보호 구역(방화벽의 보안 존, DDoS 장비의 방어 존) |

---

## 1. 목적과 범위

> 쉬운 요약: 방화벽·IPS·DDoS 장비 로그로 **운영자가 매일 묻는 질문**을 정리하고, 그 질문에 답하는 위젯을
> Dashboard·Monitor·Analysis·Report 메뉴에 나눠 놓는다. 지금 데이터로 되는 것과 안 되는 것(공백)을 가른다.

| 다룬다 | 다루지 않는다 (다음 문서·단계) |
|---|---|
| 장비 유형별 운영 질문, 메뉴별 위젯 목록과 질의 방식 | 화면 배치·문구·색(→ `docs/ui/`, J12 색·J10 메뉴를 전제로만 쓴다) |
| 지금 스키마·롤업·IR로 가능한지, 공백과 메울 방법 | 실시간 탐지 룰·상관 분석·알림·사건(incident) 관리 → 단계 2(realtime, `clips_event`) |
| 장비 중립적인 위젯 정의(콘텐츠 팩) 구조 제안 | 콘텐츠 팩 파일 형식의 확정(→ spec PR), API 본문(→ `spec/openapi/`) |
| PoC 1차 위젯 우선순위 | 보고서 생성·예약·PDF 출력 엔진(→ Report 단계 2) |

---

## 2. 사용자 시나리오

> 쉬운 요약: 운영자의 하루. 아침에 한눈 보기 → 이상이 보이면 장비별 실시간 → 원인 조사 → 주간 보고.

### 2.1 아침 점검 (Dashboard)

| # | 운영자 | 화면 | 요구사항 |
|---|---|---|---|
| 1 | 콘솔을 연다 | Dashboard › Overview: 지난 24시간 차단·탐지·공격 건수와 어제 대비 변화, 진행 중인 DDoS 공격, 로그가 끊긴 장비 | SC-R1, SC-R2 |
| 2 | "위험도 높음 탐지 +180%"를 누른다 | Analysis로 조건(기간·위험도)을 들고 간다 | SC-R5 |

### 2.2 DDoS 공격이 들어왔다 (Monitor)

| # | 운영자 | 화면 | 요구사항 |
|---|---|---|---|
| 1 | 전역 바 알림 또는 Dashboard의 "진행 중 공격 1" | Monitor › DDoS: 공격 타임라인에 진행 중 막대, 대상 존, 공격 유형 | SC-R3 |
| 2 | 인바운드·아웃바운드 트래픽을 본다 | 존별·프로토콜별(TCP·UDP·ICMP·기타) bps/pps, 통과 vs 차단 | SC-R3, SC-R7(공백) |
| 3 | 공격 막대를 누른다 | 그 공격(`attack_id`)의 시작·끝·지속·최고치·상위 출발지·탐지 규칙 | SC-R5 |
| 4 | 공격이 끝나면 | 막대가 닫히고 지속 시간이 확정된다. 주간 보고서에 들어간다 | SC-R6 |

### 2.3 차단이 늘었다 (방화벽·IPS)

| # | 운영자 | 화면 | 요구사항 |
|---|---|---|---|
| 1 | Monitor › Firewall에서 차단 비율이 평소보다 높다 | 허용/차단 추이, 상위 차단 출발지·목적지 포트·정책 | SC-R3 |
| 2 | 상위 차단 출발지 IP를 누른다 | Analysis › 대상 조사(IP 하나): 그 IP의 모든 장비 로그, 시간축, 공격명 | SC-R5 |
| 3 | 원본을 본다 | Search(`?s=`)로 같은 조건의 로그 | SC-R5 |

### 2.4 주간 보고 (Report)

| # | 운영자 | 화면 | 요구사항 |
|---|---|---|---|
| 1 | Report에서 "주간 보안 요약"을 고른다 | 지난 7일 vs 그 전 7일: 건수, 상위 공격·출발지 국가, DDoS 공격 목록, 장비 가용성 | SC-R6 |

---

## 3. 요구사항 (SRS)

> 쉬운 요약: 화면이 해야 하는 일과, 지켜야 할 성능·중립성 조건.

### 3.1 기능 요구사항

| 번호 | 요구사항 |
|---|---|
| SC-R1 | **Dashboard › Overview**는 모든 장비 유형을 가로질러 "지금 위험한가"를 한 화면에 답한다: 핵심 건수 타일(비교 기간 대비 변화), 시간 추이, 위험도 분포, 상위 공격·출발지, 진행 중 DDoS 공격, 수신이 끊긴 장비. §4.2 |
| SC-R2 | 모든 수치 타일은 **같은 길이의 이전 기간**과 비교한 변화량(건수·%)을 함께 보인다. 비교 기간에 데이터가 없으면 "비교 불가"로 그린다(0으로 나누지 않는다) |
| SC-R3 | **Monitor**에 장비 유형별 화면을 둔다: Firewall, IPS, DDoS(+ 기존 Devices·System). DDoS 화면은 **공격 타임라인, 프로토콜별·존별 트래픽, 인바운드·아웃바운드 구분**을 반드시 둔다. §4.3 |
| SC-R4 | 장비 유형별 화면은 **장비 고르개**(그 유형의 장비 전체 / 한 대)를 가진다. 장비 목록은 장비 대장에서 온다 |
| SC-R5 | 모든 위젯의 행·막대·점은 **드릴다운**된다: 고른 값을 필터로 더해 Analysis 화면 또는 Search(`#/search?s=`)로 간다. 드릴다운 대상은 위젯 정의에 적는다(코드에 적지 않는다) |
| SC-R6 | **Report**는 일·주·월 정기 보고서의 내용 목록(§4.5)을 가진다. 1차는 화면에서 기간을 골라 보는 "보고서 화면"이고, 예약·PDF는 단계 2 |
| SC-R7 | 장비의 **카운터 로그**(인터페이스·존·프로토콜별 바이트·패킷·차단량, 장비 자원)를 저장하고 집계할 수 있어야 한다. 지금은 없다(§5 공백 G1) |
| SC-R8 | DDoS 공격은 `attack_id`로 시작·종료를 이어 **공격 단위 한 행**(시작·끝·지속·존·최고치·유형)으로 볼 수 있어야 한다 |
| SC-R9 | 위젯·화면 정의는 **스키마 콘텐츠(콘텐츠 팩)**로 둔다. 장비 유형별 화면의 차이는 팩이 표현한다(§6, ADR-0009) |
| SC-R10 | 사용자가 위젯의 기간·장비·site를 바꾸면 그 화면의 모든 위젯이 같은 조건을 쓴다(화면 단위 공통 필터). 조건은 주소(`?`)에 남는다 |

### 3.2 비기능 요구사항

| 번호 | 요구사항 |
|---|---|
| SC-N1 | Dashboard·Monitor 위젯은 **롤업에서 답한다**(architecture.md §5.1 "통계와 대시보드는 롤업만"). 원본을 훑는 위젯은 Analysis·Report에만 두고, 위젯 정의에 "원본"이라고 표시한다 |
| SC-N2 | 응답 시간 목표: Dashboard 위젯 하나 p95 ≤ 1초(24시간 범위), Monitor 위젯 p95 ≤ 500ms(1시간 범위). 측정은 구현 작업이 한다 |
| SC-N3 | 새로고침: Monitor 10초(DDoS 트래픽 5초 목표), Dashboard 60초, Analysis·Report는 사용자가 누를 때만. 화면이 보이지 않으면(탭 숨김) 멈춘다 |
| SC-N4 | 한 화면이 동시에 보내는 질의는 8개 이하로 묶는다(여러 위젯이 같은 질의를 쓰면 한 번만). 질의 상한(`limit`)·기간 상한은 실행 계층이 지킨다 |
| SC-N5 | 위젯 값은 장비가 보낸 문자열(공격명·정책명·URL·호스트 이름)을 **글자로만** 그린다(HTML로 해석하지 않는다). 입력은 적대적이다(coding-rules) |
| SC-N6 | 테넌트·site 범위는 실행 계층이 주입한다. 위젯 정의에 `tenant_id`를 쓰지 않는다(IR 규칙) |

---

## 4. 설계 (SDS)

### 4.1 장비 유형별 핵심 질문

> 쉬운 요약: 위젯을 만들기 전에 "운영자가 무엇을 알고 싶은가"를 장비마다 적었다. 각 질문 끝의 번호가 그 질문에 답하는 위젯이다.

#### 방화벽 (NGFW)

| # | 질문 | 왜 중요한가 | 위젯 |
|---|---|---|---|
| FW1 | 지금 허용·차단이 평소와 같은가? 차단 비율이 튀었나? | 차단 급증은 스캔·공격, 허용 급증은 유출·오설정의 첫 신호 | M-FW1, M-FW2 |
| FW2 | 누가(출발지 IP·국가) 가장 많이 막히나? | 반복 차단 출발지는 차단 목록 후보 | M-FW3, D5 |
| FW3 | 어느 목적지·포트·서비스가 가장 많이 두드려지나? | 노출된 서비스, 스캔 대상 파악 | M-FW4 |
| FW4 | 어느 정책이 가장 많이 맞고, 어느 정책은 안 쓰이나? | 정책 정리(안 쓰는 정책·너무 넓은 정책) | M-FW5, A-FW1(공백 G5) |
| FW5 | 어느 존 → 존 흐름이 많은가? 평소에 없던 존 간 통신이 있나? | 존 경계 위반, 내부 확산 | M-FW6 |
| FW6 | 대역폭을 누가·어떤 애플리케이션이 쓰나? | 용량·이상 사용 | M-FW7 |
| FW7 | 장비가 버티고 있나?(CPU·메모리·세션 수) | 공격으로 장비가 먼저 쓰러지는지 | M-FW8(공백 G1) |
| FW8 | VPN 접속·인증 실패가 늘었나? | 계정 대입 공격 | (2차, 공백 G6) |

#### 침입방지 (IPS) — 방화벽의 IPS 기능 로그 포함

| # | 질문 | 왜 중요한가 | 위젯 |
|---|---|---|---|
| IPS1 | 지금 공격 탐지가 얼마나, 그중 막은 것과 탐지만 한 것은? | "탐지만" 비중이 크면 정책을 차단으로 바꿀 후보 | M-IPS1, M-IPS2 |
| IPS2 | 어떤 공격(시그니처·분류)이 가장 많은가? 새로 나타난 공격은? | 유행 공격, 신규 위협 | M-IPS3, A-IPS2 |
| IPS3 | 누가 공격하고(출발지·국가), 누가 맞나(목적지 자산)? | 반복 공격자 차단, 표적 자산 보호 | M-IPS4, M-IPS5 |
| IPS4 | 위험도 높은 탐지가 지금 있나? | 즉시 대응 대상 | M-IPS6 |
| IPS5 | 인바운드 공격인가, 내부에서 나가는 공격인가? | 나가는 공격 = 내부 감염 의심 | M-IPS7(방향 필드 일부만) |
| IPS6 | 검사 트래픽 양과 탐지 수가 함께 움직이나? | 부하 문제인지 공격인지 구분 | M-IPS8(공백 G1) |

#### DDoS 방어 (DDOS)

| # | 질문 | 왜 중요한가 | 위젯 |
|---|---|---|---|
| DD1 | 지금 공격 중인가? 언제 시작했고 얼마나 지속되나? | DDoS 운영의 첫 질문 | M-DD1, M-DD2 |
| DD2 | 어느 존(보호 대상)이 맞고 있나? | 영향 범위, 고객·서비스 통지 | M-DD2, M-DD4 |
| DD3 | 어떤 공격 유형인가(SYN·UDP·ICMP Flood, 증폭 등)? | 대응 방법이 유형마다 다르다 | M-DD3 |
| DD4 | 인바운드·아웃바운드 트래픽이 프로토콜별로 얼마인가? | 유형 판단, 아웃바운드 급증 = 내부 좀비 의심 | M-DD5, M-DD6(공백 G1) |
| DD5 | 들어온 것 중 얼마를 막고 얼마를 통과시켰나? | 방어가 효과를 내는지 | M-DD7(공백 G1) |
| DD6 | 공격 규모(최고 bps·pps)가 임계값·회선 용량 대비 얼마인가? | 회선 포화 위험, 임계값 조정 | M-DD8(공백 G1·G3) |
| DD7 | 이번 달 공격이 몇 번, 어디에, 얼마나 컸나? | 정기 보고, 추세 | R-W3, R-M2 |

#### 그 밖의 장비 (2차)

| 장비 유형 | 핵심 질문 | 지금 데이터 |
|---|---|---|
| ATP(지능형 위협 대응) | 악성 판정 파일이 몇 개, 어떤 감염 경로(웹·메일), 어느 호스트가 받았나? | `file_malware` 카테고리 정의됨, 모듈 매핑 없음(A7) |
| EPP(엔드포인트) | 감염·격리된 PC, 상위 악성코드, 에이전트가 살아 있나? | 같음 |
| SYSTEM(관리·감사) | 누가 언제 무엇을 바꿨나, 관리자 로그인 실패 | `system` 카테고리 정의됨, 모듈 매핑 없음 |
| 공통(SOC) | 수신이 끊긴 장비, 위험도 높은 이벤트의 처리 시간(MTTD·MTTR) | 수신 상태는 있음(J11). 처리 시간은 사건 모델이 없어 단계 2 |

### 4.2 Dashboard — 전체 한눈 보기

> 쉬운 요약: 장비를 가리지 않고 "지금 위험한가"에 답하는 화면 하나. 모두 롤업에서 답한다.

표기: **IR** = 집계 IR v0 종류(`count`·`distinct_count`·`top_n`·`time_series`·`group_by`). **롤업** = `stats`(`rollup_stats_*`), `threat`(`rollup_threat_*`), `원본`(롤업 차원에 없어 원본 테이블), `–`(지금 불가, §5).
기간은 화면 공통(기본 24시간). 드릴다운의 `A-*`는 §4.4, `S`는 Search.

| ID | 이름 | 답하는 질문 | 쓰는 필드 | 집계 (IR / 롤업) | 시각화 | 새로고침 | 드릴다운 |
|---|---|---|---|---|---|---|---|
| D1 | 차단 건수 | 얼마나 막았나 | `action`(deny·reset·rate_limit·quarantine) | `count` + filter / stats | 숫자 타일 + 이전 기간 대비 | 60초 | S(`action in …`) |
| D2 | 위협 탐지 건수 | 공격 탐지가 얼마나 | `category`=threat, `action` | `count` / stats | 숫자 타일 + 대비, 아래 줄에 차단·탐지만 비율 | 60초 | A-IPS1 |
| D3 | 고위험 탐지 | 즉시 볼 것이 있나 | `severity` in (4 high, 5 critical, 6 fatal) — [severity.json](../../schema/dictionaries/severity.json). 99 other는 넣지 않는다(≥ 4로 쓰면 섞인다) | `count` / stats | 숫자 타일(0이 아니면 경고색) | 60초 | S(`severity in [4,5,6]`) |
| D4 | DDoS 공격 | 진행 중·기간 내 공격 수 | `category`=ddos, `attack_phase`, `attack_id` | `distinct_count(attack_id)` / 원본(ddos 테이블은 작다) | 숫자 타일 "진행 중 N / 기간 내 M" | 60초 | M-DD1 |
| D5 | 이벤트 추이 | 언제 늘었나 | `event_time`, `category`, `action` | `time_series`(5m·1h, group_by `category`,`action`) / stats | 누적 막대 시계열(카테고리 색, 차단은 진하게) | 60초 | 고른 구간으로 S |
| D6 | 위험도 분포 | 위험한 것이 얼마나 섞였나 | `severity` | `top_n(severity)` / stats | 가로 막대(위험도 순서 고정) | 60초 | S |
| D7 | 상위 공격 | 무엇이 가장 많이 왔나 | `signature`, `threat_category` | `top_n(signature, 10)` / threat | 순위 표(건수·막대·차단 비율) | 60초 | A-IPS2 |
| D8 | 상위 출발지 국가 | 어디서 오나 | `src_country`, `action` | `group_by(src_country, action)` / stats | 세계 지도(색 = 건수) + 상위 10 표 | 60초 | A-T1(국가) |
| D9 | 상위 공격 출발지 IP | 누가 공격하나 | `src_ip`, `category`=threat | `top_n(src_ip, 10)` / 원본(롤업에 IP 차원 없음, `distinct`만 있다) | 순위 표 | 60초 | A-T1(IP) |
| D10 | 장비 유형별 활동 | 어느 장비군이 바쁜가 | `device_type`, `action` | `group_by(device_type, action)` / stats | 장비 유형별 작은 막대 + 클릭 시 그 Monitor | 60초 | M-FW/M-IPS/M-DD |
| D11 | 수신이 끊긴 장비 | 로그가 안 오는 장비가 있나 | 장비 수신 상태(`GET /api/v1/devices/status`) | IR 아님 — 장비 상태 API | 숫자 타일 + 목록 | 10초 | Monitor › Devices |
| D12 | 진행 중 DDoS 공격 띠 | 지금 맞고 있나 | `attack_id`, `zone`, `attack_phase`, `event_time` | 원본: 시작은 있고 종료가 없는 `attack_id`(§4.3 M-DD1 규칙) | 화면 맨 위 경고 띠(공격 있을 때만) | 10초 | M-DD1 |

### 4.3 Monitor — 장비 유형별 실시간

> 쉬운 요약: 장비 유형마다 한 화면. 지난 1시간을 1분 단위로 보고 10초마다 다시 읽는다.
> 기존 Monitor › Devices(수신 상태)·System(어플라이언스)은 그대로 두고 **Firewall·IPS·DDoS**를 더한다.

공통: 기본 기간 지난 1시간, 간격 1분(`rollup_stats_1m`·`rollup_threat_1m`), 화면 위 장비 고르개(SC-R4). "실시간"은 수신→저장→롤업 지연(Ingestion › Status의 p95, 수 초) 만큼 늦다 — 그 값을 화면 구석에 "데이터 기준 시각"으로 보인다(SC-Q5).

#### Monitor › Firewall

| ID | 이름 | 답하는 질문 | 쓰는 필드 | 집계 (IR / 롤업) | 시각화 | 새로고침 | 드릴다운 |
|---|---|---|---|---|---|---|---|
| M-FW1 | 허용 / 차단 추이 | 평소와 같은가 | `action`, `category`=traffic | `time_series(1m, group_by action)` / stats | 두 선(허용·차단) + 차단 비율 보조축 | 10초 | 구간 → S |
| M-FW2 | 허용·차단 타일 | 지금 1분 몇 건 | `action` | `count` / stats | 숫자 타일 4개: 허용 EPS·차단 EPS·차단 비율·고유 출발지(`distinct_src_ip`) | 10초 | S |
| M-FW3 | 상위 차단 출발지 | 누가 막히나 | `src_ip`, `src_country`, `action`=deny | `top_n(src_ip)` / 원본 | 표(IP·국가·건수·추이 막대) | 10초 | A-T1 |
| M-FW4 | 상위 차단 목적지 포트·서비스 | 무엇을 두드리나 | `dst_port`, `service`, `proto` | `group_by(dst_port, proto)` / 원본 | 표 | 10초 | S |
| M-FW5 | 상위 정책 | 어느 정책이 맞나 | `policy`, `action` | `group_by(policy, action)` / 원본 | 표(정책·허용·차단) | 10초 | S |
| M-FW6 | 존 간 흐름 | 어느 존→존이 많나 | `src_zone`, `dst_zone`, `action` | `group_by(src_zone, dst_zone, action)` / 원본 | 행렬(출발 존 × 도착 존, 칸 색 = 건수, 차단은 테두리) | 10초 | S |
| M-FW7 | 대역폭 상위 애플리케이션 | 누가 대역을 쓰나 | `app`, `bytes` | `top_n(app, metric sum(bytes))` / 원본 | 가로 막대 | 10초 | S |
| M-FW8 | 장비 자원 | 장비가 버티나 | `cpu_usage`, `memory_usage`, `session_count` | `–`(공백 G1·G3: 카운터 로그·`max`/`avg`) | 작은 선 3개 | 10초 | Monitor › Devices |

#### Monitor › IPS

| ID | 이름 | 답하는 질문 | 쓰는 필드 | 집계 (IR / 롤업) | 시각화 | 새로고침 | 드릴다운 |
|---|---|---|---|---|---|---|---|
| M-IPS1 | 탐지 추이(조치별) | 막은 것과 탐지만 한 것 | `action`(deny·reset vs detect), `category`=threat | `time_series(1m, group_by action)` / threat | 누적 막대 | 10초 | S |
| M-IPS2 | 타일 | 지금 몇 건, 차단율 | `action`, `severity` | `count` / threat | 탐지 EPS·차단율·고위험 건수·고유 공격자 | 10초 | S |
| M-IPS3 | 상위 공격명 | 무엇이 오나 | `signature`, `threat_category`, `severity` | `group_by(signature, severity)` / threat | 표(위험도 점·건수·차단율) | 10초 | A-IPS2 |
| M-IPS4 | 상위 공격자 | 누가 공격하나 | `src_ip`, `src_country` | `top_n(src_ip)` / 원본 | 표 | 10초 | A-T1 |
| M-IPS5 | 상위 표적 | 누가 맞나 | `dst_ip`, `dst_port` | `top_n(dst_ip)` / 원본 | 표 | 10초 | A-T1 |
| M-IPS6 | 고위험 탐지 흐름 | 지금 위험한 것 | `severity` in 4·5·6, 전체 필드 | 검색(`/api/v1/logs/search`, 최신 20건) | 최신순 목록(새 줄 강조) | 10초 | 로그 상세 |
| M-IPS7 | 방향별 탐지 | 들어오는 공격인가 나가는 공격인가 | `direction` | `group_by(direction, action)` / threat | 두 칸 막대(inbound·outbound·unknown) | 10초 | S. **방향이 없는 장비는 unknown만** — 공백 G2 |
| M-IPS8 | 검사 트래픽 대비 탐지 | 부하인가 공격인가 | 인터페이스 카운터(bps·pps) + 탐지 건수 | `–`(공백 G1) | 두 축 선 | 10초 | – |

#### Monitor › DDoS (사용자 요구: 공격 타임라인, 프로토콜·존별, 인바운드·아웃바운드)

| ID | 이름 | 답하는 질문 | 쓰는 필드 | 집계 (IR / 롤업) | 시각화 | 새로고침 | 드릴다운 |
|---|---|---|---|---|---|---|---|
| M-DD1 | 공격 타임라인 | 언제 시작·끝났나, 지금 진행 중인가 | `attack_id`, `attack_phase`, `zone`, `event_time` | `group_by(attack_id, zone)` + 시작·끝 시각 — **IR v0에 `min`/`max`가 없어** 지금은 원본 검색 두 번(시작·종료)으로 화면이 잇는다. 공백 G3 | 간트형 가로 막대(행 = 존, 막대 = 공격, 진행 중은 오른쪽 끝이 열림·깜박임 없음) | 10초 | A-DD1(공격 하나) |
| M-DD2 | 진행 중 공격 표 | 지금 무엇이 어디에 | `attack_id`, `zone`, `signature`, 시작 시각, 지속 | 원본(시작은 있고 종료 없음) | 표(존·유형·시작·지속·현재 속도) | 10초 | A-DD1 |
| M-DD3 | 공격 유형 분포 | 어떤 유형인가 | `signature`(DDoS 탐지 규칙명), `proto`, `category`=threat·`device_type`=DDOS | `group_by(signature, proto)` / threat | 가로 막대(유형) + 프로토콜 색 | 10초 | S |
| M-DD4 | 존별 공격·차단 | 어느 존이 맞나 | `zone`(ddos), `dev.zone_name`(탐지 로그) | `group_by(zone)` / 원본. 탐지 로그의 존은 장비 칸이라 롤업 불가 — 공백 G4 | 존별 막대(건수·차단량) | 10초 | M-DD1 필터 |
| M-DD5 | **인바운드 / 아웃바운드 트래픽 (프로토콜별)** | 들어오고 나가는 양이 프로토콜별로 얼마 | 카운터: 방향 × 프로토콜(TCP·UDP·ICMP·ICMPv6·기타) × bps·pps | `–` **공백 G1**(카운터 로그 미저장). 메운 뒤: `time_series(1m, group_by direction, proto)` + `sum(bytes)` → bps | 위·아래 거울 영역 차트(위 = 인바운드, 아래 = 아웃바운드, 색 = 프로토콜), bps↔pps 전환 | 5~10초 | 구간 → A-DD2 |
| M-DD6 | **존별 트래픽 (인·아웃바운드)** | 어느 존으로 얼마 | 카운터: 존 × 방향 × bps·pps | `–` 공백 G1. 메운 뒤 `group_by(zone, direction)` | 존별 작은 거울 차트 묶음(small multiples) | 10초 | A-DD2(존) |
| M-DD7 | 통과 vs 차단 | 방어가 효과 있나 | 카운터: 방향 × 결과(수신·통과·차단) | `–` 공백 G1 | 누적 영역(통과·차단) + 차단 비율 | 10초 | A-DD2 |
| M-DD8 | 임계값 대비 | 임계값·용량 대비 얼마 | `rate`, `threshold_pkts`, `threshold_bytes` + 카운터 | 부분: 공격 로그의 `rate`·임계값은 원본에 있다. 시계열 최고치는 `max` 필요(공백 G3) | 선 + 임계값 가로선 | 10초 | A-DD1 |
| M-DD9 | 장비 자원 | 장비가 버티나 | CPU·메모리·세션·코어별 사용률 | `–` 공백 G1 | 작은 선 | 10초 | Monitor › Devices |

### 4.4 Analysis — 조사·드릴다운

> 쉬운 요약: 위젯에서 눌러 들어오는 화면. 기간을 길게, 원본까지 훑는다. 지금 Analysis › Statistics(집계·엔진 비교)는 그대로 두고 아래를 더한다.

| ID | 이름 | 답하는 질문 | 쓰는 필드 | 집계 (IR / 롤업) | 시각화 | 새로고침 | 드릴다운 |
|---|---|---|---|---|---|---|---|
| A-T1 | 대상 조사(IP·국가 하나) | 이 IP가 우리에게 무엇을 했나 | `src_ip`·`dst_ip` 둘 다, `device_type`, `category`, `action`, `signature`, `dst_port` | 같은 필터로 `time_series`·`group_by(device_type, category, action)`·`top_n(signature)`·`top_n(dst_port)` / 원본 | 머리 카드(처음·마지막 시각, 건수, 국가) + 장비별 시간축 + 표들 | 수동 | S |
| A-IPS1 | 차단 vs 탐지만 | 차단으로 바꿀 후보 | `signature`, `action`, `severity` | `group_by(signature, action)` / threat | 표(탐지만 건수 많은 순, 위험도) | 수동 | S |
| A-IPS2 | 공격명 상세·신규 공격 | 이 공격은 언제부터, 누가, 누구에게 / 이번 기간에 처음 나온 공격 | `signature`, `signature_id`, `threat_category`, `src_ip`, `dst_ip` | `time_series`·`top_n` / threat(+ 원본). **신규** = 이번 기간 집합 − 이전 30일 집합: IR v0에 없음, 화면이 두 결과를 뺀다(1d 롤업이라 싸다) | 시계열 + 표 + "신규" 배지 | 수동 | S |
| A-FW1 | 정책 사용 | 안 쓰는 정책, 너무 넓은 정책 | `policy`, `action` / 정책 적중 카운터 | 적중한 정책은 `group_by(policy)` / 원본. **안 쓰는 정책**은 정책 대장이 없어 불가 — 공백 G5 | 표(정책·적중·마지막 적중) | 수동 | S |
| A-FW2 | 존·포트 행렬 | 어떤 흐름이 열려 있나 | `src_zone`, `dst_zone`, `dst_port`, `proto`, `action` | `group_by` 4차원 / 원본 | 표·히트맵 | 수동 | S |
| A-DD1 | 공격 하나 상세 | 이 공격의 처음과 끝, 규모, 출발지 | `attack_id`로 묶은 ddos·threat 로그: `zone`, `rate`, 임계값, `signature`, `src_ip`, `src_country`, `proto`, `dst_port` | `attack_id eq` 필터 + `top_n`·`time_series` / 원본. 탐지 로그의 `attack_id`는 장비 칸(`dev.attack_id`) — 공백 G4 | 머리 카드(시작·끝·지속·존·최고치) + 시계열 + 상위 출발지·국가·포트 | 수동 | S |
| A-DD2 | 트래픽 분해 | 공격 트래픽이 어떻게 생겼나 | 카운터(방향·프로토콜·존·결과) | `–` 공백 G1 | 시계열 + 분해 선택(프로토콜·존·결과) | 수동 | – |
| A-DD3 | 공격 이력 | 지난 N일 공격 목록과 비교 | `attack_id`, `zone`, 시작·끝·지속·최고치 | 공격 단위 행(SC-R8) — G3 해소 뒤 IR, 그전엔 원본 두 번 | 표 + 존별·유형별 합계 | 수동 | A-DD1 |
| A-X1 | 장비 가로지르기 | 같은 출발지가 방화벽 차단·IPS 탐지·DDoS 공격에 함께 나오나 | `src_ip`, `device_type` | `group_by(src_ip, device_type)` 후 장비 유형 수 ≥ 2 걸러내기(화면) / 원본 | 표(IP·장비 유형 칩·건수) | 수동 | A-T1 |

### 4.5 Report — 정기 보고

> 쉬운 요약: 정해진 기간(일·주·월)을 이전 기간과 비교하는 읽기 전용 보고서. 1차는 화면, 예약·PDF는 단계 2. 1h·1d 롤업만 쓴다.

| ID | 보고서 / 절 | 답하는 질문 | 쓰는 필드 | 집계 (IR / 롤업) | 시각화 | 주기 | 드릴다운 |
|---|---|---|---|---|---|---|---|
| R-D1 | 일일 보안 요약 | 어제 무슨 일이 | D1~D8과 같다 | 같은 질의, `1h` 롤업 | 타일 + 추이 + 상위 표, 전날 대비 | 일 | Dashboard(그 날짜) |
| R-W1 | 주간: 건수·추이 | 이번 주가 지난주보다 나쁜가 | `category`, `action`, `severity` | `time_series(1d)` / stats_1d | 막대(이번 주·지난주 겹침) | 주 | – |
| R-W2 | 주간: 상위 공격·공격자·국가·표적 | 무엇이 반복되나 | `signature`, `src_country`, `src_ip`, `dst_ip` | `top_n` / threat_1d(+ IP는 원본) | 표 + 지난주 순위 변화(↑↓·신규) | 주 | A-IPS2, A-T1 |
| R-W3 | 주간: DDoS 공격 목록 | 몇 번, 어디에, 얼마나 컸나 | 공격 단위 행(SC-R8) | G3 해소 뒤 IR | 표(존·유형·시작·지속·최고치) + 합계 | 주 | A-DD1 |
| R-W4 | 주간: 장비 가용성 | 로그가 끊긴 장비·시간 | `rollup_device_types_1d`, 장비 상태 이력 | `group_by(device_id)` 일별 건수 / device_types_1d. 끊긴 시간은 수신 상태 이력 필요(공백 G7) | 장비 × 일 히트맵(0인 날 강조) | 주 | Monitor › Devices |
| R-M1 | 월간: 추세 | 석 달 추세 | 위와 같음 | `time_series(1d)` / stats_1d | 선 | 월 | – |
| R-M2 | 월간: DDoS 통계 | 공격 수·총 지속·최대 규모·유형 비중 | 공격 단위 행 | 같음 | 표 + 도넛 | 월 | A-DD3 |
| R-M3 | 월간: 정책 위생 | 안 쓰는 정책 | 정책 대장 + 적중 | `–` 공백 G5 | 표 | 월 | A-FW1 |

### 4.6 위젯 정의를 콘텐츠로 (장비 중립성, ADR-0009)

> 쉬운 요약: "DDoS 화면에는 공격 타임라인이 있다" 같은 장비별 지식을 코드가 아니라 **스키마 콘텐츠 파일**로 둔다.
> 화면과 server는 파일을 읽어 그리기만 한다. 새 장비 유형이 생기면 파일만 더한다.

제안 구조 (형식은 spec PR에서 확정 — SC-Q1):

```
schema/content/                         (제안 위치, A 흐름 소유)
├─ widgets/<위젯 id>.json               위젯 하나 = IR 질의 틀 + 그리는 법 + 드릴다운 + 필요한 필드
└─ boards/<화면 id>.json                화면 하나 = 메뉴 위치 + 범위(scope) + 위젯 배치 + 기본 기간·새로고침
```

| 칸 | 뜻 | 예 (M-FW1) |
|---|---|---|
| `id`, `title`, `question` | 식별자, 제목, 답하는 질문(도움말 ⓘ로 보인다) | `fw.allow_deny_trend` |
| `scope` | 적용 범위: `category`·`device_type`·`module_id` (프리셋과 같은 고르는 규칙 — data-query.yaml `/api/v1/logs/presets`) | `{ "device_type": "NGFW", "category": "traffic" }` |
| `query` | IR(aggregation.schema.json) 그대로 + 자리표시자(`$time_range`, `$devices`). 엔진은 이 IR만 실행한다 | `time_series`, `group_by: ["action"]` |
| `requires` | 필요한 필드·롤업·IR 기능. 없으면 위젯을 "데이터 없음(이유)"으로 그리고 질의하지 않는다 | `["action"]` |
| `viz` | 그리는 형태(공통 부품 이름): `stat`·`line`·`stacked_bar`·`mirror_area`·`gantt`·`top_table`·`matrix`·`geo` | `line` |
| `drilldown` | 대상 화면과 넘길 필터 | `{ "to": "search", "add_filter": "$clicked" }` |
| `refresh_s` | 새로고침 | `10` |

규칙

1. **엔진에 장비 분기 없음:** server는 위젯의 `query`를 IR 실행 계층에 넘기고, 화면은 `viz` 이름으로 공통 부품을 고른다. `if device_type == DDOS` 같은 코드가 없다. DDoS 화면이 존재하는 이유는 `boards/monitor-ddos.json`이 있기 때문이다.
2. **화면 메뉴도 콘텐츠에서:** Monitor 아래 Firewall·IPS·DDoS 메뉴는 `boards/*`의 `menu`에서 만든다. 등록된 장비가 하나도 없는 장비 유형의 화면은 메뉴에 흐리게(또는 숨김 — SC-Q4) 둔다.
3. **필드 이름은 스키마 이름만:** 위젯은 공통·카테고리 필드(`action`, `zone` …)를 쓴다. 장비 칸(`dev.*`)을 쓰는 위젯은 `scope`에 `module_id`를 반드시 적는다(그 칸이 그 모듈에만 있으므로). 생성기가 이름·타입을 검사한다(없는 필드면 빌드 실패) — 매핑·프리셋과 같은 방식.
4. **사용자 정의 장비 유형**(코드 1000+)은 공통 위젯(Dashboard)만 받는다. 자기 화면은 사용자가 위젯을 고르는 단계 2 기능이다.
5. **번역·문구는 화면 쪽:** 콘텐츠는 `title`·`question` 기본 문구만 가진다.

API 초안(경로와 동작만, 본문은 spec PR — AGENTS.md §5.4)

| 경로 | 동작 |
|---|---|
| `GET /api/v1/content/boards?menu=monitor` | 메뉴에 놓일 화면 목록(지금 테넌트에 등록된 장비 유형 기준으로 표시 여부 포함) |
| `GET /api/v1/content/boards/{id}` | 화면 하나의 위젯 배치와 위젯 정의(이미 펼친 것) |
| `POST /api/v1/stats/query` | (있음) 위젯 질의 실행. 여러 위젯을 한 번에 보내는 묶음 실행은 SC-Q6 |

### 4.7 화면 연결

| 메뉴 | 지금 | 이 명세 뒤 |
|---|---|---|
| Dashboard › Overview | 빈 상태 | §4.2 (D1~D12) |
| Monitor | Devices, System | + Firewall, IPS, DDoS (§4.3). 메뉴 순서: Devices · Firewall · IPS · DDoS · System |
| Analysis | Statistics | + 대상 조사, 공격 상세(A-DD1), 정책 사용 등 §4.4. 메뉴에 나오는 것은 "대상 조사"·"DDoS 공격 이력"이고 나머지는 드릴다운으로만 연다(SC-Q7) |
| Report | 빈 상태 | §4.5 보고서 화면(일·주·월) |
| 겉모습 | J12 색, J10 셸·메뉴 | 그대로. 차트 색은 J12 차트 검사 값을 쓴다. 위험도 색은 사전 순서(낮음→높음) 고정 |

---

## 5. 현재 구현과의 차이 (데이터 공백)

> 쉬운 요약: 사용자가 가장 원한 DDoS **프로토콜·존·인바운드/아웃바운드 트래픽**은 지금 데이터로 그릴 수 없다.
> 장비는 그 값을 주기 통계 로그로 보내지만, 우리는 그 로그를 매핑·저장하지 않는다(G1). 이것이 가장 큰 공백이다.

### 5.1 지금 있는 것

| 항목 | 내용 | 근거 |
|---|---|---|
| 매핑된 모듈 7개 | 방화벽 허용·차단(traffic), 방화벽 IPS·IPS 이벤트·DDoS 탐지(threat), DDoS 공격 시작·종료(ddos) | [registry.json](../../schema/registry.json) `poc_modules` |
| 공통 필드 | `action`(allow·deny·detect·quarantine·reset·rate_limit·redirect·unknown), `severity` 0~6, `src/dst_ip·port·country`, `proto`, `rule`, `bytes`, `pkts`, `device_type`, `device_id`, `site_id` | common-fields.json |
| traffic | `policy`, `src_zone`, `dst_zone`, `src_iface`, `dst_iface`, `app`, `service`, NAT, `session_state`, `duration_s`, `tx/rx_bytes·pkts` | categories.json |
| threat | `signature`, `signature_id`, `threat_category`, `direction`, `profile`, `detect_pkts·bytes`, `url` | 같음 |
| ddos | `attack_id`, `attack_phase`, `zone`, `rate`, `threshold_pkts·bytes` | 같음 |
| 롤업 | `stats`(category·device_type·device_id·module_id·action·severity·proto·src/dst_country, 합: bytes·pkts, 고유: src/dst_ip) 1m·1h·1d / `threat`(+ signature·threat_category·direction) 1m·1h·1d / `device_types` 1d | [storage.properties](../../schema/ddl/clickhouse/storage.properties) |
| IR v0 | `count`·`distinct_count`·`top_n`·`time_series`(계열 차원 ≤2)·`group_by`(차원 ≤4), 지표 `count`·`distinct_count`·`sum` | [spec/ir](../../spec/ir/README.md) |

### 5.2 공백

| # | 공백 | 못 만드는 콘텐츠 | 원인 (확인한 것) | 더할 것 | 작업 후보 |
|---|---|---|---|---|---|
| **G1** | **카운터(주기 통계) 로그 미저장** | M-DD5·DD6·DD7·DD9, M-FW8, M-IPS8, A-DD2 — DDoS 프로토콜별·존별·인/아웃바운드 트래픽, 통과 vs 차단, 장비 자원 | 장비는 보낸다: DDoS 장비 브리지 포트 통계(존 × 인/아웃 × 프로토콜 × 수신·송신·차단의 bytes·pkts), 물리 포트 통계, 행위규칙 상태(프로토콜별 차단량), 시스템 상태(in/out bps·pps, CPU), 방화벽 인터페이스 통계(존·프로토콜별 rx/tx), 허용·차단 통계, IPS 인터페이스·보안존 통계(수신·탐지·차단·허용 bps/pps). 그러나 `metrics` 카테고리는 필드 5개만 정의됐고 **모듈 매핑이 없고 원본 테이블도 없다**(`table.categories = traffic, threat, ddos`) | ① `metrics`(또는 `counter`) 카테고리 필드 확장: `zone`, `iface`, `direction`, `proto`, `outcome`(rx·tx·pass·drop·detect), `bytes`, `pkts`, `interval_s`, 자원 사용률. ② 한 줄에 칸이 수십 개인 "넓은" 카운터를 **여러 레코드로 펼칠지**(방향 × 프로토콜 × 결과마다 한 레코드) **넓은 칼럼으로 둘지** 결정(SC-Q2). ③ 원본 테이블 `log_metrics` + 롤업 `counter_*`(차원 device_id·zone·direction·proto·outcome, 합 bytes·pkts) | A(카테고리·매핑), F(테이블·롤업), spec(펼치기라면 Journal 계약) |
| **G2** | 트래픽 방향 필드가 일부만 | M-IPS7은 DDoS 탐지 로그만 방향이 있다. 방화벽 traffic에는 방향 필드 자체가 없다 | `direction`은 threat 카테고리에만 있고 DDoS 탐지 모듈만 매핑. IPS 이벤트의 패킷 방향 코드는 코드표가 없어 미매핑([direction.json](../../schema/dictionaries/direction.json) known_gaps). 방화벽의 방향 칸은 트래픽 방향이 아니다 | ① `direction`을 공통 필드로 올리기. ② 장비가 주지 않으면 **site별 내부 대역**(CIDR 목록)으로 출발지·목적지를 보고 정하는 규칙(SC-Q3). ③ IPS 방향 코드표 확인 | A, server(내부 대역 설정 — ingest-config 후속) |
| **G3** | IR에 `min`·`max`·`avg` 없음 | 공격 시작·끝·지속(M-DD1, A-DD3, R-W3), 최고 bps·pps(M-DD8), 장비 자원 최대값 | MetricOp = `count`·`distinct_count`·`sum`(v0, 추가는 허용) | IR에 `min`·`max`·`avg` 추가 + 롤업에 `max(rate)` 같은 상태 추가. 공격 단위 행은 `group_by(attack_id)` + `min(event_time)`·`max(event_time)`·`max(rate)`로 된다 | spec(IR), F·G·H 엔진 |
| **G4** | 존·공격 ID가 탐지 로그에서 장비 칸 | M-DD4 존별 탐지, A-DD1 공격 ↔ 탐지 잇기 | DDoS 탐지 로그의 `zone_name`·`attack_id`·`attack_rate`·임계값이 threat 카테고리 필드가 아니라 장비 칸(`dev.*`)으로 남는다. 롤업 불가 | threat 카테고리에 `zone`·`attack_id` 추가하거나, ddos 필드를 탐지 모듈에도 매핑. 롤업 `threat`에 `zone` 차원 | A, F |
| **G5** | 정책 대장·적중 카운터 없음 | 안 쓰는 정책(A-FW1, R-M3) | 로그에는 **적중한** 정책만 나온다. 방화벽의 정책 적중 통계 로그(정책별 hit·마지막 사용 시각)는 미매핑 | G1과 함께 정책 적중 통계 매핑. 정책 목록은 단계 2 장비 커넥터(ADR-0004) | A, device |
| **G6** | VPN·관리·ATP·EPP 매핑 없음 | VPN 인증 실패, 관리자 감사, 악성 파일·감염 PC | `auth_vpn`·`system`·`file_malware` 카테고리는 필드만 있고 모듈 매핑·테이블이 없다 | A7 매핑 확대 + 테이블 | A(A7), F |
| **G7** | 수신 상태 이력 없음 | 장비 가용성 보고(R-W4)의 "끊긴 시간" | 수신 상태는 현재값만(`/devices/status`). 일 요약은 건수만 | 장비별 분 단위 건수(롤업 `stats_1m`의 device_id로 근사 가능, 30일) — 1차는 "건수 0인 분" 계산으로 대신 | H |
| **G8** | 롤업에 IP·포트·정책·존·앱 차원 없음 | D9, M-FW3~7, M-IPS4·5가 원본을 훑는다 | 롤업 차원이 위 목록뿐(값 종류가 많은 칸은 일부러 뺐다) | 1차는 원본(1시간·10초는 감당 가능 — 측정 필요). 느리면 `traffic` 롤업(정책·존 쌍·dst_port·app, 1m·1h) 추가 | F, I(측정) |
| **G9** | 사건(incident)·처리 시간 모델 없음 | MTTD·MTTR·오탐률 같은 SOC 지표 | 탐지 룰·사건 관리가 단계 2(`clips_event` 예약만) | 단계 2 | – |
| **G10** | 국가 → 지도 경계 데이터 | D8 세계 지도 | 화면에 지도 도형이 없다 | 오픈 라이선스 지도 도형 추가(라이선스 확인) 또는 1차는 표만 | J |

---

## 6. 우선순위

> 쉬운 요약: 1차는 **지금 데이터로 바로 되는 것**과 **DDoS 트래픽(사용자 최우선)을 위한 공백 G1·G3 메우기**를 함께 간다.

### 6.1 PoC 1차 — 위젯 15개

| 순서 | 화면 | 위젯 | 데이터 | 이유 |
|---|---|---|---|---|
| 1 | Dashboard | D1 차단, D2 위협 탐지, D3 고위험, D4 DDoS 공격 (타일 4) | 있음(stats) | 빈 대시보드를 바로 채운다 |
| 2 | Dashboard | D5 이벤트 추이 | 있음 | 언제 늘었나 |
| 3 | Dashboard | D7 상위 공격 | 있음(threat) | |
| 4 | Dashboard | D8 상위 출발지 국가(표, 지도는 2차) | 있음 | |
| 5 | Monitor › Firewall | M-FW1 허용/차단 추이 | 있음 | 사용자 요구(방화벽 = 허용/차단) |
| 6 | Monitor › Firewall | M-FW3 상위 차단 출발지 | 원본 | |
| 7 | Monitor › Firewall | M-FW6 존 간 흐름 | 원본 | 존 필드가 traffic에 있다 |
| 8 | Monitor › IPS | M-IPS1 탐지 추이(차단·탐지만) | 있음 | 사용자 요구(IPS = 공격/탐지) |
| 9 | Monitor › IPS | M-IPS3 상위 공격명 | 있음 | |
| 10 | Monitor › IPS | M-IPS6 고위험 탐지 흐름 | 검색 | |
| 11 | Monitor › DDoS | M-DD1 공격 타임라인 | 원본 2회(G3 전) | 사용자 요구 |
| 12 | Monitor › DDoS | M-DD2 진행 중 공격 표 | 원본 | |
| 13 | Monitor › DDoS | M-DD3 공격 유형 분포 | 있음 | |
| 14 | Monitor › DDoS | M-DD5 인/아웃바운드 × 프로토콜 트래픽 | **G1 필요** | 사용자 요구 — 1차에 공백을 메운다 |
| 15 | Monitor › DDoS | M-DD6 존별 트래픽 | **G1 필요** | 사용자 요구 |

1차에 함께 할 기반: 콘텐츠 팩 형식(§4.6) spec, G1(DDoS 브리지 포트·물리 포트·시스템 상태 3개 모듈부터), G3(`min`·`max`).
G1이 늦어지면 14·15는 "데이터 없음 — 카운터 로그 저장 필요" 상태로 먼저 자리를 잡는다.

### 6.2 그다음 순서

| 단계 | 내용 |
|---|---|
| 2차 | A-T1 대상 조사, A-DD1 공격 상세, A-IPS1 차단 vs 탐지만, M-DD7 통과 vs 차단, M-DD8 임계값, M-FW2·4·5, M-IPS2·4·5·7, D6·D9·D10·D11·D12, G2(방향), G4(탐지 로그 존·공격 ID) |
| 3차 | Report R-D1·R-W1~W4·R-M1~M2(화면), A-DD3 공격 이력, A-X1, 방화벽·IPS 카운터(G1 나머지 모듈) 위젯 M-FW8·M-IPS8, D8 지도(G10) |
| 단계 2 | 정책 위생(G5), VPN·감사·ATP·EPP 화면(G6), 사건·SOC 지표(G9), 보고서 예약·PDF, 사용자 위젯 편집 |

### 6.3 작업 후보 (확정 뒤 작업 문서가 된다)

| 후보 | 흐름 | 내용 |
|---|---|---|
| S-content | spec | 콘텐츠 팩 형식(widgets·boards), `/api/v1/content/*` 경로, IR `min`·`max`·`avg` |
| A-counter | A | `metrics` 카테고리 확장 + DDoS 카운터 모듈 매핑(SC-Q2 결정에 따라) |
| F-counter | F | `log_metrics` 테이블 + 카운터 롤업 |
| A-pack | A | 1차 위젯 15개 콘텐츠 파일 + 생성기 검사 |
| H-content | H | 콘텐츠 API, `min`·`max` 실행(ClickHouse·기준 구현) |
| J-boards | J | Dashboard·Monitor 3화면, 공통 부품(stat·line·stacked_bar·mirror_area·gantt·top_table·matrix) |

---

## 7. 결정 기록

| 날짜 | 결정 | 출처 |
|---|---|---|
| 2026-12-06 | 메뉴: Dashboard·Search·Analysis·Monitor·Report·System. Dashboard·Monitor는 보안 장비 운영자 관점 | J10, [navigation.md](../ui/navigation.md) |
| 2026-12-07 | 겉모습은 J12 색 + J10 셸을 그대로 쓴다 | J12 |
| 2026-12-06 | 장비별 지식은 schema 콘텐츠로만(엔진에 장비 분기 없음) | ADR-0009 |
| 2026-12-07 | 이 문서는 초안 — 구현하지 않는다 | 사용자 요청(조사·초안 먼저) |

---

## 8. 미결정

> 쉬운 요약: 사용자에게 물을 것. 각 질문에 추천안이 있다. "추천대로"라고 답하면 그대로 확정한다.

| 번호 | 질문 | 선택지 | 추천 |
|---|---|---|---|
| SC-Q1 | 위젯·화면 정의를 어디에 두나? | (a) `schema/content/`의 콘텐츠 파일(생성기 검사) (b) 화면 코드에 직접 (c) DB에 저장해 사용자가 편집 | **(a).** 장비 중립(ADR-0009)과 매핑·프리셋과 같은 검사를 받는다. 사용자 편집(c)은 단계 2에 (a) 위에 얹는다 |
| SC-Q2 | 장비 카운터 로그(한 줄에 방향 × 프로토콜 × 결과 칸이 수십 개)를 어떻게 저장하나? | (a) 한 줄을 여러 레코드로 **펼친다**(방향·프로토콜·결과마다 한 행, 칸은 `bytes`·`pkts`) (b) 넓은 카테고리 필드로 그대로(칸마다 컬럼) (c) 장비 칸(`dev.*`)에 두고 원본만 훑는다 | **(a).** 장비마다 칸 이름이 달라도 위젯 하나(`group_by direction, proto`)로 그리고 롤업도 하나다. 대신 매핑에 "펼치기" 변환과 Journal 한 줄 → 여러 레코드 규칙이 필요해 spec 변경이 먼저다. (b)는 장비가 늘 때마다 컬럼이 늘고 위젯이 장비별로 갈린다 |
| SC-Q3 | 장비가 방향(inbound/outbound)을 주지 않을 때 어떻게 정하나? | (a) site별 **내부 대역**(CIDR)을 등록하고 출발지·목적지로 정한다 (b) 장비가 준 값만 쓰고 없으면 unknown (c) 존 이름 규칙(예: "외부" 존) | **(a) + (b):** 장비 값이 있으면 그것, 없으면 내부 대역으로. 내부 대역은 System › Devices의 site 설정에 둔다(수신 설정 후속). 존 이름 규칙(c)은 장비·고객마다 달라 쓰지 않는다 |
| SC-Q4 | 등록된 장비가 없는 장비 유형의 Monitor 화면을 메뉴에 보이나? | (a) 숨김 (b) 흐리게 보이고 "장비 등록" 안내 | **(b).** PoC에서 무엇이 가능한지 보여 주고, 등록으로 이어진다 |
| SC-Q5 | Monitor의 "실시간"을 어디까지로 하나? | (a) 1분 롤업을 10초마다 다시 읽기(수 초~1분 늦음) (b) ingest 지표 스트림으로 초 단위(단계 2 realtime) | **(a)로 1차.** DDoS 트래픽만 5초 목표로 시험하고, 부족하면 (b)를 단계 2에서 |
| SC-Q6 | 화면 하나의 위젯 질의를 묶어 보내는 API가 필요한가? | (a) 위젯마다 `/stats/query` (b) 묶음 실행 `/stats/query:batch` | **(a)로 시작.** 동시 질의 8개 상한(SC-N4) 안이면 충분하다. 측정에서 느리면 (b) |
| SC-Q7 | Analysis 메뉴에 어떤 화면을 직접 두나? | (a) 대상 조사·DDoS 공격 이력 두 개, 나머지는 드릴다운으로만 (b) 모든 분석 화면을 메뉴에 | **(a).** 메뉴를 짧게 두고 분석은 위젯에서 눌러 들어간다 |
| SC-Q8 | 1차 범위에 DDoS 카운터 저장(G1)을 넣나? | (a) 넣는다(M-DD5·DD6 실제 값) (b) 자리만 두고 2차 | **(a).** 사용자가 꼭 원한 내용이 이것이고, 이것 없이는 DDoS 화면이 공격 로그만 보인다 |
| SC-Q9 | 고위험의 기준 | (a) 위험도 사전의 high·critical·fatal(4·5·6, 99 other 제외) (b) 사용자 설정 | **(a)로 시작**, 콘텐츠의 상수로 두어 바꾸기 쉽게 |

---

## 부록 A. 조사 요약 — 업계 화면이 보여 주는 것 (일반화)

> 제품 화면·문구를 옮기지 않고 일반적인 콘텐츠 유형과 이유만 적었다.

| 장비 | 대시보드 | 실시간 | 분석 | 보고 |
|---|---|---|---|---|
| 방화벽 | 허용·차단 추이와 비율, 상위 앱·출발지·목적지·포트·국가, 세션·대역폭, 위험도별 위협, 정책 적중 상위 | 장비·인터페이스·존별 처리량·세션, 자원, 이중화·VPN 상태, 차단 로그 흐름, 로그 끊긴 장비 | 필드 피벗 검색, 정책 사용(적중 수·마지막 적중·N일 미사용 — 이중화 장비는 카운터가 어긋날 수 있어 로그와 대조), 앱 위험, URL·파일 차단, VPN 실패, 호스트 시간축 | 일·주·월 요약, 상위 앱·사용자, 위협 요약, 정책 위생(미사용·가려진·any-any), 감사 |
| IPS | 조치별 탐지 추이, 위험도, 상위 공격자·표적·시그니처, 분류, CVE, 처리량과 탐지 겹쳐 보기 | 위험도·조치별 이벤트 흐름, 센서 처리량·바이패스, 시그니처 갱신 경과 | 시그니처·CVE·공격자·표적 피벗, **차단 vs 탐지만**(조정 후보), 표적별 이력·반복 공격자, 오탐 검토 | 분류·위험도별 상위, 신규 시그니처, 표적 자산, 차단 모드 비율 |
| DDoS | 진행 중·기간 내 공격, 공격 타임라인(시작·끝·지속·최고 bps/pps), 공격 유형 분해, 상위 표적 존·출발 국가, 차단 vs 통과 | **인/아웃바운드 bps·pps(공격·정상 구분)**, 프로토콜별·존별 계열, 기준선·임계값 선, 대상별 방어 상태, bps↔pps 전환, 용량 대비 | 공격 하나 상세(유형·규모·최고치·차단량·상위 출발지·차단한 단계), TCP 플래그·패킷 크기·포트·결과로 다시 나누기, 기준선 비교, 반복 표적·공격자, 요약으로 장기 보관 | 대상별 공격 요약(횟수·총 지속·최고치·유형), 방어 효과(차단율·방어까지 걸린 시간), 빈도·규모 추세, 임계값 조정, 용량 계획 |
| SOC 공통 | 위험도·상태별 사건, 경보 추이·상위 규칙, 영향 자산·사용자, 수집원 상태, ATT&CK 범위 | – | 사건 상세(개체·시간축·관련 경보·원본), 헌팅, 상관 | MTTD·MTTA·MTTR(평균보다 p50·p90), 오탐률, 사건 처리율·적체, 수집원 범위, 규정 준수 보기 |

새로고침 관례(조사 종합, 수치는 출처의 명시값이 아니라 종합): 실시간 트래픽 1~10초, 개요 30~60초, 분석은 요청 시, 보고서 일·주·월, 정책 미사용 판정 창 30·90·180일.

## 부록 B. 출처

검색 결과 요약을 근거로 했고, 위젯 이름·문구는 옮기지 않았다.

1. https://docs.paloaltonetworks.com/pan-os/11-1/pan-os-admin/monitoring/use-the-application-command-center/widget-descriptions
2. https://docs.paloaltonetworks.com/pan-os/9-1/pan-os-admin/monitoring/use-the-application-command-center/acc-tabs
3. https://docs.paloaltonetworks.com/pan-os/11-1/pan-os-admin/monitoring/view-policy-rule-usage
4. https://docs.fortinet.com/document/fortianalyzer/7.0.3/administration-guide/85344
5. https://docs.fortinet.com/document/fortianalyzer/7.4.3/administration-guide/855747
6. https://www.radware.com/blog/ddos-protection/analysis-tools-needed-in-a-ddos-management-solution/
7. https://radware.com/blog/ddos-protection/mastering-on-premises-ddos-defense-a-guide-to-leveraging-analytics-for-peak-performance
8. https://www.masterdc.com/help/radware-defensepro-reports-and-statistics/
9. https://developers.cloudflare.com/magic-transit/analytics/network-analytics
10. https://developers.cloudflare.com/ddos-protection/reference/analytics/
11. https://blog.cloudflare.com/network-analytics-v2-announcement/
12. https://learn.microsoft.com/azure/sentinel/manage-soc-with-incident-metrics
13. https://learn.microsoft.com/azure/sentinel/mitre-coverage
14. https://learn.microsoft.com/azure/sentinel/top-workbooks
15. https://documentation.wazuh.com/current/getting-started/use-cases/regulatory-compliance.html
16. https://www.splunk.com/en_us/blog/learn/security-operations-metrics.html
17. https://www.wiz.io/academy/detection-and-response/soc-metrics
18. https://www.manageengine.com/blog/general/soc-metrics-that-prove-your-security-actually-works.html
19. https://www.fortinet.com/resources/cyberglossary/secops-metrics
20. https://community.checkpoint.com/t5/Management/Use-Check-Point-Compliance-Blade-for-unused-rules-in-Firewall/m-p/120221
21. https://sc1.checkpoint.com/documents/R81/WebAdminGuides/EN/CP_R81_ThreatPrevention_AdminGuide/Topics-TPG/Directly_Targeted_Hosts_Prevented_Attacks.htm
