# 보안 콘텐츠 명세 (security-content)

| 항목 | 값 |
|---|---|
| 상태 | **확정 v1** (2026-12-09) — §1~§7 전부 확정. §8의 질문 SC-Q10(카운터 합계 행 규칙)은 **2026-12-26 닫았다 — (a) 확정(위임)**: S7이 lead 잠정 (a)로 계약에 적용한 뒤 콘텐츠·보고서가 이 규칙으로 구현돼 있어 그대로 확정한다(사용자가 (b)·(c)를 원하면 다시 연다 — ingest 규칙 한 줄만 바뀐다). 2026-12-09 S8·A14: CT-Q1·SC-R8은 공격 단위 행(IR 원천 `attacks`, `attack_state`)으로 정해 콘텐츠에 적용했다(§7) · **v1.2 개정 (2026-12-21)** — MVP 목표 v2·점검 결정(G7~G9, MG-D2·D7)에 맞춰 보고서 범위·롤업 규칙·값 누르기·화면 질문·콘텐츠 갱신 방식을 고쳤다(SC-D10~D14) |
| 판 이력 | 초안 v0 (2026-12-07, 조사·명세 작업자) → **v1 (2026-12-09)**: SC-Q1~Q9 추천대로 결정(SC-D1~D9), §5 공백을 "로그 정의 매핑으로 닫히는 것 / 실제 엔진·계약 작업"으로 다시 가름, §6 순서·작업 ID 확정 → **v1.1 (2026-12-09)**: 보안 콘텐츠 v2([security-content-v2.md](security-content-v2.md) 확정 v1)가 정보 구조·누르기 규칙 넷을 바꿨다 — SC-R3·SC-R5·SC-D4·SC-D7, §4.7(각 자리에 "→ v2" 표시). 나머지 v1 내용은 그대로 → **v1.2 (2026-12-21)**: SC-R6(보고서 예약·PDF·Excel = MVP), SC-N1(롤업 우선·없으면 원본), SC-R5(값 누르기 G7), 새 SC-R11(화면 질문 한 줄)·SC-R12(장비 유형 콘텐츠 = 업그레이드), R-M3·단계 2 항목 "MVP 밖" 표시 |
| 접두어 | `SC` (기능 `SC-R*`, 비기능 `SC-N*`, 미결정 `SC-Q*`, 결정 `SC-D*`) |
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
| SC-R3 | **Monitor**에 장비 유형별 화면을 둔다: Firewall, IPS, DDoS(+ 기존 Devices·System). DDoS 화면은 **공격 타임라인, 프로토콜별·존별 트래픽, 인바운드·아웃바운드 구분**을 반드시 둔다. §4.3 **→ v2에서 바뀜 (SC2-D15·D16, 2026-12-09):** 유형별 하위 메뉴 대신 Monitor › 보안 관제 **화면 하나 + 탭**(첫 탭 통합, 그다음 장비 유형). 화면에 둘 위젯(DDoS 타임라인·프로토콜·존·방향)은 그대로 DDoS 탭에 둔다 |
| SC-R4 | 장비 유형별 화면은 **장비 고르개**(그 유형의 장비 전체 / 한 대)를 가진다. 장비 목록은 장비 대장에서 온다 |
| SC-R5 | 모든 위젯의 행·막대·점은 **드릴다운**된다: 고른 값을 필터로 더해 Analysis 화면 또는 Search(`#/search?s=`)로 간다. 드릴다운 대상은 위젯 정의에 적는다(코드에 적지 않는다) **→ v2에서 바뀜 (SC2-D19~D21, 2026-12-09):** 누르면 다른 화면으로 가지 않고 **그 화면을 그 값으로 거른다**(필터 알약 + 되돌리기). 빼기·옆 패널 상세·검색·새 탭은 메뉴, 개체 상세는 옆 패널. 이동은 사용자가 고른 동작에서만. 드릴 대상을 위젯 정의에 적는 규칙은 그대로(동작 목록 `actions`) **v1.2(MVP): 값을 눌렀을 때 기본 동작은 개체 값(IP·사용자·도메인·공격명) = 옆 패널, 범주 값(장비 유형·심각도·국가) = 거르기. 칸 구분은 화면 시안에서 확정(SC-D12).** |
| SC-R6 | **Report**는 일·주·월 정기 보고서의 내용 목록(§4.5)을 가진다. 1차는 화면에서 기간을 골라 보는 "보고서 화면"이다. **v1.2: 예약·메일 전달·PDF·Excel 파일·생성 이력은 MVP 범위다**(MG RP-G2·G3, MG-D7) — 만드는 순서는 재설계 ⑦. 예전 문구 "예약·PDF는 단계 2"는 대체됐다(SC-D10) |
| SC-R7 | 장비의 **카운터 로그**(인터페이스·존·프로토콜별 바이트·패킷·차단량, 장비 자원)를 저장하고 집계할 수 있어야 한다. 장비는 이미 보내고 로그 정의(log-schema.json)에도 있으나 매핑·저장하지 않는다(§5 공백 G1). 한 줄의 넓은 카운터는 여러 레코드로 펼친다(SC-D2) |
| SC-R8 | DDoS 공격은 `attack_id`로 시작·종료를 이어 **공격 단위 한 행**(시작·끝·지속·존·최고치·유형)으로 볼 수 있어야 한다. → F11 공격 상태 표 + IR 원천 `attacks`(S8)로 충족, 콘텐츠 적용 A14. 최고치(`attack_peak_rate`)는 아직 비어 있다(A14 남은 문제) |
| SC-R9 | 위젯·화면 정의는 **스키마 콘텐츠(콘텐츠 팩)**로 둔다. 장비 유형별 화면의 차이는 팩이 표현한다(§6, ADR-0009) |
| SC-R10 | 사용자가 위젯의 기간·장비·site를 바꾸면 그 화면의 모든 위젯이 같은 조건을 쓴다(화면 단위 공통 필터). 조건은 주소(`?`)에 남는다 |
| SC-R11 | **화면마다 "이 화면이 답하는 질문"을 제목 아래 한 줄로 늘 보인다**(ⓘ 뒤에 숨기지 않는다). 긴 설명·도움말만 ⓘ에 남긴다. 한 줄 문구는 위젯·화면 콘텐츠가 가진다 | MG AN-K1, 결정 G8(SC-D13). J5·J6의 "도움말은 ⓘ 뒤" 결정을 이 한 줄에 한해 바꾼다 |
| SC-R12 | **새 장비 유형 콘텐츠(화면·위젯·사전)는 제품 업그레이드(재배포)로 넣어도 된다.** 실행 중 콘텐츠 팩 설치는 다음 단계다. 대신 서버 코드에 박힌 상수 — **공격 단위의 원천(`attacks` 등)과 개체 종류** — 는 콘텐츠로 옮긴다(ADR-0009) | MG AN-K3, 결정 G9(SC-D14). 점검 C §7.2 |

### 3.2 비기능 요구사항

| 번호 | 요구사항 |
|---|---|
| SC-N1 | Dashboard·Monitor 위젯은 **롤업을 우선 쓰고, 원본으로 기준 응답 시간을 맞출 수 있으면 롤업을 만들지 않는다**(MG PA-1, SC-D11). 롤업마다 "원본으로는 왜 안 되는가" 근거를 적는다(점검 a-datapath §4.2). 예전 문구: "통계와 대시보드는 롤업만"(architecture.md §5.1) 원본을 훑는 위젯은 Analysis·Report에만 두고, 위젯 정의에 "원본"이라고 표시한다 |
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
| ATP(지능형 위협 대응) | 악성 판정 파일이 몇 개, 어떤 감염 경로(웹·메일), 어느 호스트가 받았나? | `file_malware` 카테고리 정의됨, 로그 정의에 탐지 로그(`1001`)·`vmCallback` 있음, 매핑 없음(G6) |
| EPP(엔드포인트) | 감염·격리된 PC, 상위 악성코드, 에이전트가 살아 있나? | 로그 정의에 `eppV3Malware`·`eppAgentStatus` 있음, 매핑 없음(G6) |
| SYSTEM(관리·감사) | 누가 언제 무엇을 바꿨나, 관리자 로그인 실패 | `system` 카테고리 정의됨, 로그 정의에 `system_admin`(2301)·`9010` 있음, 매핑 없음(G6) |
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

공통: 기본 기간 지난 1시간, 간격 1분(`rollup_stats_1m`·`rollup_threat_1m`), 화면 위 장비 고르개(SC-R4). "실시간"은 수신→저장→롤업 지연(Ingestion › Status의 p95, 수 초) 만큼 늦다 — 그 값을 화면 구석에 "데이터 기준 시각"으로 보인다(SC-D5: 1분 롤업을 10초마다).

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
| M-DD5 | **인바운드 / 아웃바운드 트래픽 (프로토콜별)** | 들어오고 나가는 양이 프로토콜별로 얼마 | 카운터: 방향 × 프로토콜(TCP·UDP·ICMP·ICMPv6·기타) × bps·pps | `–` **공백 G1**(카운터 로그 미저장). 메운 뒤: `time_series(1m, group_by stat_direction, proto)` + `sum(bytes)` → bps, 필터 `summary = true AND stat_ip_version = all` + 모듈 `bridgePort`(3014) 하나(S8 규칙, spec/ir 예제 q14, A14 콘텐츠 `scope.module`) | 위·아래 거울 영역 차트(위 = 인바운드, 아래 = 아웃바운드, 색 = 프로토콜), bps↔pps 전환 | 5~10초 | 구간 → A-DD2 |
| M-DD6 | **존별 트래픽 (인·아웃바운드)** | 어느 존으로 얼마 | 카운터: 존 × 방향 × bps·pps | `–` 공백 G1. 메운 뒤 `group_by(stat_zone, stat_direction)`, 필터 `summary = false`(S7) | 존별 작은 거울 차트 묶음(small multiples) | 10초 | A-DD2(존) |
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

> 쉬운 요약: 정해진 기간(일·주·월)을 이전 기간과 비교하는 읽기 전용 보고서. 1차는 화면. **MVP는 예약·PDF·Excel도 한다(v1.2).** 1h·1d 롤업은 우선 쓰되 원본으로 되면 롤업을 두지 않는다(SC-N1).

| ID | 보고서 / 절 | 답하는 질문 | 쓰는 필드 | 집계 (IR / 롤업) | 시각화 | 주기 | 드릴다운 |
|---|---|---|---|---|---|---|---|
| R-D1 | 일일 보안 요약 | 어제 무슨 일이 | D1~D8과 같다 | 같은 질의, `1h` 롤업 | 타일 + 추이 + 상위 표, 전날 대비 | 일 | Dashboard(그 날짜) |
| R-W1 | 주간: 건수·추이 | 이번 주가 지난주보다 나쁜가 | `category`, `action`, `severity` | `time_series(1d)` / stats_1d | 막대(이번 주·지난주 겹침) | 주 | – |
| R-W2 | 주간: 상위 공격·공격자·국가·표적 | 무엇이 반복되나 | `signature`, `src_country`, `src_ip`, `dst_ip` | `top_n` / threat_1d(+ IP는 원본) | 표 + 지난주 순위 변화(↑↓·신규) | 주 | A-IPS2, A-T1 |
| R-W3 | 주간: DDoS 공격 목록 | 몇 번, 어디에, 얼마나 컸나 | 공격 단위 행(SC-R8) | G3 해소 뒤 IR | 표(존·유형·시작·지속·최고치) + 합계 | 주 | A-DD1 |
| R-W4 | 주간: 장비 가용성 | 로그가 끊긴 장비·시간 | `rollup_device_types_1d`, 장비 상태 이력 | `group_by(device_id)` 일별 건수 / device_types_1d. 끊긴 시간은 수신 상태 이력 필요(공백 G7) | 장비 × 일 히트맵(0인 날 강조) | 주 | Monitor › Devices |
| R-M1 | 월간: 추세 | 석 달 추세 | 위와 같음 | `time_series(1d)` / stats_1d | 선 | 월 | – |
| R-M2 | 월간: DDoS 통계 | 공격 수·총 지속·최대 규모·유형 비중 | 공격 단위 행 | 같음 | 표 + 도넛 | 월 | A-DD3 |
| R-M3 | **(MVP 밖)** 월간: 정책 위생 | 안 쓰는 정책 | 정책 대장 + 적중 | `–` 공백 G5 | 표 | 월 | A-FW1 |

### 4.6 위젯 정의를 콘텐츠로 (장비 중립성, ADR-0009)

> 쉬운 요약: "DDoS 화면에는 공격 타임라인이 있다" 같은 장비별 지식을 코드가 아니라 **스키마 콘텐츠 파일**로 둔다.
> 화면과 server는 파일을 읽어 그리기만 한다. 새 장비 유형이 생기면 파일만 더한다.

구조 (위치는 SC-D1로 확정, 파일 형식은 spec PR S6에서 확정):

```
schema/content/                         (위치 확정 SC-D1, A 흐름 소유)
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
2. **화면 메뉴도 콘텐츠에서:** Monitor 아래 Firewall·IPS·DDoS 메뉴는 `boards/*`의 `menu`에서 만든다. 등록된 장비가 하나도 없는 장비 유형의 화면은 메뉴에 흐리게 보이고 "장비 등록" 안내를 둔다(SC-D4). **→ v2 (SC2-D15·D16):** 메뉴가 아니라 보안 관제 화면의 탭으로 만들고, 장비가 없는 유형은 탭을 숨기고 탭 줄 끝 "＋ 다른 장비 유형"으로 안내한다.
3. **필드 이름은 스키마 이름만:** 위젯은 공통·카테고리 필드(`action`, `zone` …)를 쓴다. 장비 칸(`dev.*`)을 쓰는 위젯은 `scope`에 `module_id`를 반드시 적는다(그 칸이 그 모듈에만 있으므로). 생성기가 이름·타입을 검사한다(없는 필드면 빌드 실패) — 매핑·프리셋과 같은 방식.
4. **사용자 정의 장비 유형**(코드 1000+)은 공통 위젯(Dashboard)만 받는다. 자기 화면은 사용자가 위젯을 고르는 단계 2 기능이다.
5. **번역·문구는 화면 쪽:** 콘텐츠는 `title`·`question` 기본 문구만 가진다.

API 초안(경로와 동작만, 본문은 spec PR — AGENTS.md §5.4)

| 경로 | 동작 |
|---|---|
| `GET /api/v1/content/boards?menu=monitor` | 메뉴에 놓일 화면 목록(지금 테넌트에 등록된 장비 유형 기준으로 표시 여부 포함) |
| `GET /api/v1/content/boards/{id}` | 화면 하나의 위젯 배치와 위젯 정의(이미 펼친 것) |
| `POST /api/v1/stats/query` | (있음) 위젯 질의 실행. 여러 위젯을 한 번에 보내는 묶음 실행은 두지 않는다(SC-D6 — 측정에서 느리면 그때 더한다) |

### 4.7 화면 연결

> **→ v2에서 바뀜 (2026-12-09):** 아래 표의 Monitor·Dashboard·Analysis 메뉴는 [security-content-v2.md](security-content-v2.md) SC2-D15~D18과 [navigation.md](../ui/navigation.md) §1이 대신한다 — Monitor › 보안 관제(탭) · Devices · System, Dashboard 장비 유형 고르개, Analysis 조사(개체 중심). 표는 v1 기록으로 남긴다.

| 메뉴 | 지금 | 이 명세 뒤 |
|---|---|---|
| Dashboard › Overview | 빈 상태 | §4.2 (D1~D12) |
| Monitor | Devices, System | + Firewall, IPS, DDoS (§4.3). 메뉴 순서: Devices · Firewall · IPS · DDoS · System |
| Analysis | Statistics | + 대상 조사, 공격 상세(A-DD1), 정책 사용 등 §4.4. 메뉴에 나오는 것은 "대상 조사"·"DDoS 공격 이력"이고 나머지는 드릴다운으로만 연다(SC-D7) |
| Report | 빈 상태 | §4.5 보고서 화면(일·주·월) |
| 겉모습 | J12 색, J10 셸·메뉴 | 그대로. 차트 색은 J12 차트 검사 값을 쓴다. 위험도 색은 사전 순서(낮음→높음) 고정 |

---

## 5. 현재 구현과의 차이 (데이터 공백)

> 쉬운 요약: 빈 칸 대부분은 **데이터가 없어서가 아니라 아직 매핑하지 않아서**다. 장비 로그 정의(`log-schema.json`)에는 130개
> 모듈의 칸 이름과 예시값이 다 있는데, 매핑한 것은 7개뿐이다. 매핑을 더하고 loggen으로 예시 로그를 만들면 장비 없이도
> 화면을 채울 수 있다. 다만 "한 줄에 칸 수십 개"인 트래픽 통계를 여러 줄로 펼치는 규칙, `min`·`max`·`avg` 집계,
> 내부 대역 설정 같은 몇 가지는 **엔진·계약을 실제로 고쳐야** 한다(§5.2 표의 "닫는 방법").

### 5.1 지금 있는 것

| 항목 | 내용 | 근거 |
|---|---|---|
| 로그 정의 | **130개 모듈** — SYSTEM 5, IPS 13, DDOS 55, NGFW 44, ATP 9, EPP 4. 모듈마다 칸 이름·타입·설명·**예시값**이 있다 | [log-schema.json](../../schema/log-schema.json) |
| 매핑된 모듈 7개 | `traffic_allow`·`traffic_deny`(traffic), `security_ips`·`dpxIps`·`Aips_Event`(threat), `Attack_Start`·`Attack_End`(ddos) | [registry.json](../../schema/registry.json) `poc_modules` |
| 공통 필드 | `action`(allow·deny·detect·quarantine·reset·rate_limit·redirect·unknown), `severity` 0~6, `src/dst_ip·port·country`, `proto`, `rule`, `bytes`, `pkts`, `device_type`, `device_id`, `site_id` | common-fields.json |
| traffic | `policy`, `src_zone`, `dst_zone`, `src_iface`, `dst_iface`, `app`, `service`, NAT, `session_state`, `duration_s`, `tx/rx_bytes·pkts` | categories.json |
| threat | `signature`, `signature_id`, `threat_category`, `direction`, `profile`, `detect_pkts·bytes`, `url` | 같음 |
| ddos | `attack_id`, `attack_phase`, `zone`, `rate`, `threshold_pkts·bytes` | 같음 |
| 필드만 있는 카테고리 | `auth_vpn`(user_name·status_detail·tunnel_name …), `file_malware`(파일 이름·해시·악성코드 이름), `system`(entity·event_message), `metrics`(`cpu_usage`·`memory_usage`·`disk_usage`·`session_count`·`interface_name` 5개) — 매핑·원본 테이블 없음 | 같음, storage.properties `table.categories = traffic, threat, ddos` |
| 매핑 변환 | 닫힌 목록 5개: `copy`·`const`·`dict`·`time`·`sum`. 한 줄 → 여러 레코드 변환은 없다 | [transforms.json](../../schema/model/transforms.json) |
| 롤업 | `stats`(category·device_type·device_id·module_id·action·severity·proto·src/dst_country, 합: bytes·pkts, 고유: src/dst_ip) 1m·1h·1d / `threat`(+ signature·threat_category·direction) 1m·1h·1d / `device_types` 1d | [storage.properties](../../schema/ddl/clickhouse/storage.properties) |
| IR v0 | `count`·`distinct_count`·`top_n`·`time_series`(계열 차원 ≤2)·`group_by`(차원 ≤4), 지표 `count`·`distinct_count`·`sum` | [spec/ir](../../spec/ir/README.md) |
| 예시 로그 생성 | loggen(B3)이 log-schema의 **어느 모듈이든** 예시값으로 줄을 만든다(내장 템플릿, 웹에서 복제·편집). 이름에 `bytes`·`pkts`·`count`·`duration`·`rate`가 든 칸만 난수로 흔들고 나머지는 예시값 그대로다 | `tools/internal/gen/builtin.go`, `plan.go` `counterKeywords` |

### 5.2 공백과 닫는 방법

> 쉬운 요약: 10개 공백 중 **G4·G6은 매핑만**, **G1·G2·G5·G7은 매핑 + 엔진 작업 하나씩**, **G3·G8·G9·G10은 매핑과 무관한 실제 작업**이다.

닫는 방법 표기: **매핑** = 로그 정의 모듈을 매핑(+ 카테고리 필드·원본 테이블 목록 한 줄) + loggen 예시 로그로 채움. **엔진·계약** = spec 변경과 엔진 코드가 필요.

| # | 공백 | 못 만드는 콘텐츠 | 닫는 방법 | 무엇이 남나 | 작업 |
|---|---|---|---|---|---|
| **G1** | 카운터(주기 통계) 로그 미저장 | M-DD5~DD7·DD9, M-FW8, M-IPS8, A-DD2 | **매핑 + 엔진·계약 하나.** 데이터는 로그 정의에 다 있다(§5.3 표). 자원 사용률 모듈은 지금 변환(`copy`)만으로 `metrics` 필드에 들어간다. 트래픽 카운터는 SC-D2(펼치기)라 **매핑 변환 `expand` + 한 줄 → 여러 레코드 규칙**이 spec에 먼저 있어야 한다 | ① spec: `expand` 변환·Journal 규칙·`metrics` 필드 확장(S7) ② ingest 펼치기 구현(D5) ③ `metrics` 원본 테이블 + `counter` 롤업(F11) | S7 → A11·D5 → F11 |
| **G2** | 트래픽 방향 필드가 일부만 | M-IPS7(방화벽·IPS 이벤트), 방화벽 인/아웃바운드 | **일부 매핑, 나머지 엔진.** DDoS: `dpxIps.direction`은 이미 매핑(0·1·2 코드표), `bridgePort`는 칸 이름 자체가 `in_`·`out_`이라 펼치기에서 방향이 정해진다. IPS: `Aips_Event.pkt_dir`(예시 `EI`)·`Aips_Securityzone.pkt_dir`(설명 "EI / IE", 예시는 `Inbound` — **서로 어긋남**)은 사전 하나로 매핑할 수 있다 — EI=외부→내부=inbound, IE=내부→외부=outbound는 **추정**이라 어플라이언스에서 확인. 방화벽: traffic 로그의 `direction`은 국가 정책 방향이라 쓸 수 없다(direction.json known_gaps) → SC-D3(내부 대역) | ① 사전 `aips_pkt_dir` + 매핑(A12, 추정 표시) ② **site별 내부 대역(CIDR) 설정**과 ingest에서 방향을 채우는 단계 — 수신 설정 명세(ingest-config) v2에 먼저 적는다(엔진) | A12, 그다음 IC v2 → D·H |
| **G3** | IR에 `min`·`max`·`avg` 없음 | 공격 시작·끝·지속(M-DD1, A-DD3, R-W3), 최고 bps·pps(M-DD8), 자원 최대값 | **엔진·계약.** 매핑으로 닫히지 않는다. 참고: `NMS_Performance_Data`가 `cpu_max`·`cpu_avg`·`mem_max`·`mem_avg`를 장비가 계산해 보내므로 자원 최고치 일부는 매핑만으로 보인다. 평균은 v0의 `sum`÷`count`로 화면이 계산할 수 있다 | IR v0에 `min`·`max`·`avg`(S7), ClickHouse·기준 구현 실행(H14), 롤업에 `max` 상태(F11). Lucene 엔진 비교를 이어 가면 G 흐름도 같은 확장 | S7 → H14·F11 |
| **G4** | 존·공격 ID가 탐지 로그에서 장비 칸 | M-DD4 존별 탐지, A-DD1 공격 ↔ 탐지 잇기 | **매핑만.** `dpxIps`의 `zone_name`·`attack_id`·`attack_rate`·`threshold_packets`·`threshold_bytes`가 지금 `dev.*`로 남는다(카테고리 threat). threat 카테고리에 `zone`·`attack_id`를 더하고 매핑을 고친다. 롤업 `threat`에 `zone` 차원 한 줄. 주의: `dpxIps.zone_name` 예시값이 `Signature-based_Protection_Allow_ddos`라 존 이름이 아니라 규칙 이름처럼 보인다 — 어플라이언스에서 확인 | 카테고리 필드 2개 + 매핑 수정 + storage.properties 차원 | A12, F11(차원) |
| **G5** | 정책 대장·적중 카운터 없음 | 안 쓰는 정책(A-FW1, R-M3) | **일부 매핑.** `stat_policy_traffic`(2504)은 정책별 1분 `hit_count`·rx/tx bytes·pkts를 보낸다 → "적중 수·트래픽 상위 정책", "마지막 적중"(G3 `max(event_time)` 뒤)은 매핑으로 된다. `stat_hitcount`(2512)는 로그 정의에 **"미전송 로그"**로 적혀 있고 예시값도 0/13이라 쓸 수 없다. **한 번도 적중하지 않은 정책**은 정책 목록이 있어야 해서 여전히 단계 2(장비 커넥터, ADR-0004) | 정책 대장 | A(G1 묶음에 `stat_policy_traffic`), 단계 2 |
| **G6** | VPN·관리·ATP·EPP 매핑 없음 | VPN 인증 실패, 관리자 감사, 악성 파일·감염 PC | **매핑만.** 카테고리 필드는 있다(`auth_vpn`·`system`·`file_malware`). 모듈: VPN `ssl_vpn_authentication`(2402, `login_state` 2=인증 실패, `account_locked`)·`ssl_vpn_connection`(2403)·`ipsec_vpn_state`(2401)·`ssl_vpn_event`(2405), 관리 `system_admin`(2301 — `action`은 메시지 번호라 문장은 `description`), ATP `1001`·`vmCallback`, EPP `eppV3Malware`·`eppAgentStatus`. 원본 테이블은 storage.properties `table.categories`에 카테고리를 더하는 한 줄 + DDL 생성 | 예시값 없는 모듈: `ssl_vpn_event` 0/14 → loggen 템플릿에 손으로 값. `ssl_vpn_authentication`은 유형이 status라 인증 **사건**이 아니라 계정 상태 목록일 수 있다(**추정**) — 어플라이언스에서 확인 | A(A7 묶음), F(테이블 줄) |
| **G7** | 수신 상태 이력 없음 | R-W4 "끊긴 시간" | **매핑 + 엔진.** 주기 상태 모듈(`dpxStatus`·`stat_monitor`·`Aips_System_Monitor`)을 매핑하면 장비마다 일정 간격의 "살아 있음" 신호가 생긴다. 그래도 "신호가 없던 구간"을 세는 계산은 IR v0에 없다 | 장비별 1분 건수 0인 구간 계산(서버) | H(3차) |
| **G8** | 롤업에 IP·포트·정책·존·앱 차원 없음 | D9, M-FW3~7, M-IPS4·5가 원본을 훑는다 | **엔진(측정 먼저).** 매핑과 무관. 1차는 원본으로 가고 느리면 `traffic` 롤업 추가 | 측정 | F, I |
| **G9** | 사건(incident)·처리 시간 모델 없음 | MTTD·MTTR·오탐률 | **엔진(단계 2).** 탐지 룰·사건 관리(`clips_event` 예약만) | 단계 2 | – |
| **G10** | 국가 → 지도 경계 데이터 | D8 세계 지도 | **화면 자원.** 오픈 라이선스 지도 도형(라이선스 확인). 1차는 표만 | 지도 도형 | J(3차) |

### 5.3 카운터·상태 모듈 → 위젯 (G1 상세)

> 쉬운 요약: 어느 로그의 어느 칸이 어느 위젯의 숫자가 되는지. 칸 이름은 `log-schema.json`에서 확인했다.

| 모듈 (logId, 장비) | 한 줄에 든 것 | 답하는 위젯 | 펼치기(SC-D2) |
|---|---|---|---|
| `bridgePort` (3014, DDOS) | `zone_name`, `nif_name`, `delta_time`, `{in,out}_{rx,tx,drop}_{tcp,udp,icmp,icmpv6,etc,total}_{bytes,pkts}` 72칸, `zone_type`, `summary_type` | **M-DD5**(방향 × 프로토콜 bps·pps), **M-DD6**(존 × 방향), **M-DD7**(rx = 받음, tx = 내보냄 = 통과, drop = 차단 — 뜻은 칸 설명 "인바운드 RX bytes tcp"에서 **추정**), A-DD2 | 줄 하나 → 방향 2 × 결과 3 × 프로토콜 5 = **30 레코드**(각 `bytes`·`pkts`). `*_total_*`은 합이라 펼치지 않는다(이중 집계 방지) |
| `physicalPort` (3013, DDOS) | 포트별 `nif_status`(링크), `speed`(Mbps), `rx/tx_{total_bytes,total_pkts,drop_pkts,error_pkts,jumbo_pkts}`, `delta_time` | M-DD9 옆 포트 상태(링크 끊김·오류·회선 용량 대비 사용률 → M-DD8 "용량 대비") | 결과(rx·tx) 2 레코드 + 상태 칸은 `copy` |
| `dpxStatus` (3011, DDOS) | `cpu`·`memory`·`hdd`(%), `session`, `in_data`·`out_data`(bps), `in_pkt`·`out_pkt`(pps), `dp0_core`·`dp1_core`·`cp_core`, 온도·전원·팬 | **M-DD9** 장비 자원, M-DD5 전체 합계선(프로토콜 없이 인/아웃 bps) | 펼치지 않는다 — `copy`로 `cpu_usage`·`memory_usage`·`disk_usage`·`session_count` |
| `NMS_Performance_Data` (3501, DDOS) | `cpu_max/avg`, `mem_max/avg`, `hdd_max/avg` | M-DD9 최고치(G3 없이) | `copy` |
| `Threshold-based_Protection_{DDoS,DoS,Anomaly,Scan,DrDoS}_Status` (3400~3480), `GeoIP_Filter_Status`(3300), 그 밖의 `*_Status` | `zone_name`, `attack_id`, `filter_status`(0 꺼짐·1 차단 없음·2 차단 중·3 차단 > 허용), `{drop,allow}_{tcp,udp,icmp,icmpv6,etc,total}_{pkts,bytes}`, `duration` | M-DD7을 **어느 방어 기능이 막았나**로 나눔, A-DD1 "차단한 단계", A-DD2 | 결과 2 × 프로토콜 5 = 10 레코드 |
| `stat_interface` (2503, NGFW) | `interface`, `zone`, `{tcp,udp,icmp,other,total}_{rx,tx}_{bytes,pkts,bps,pps}`, 오류·드롭 | M-FW 인터페이스·존 처리량(새 위젯 후보), FW6 | rx·tx × 프로토콜 4 = 8 레코드(`*_bps`·`*_pps`는 bytes에서 계산되므로 펼치지 않는다). **방향(in/out)이 없고 rx/tx만** 있다 |
| `stat_allow_deny_traffic` (2506, NGFW) | `allow_bytes/pkts`, `deny_bytes/pkts`, `sessions` | M-FW1을 바이트 기준으로(건수 대신 양) | 결과 2 레코드 |
| `stat_system` (2501), `stat_monitor` (2500, NGFW) | `cpu_usage`·`memory_usage`·`disk_usage`·`session_usage` / `cpu`·`mem`·`session`·`total_rx/tx_bps·pps`·VPN 터널 수 | **M-FW8** | `copy` |
| `stat_policy_traffic` (2504, NGFW) | `policy_id`, `policy_name`, `hit_count`(1분), rx/tx bytes·pkts | A-FW1(적중 정책), G5 일부 | 펼치지 않는다(정책 = 한 레코드) |
| `Aips_Interface` (IPS) | `interface`, `proto`(줄마다 하나), `{rx,detect,block,allow,tx}_{pkts,bytes,pps,bps}`, 드롭·초과 | **M-IPS8**(검사 트래픽 대비 탐지) | 결과 5 레코드(프로토콜은 이미 줄마다 하나) |
| `Aips_Securityzone` (IPS) | `szone`, `pkt_dir`, `proto`, `{rx,detect,block,allow}_{pkts,bytes,pps,bps}` | M-IPS7을 존·방향별 양으로, M-IPS8 | 결과 4 레코드 + `pkt_dir` 사전(G2) |
| `rt_interface` (IPS) | `if_id`, `{tcp,udp,icmp,etc,…}_{rx,tx,detect,block}_{by,pk,bp,pp}`, `max_bps`, `max_pps`, `cpu` | M-IPS8 보조, 최고치 | 펼치기 대상이지만 칸 이름이 줄임말(`_by`·`_pk`)이라 패턴이 다르다 — `Aips_Interface`를 먼저 쓴다 |
| `Aips_System_Resource`, `Aips_System_Monitor` (IPS) | `cpu_usage`·`mem_usage`·`disk_usage`·코어별 `cpu0`~`cpu47` / `cpu`·`mem`·`session`·`total_rx/tx_bps·pps` | IPS 장비 자원 | `copy`(코어별은 `dev.*`) |

로그 정의에서 확인한 주의점 (매핑·펼치기 규칙이 처리해야 한다)

| 주의 | 근거 | 처리 |
|---|---|---|
| 칸 이름이 패턴을 벗어난다: `bridgePort`의 `out_drop_icmp6_pkts`(나머지 23칸은 `icmpv6`) | log-schema.json `bridgePort` | `expand`는 이름 패턴 자동 생성이 아니라 **칸마다 명시 목록**을 받는다. 생성기가 목록의 모든 칸이 모듈에 있는지 검사한다(없으면 빌드 실패) |
| `delta_time` 단위: 설명은 둘 다 ms 기준 공식인데 예시는 `bridgePort` `10`, `physicalPort` `10008` | 같음 | 레코드에 `interval_ms`로 담고, bps는 `sum(bytes)×8 ÷ 버킷 초`로 계산한다(구간 길이에 기대지 않는다). 단위는 어플라이언스에서 확인 |
| 합계 행이 개별 행과 함께 온다: `summary_type`(1 = Total Zone·IPv4/IPv6 Total), `zone_type`, `nif_total` | 같음 | 존별 위젯이 합계 행까지 더하면 두 번 센다 → SC-Q10 |
| 값은 **구간 증가량**이다(누적값이 아니다): "bytes, pkts 누적된 시간" = 그 구간 동안 쌓인 양 | `delta_time` 설명 | `sum`으로 집계한다. 누적 카운터였다면 차분이 필요했다 — 어플라이언스에서 확인 |
| 이미 bps·pps로 온 칸(`dpxStatus.in_data`, `*_bps`) | 각 모듈 | 비율은 더하지 않는다. 시계열은 `avg`(G3 전에는 `sum÷count`), 최고치는 `max` |
| 미전송 모듈: `stat_hitcount`(2512), `stat_ssl_tunnel`(2510) | logName "(미전송 로그)" | 매핑하지 않는다 |

### 5.4 PoC 데이터는 loggen으로

> 쉬운 요약: 진짜 장비가 없어도 화면을 채운다. 장비 로그 정의의 예시값으로 loggen이 로그를 만든다. 진짜 장비로 맞는지 보는 것은 어플라이언스 시험에서 한다.

| 항목 | 내용 |
|---|---|
| 지금 되는 것 | loggen(B3)은 log-schema의 130개 모듈 어느 것이든 내장 템플릿으로 줄을 만든다. 위 모듈들은 예시값이 거의 다 있다(`bridgePort` 79/79, `physicalPort` 21/21, `dpxStatus` 29/30, `stat_interface` 54/55, `Aips_Interface` 31/31, `rt_interface` 92/92) |
| 모자란 것 (B5에서 채운다) | ① 카운터 모듈은 **주기**로 와야 한다(장비·존마다 10초에 한 줄) — 지금은 EPS 비율로 섞는다. ② 난수는 이름에 `bytes`·`pkts`가 든 칸만 흔든다 → `*_bps`·`*_pps`·`cpu`·`memory`·`delta_time`, `rt_interface`의 `_by`·`_pk`는 예시값 그대로라 선이 평평하다. ③ 칸끼리 맞지 않는다(drop > rx, total ≠ 합). ④ 공격 구간(`Attack_Start`~`Attack_End`)에 맞춰 카운터가 솟아야 M-DD5~DD8이 의미 있게 보인다. ⑤ 예시값이 없는 모듈(`ssl_vpn_event` 0/14)은 손으로 값 |
| 검증 범위 | 매핑의 **골든 테스트**는 log-schema 예시값으로 만든다(AGENTS.md §6). 진짜 장비 로그로 칸 뜻·단위·방향 코드(§5.2·§5.3의 "추정")를 확인하는 것은 **어플라이언스 시험**에 남긴다 |

---

## 6. 우선순위

> 쉬운 요약: 사용자가 정한 1차 위젯 15개와 순서는 그대로 둔다. 새로 안 사실(카운터는 대부분 매핑)로 **G1 기반을 가장 먼저 시작**하고,
> 자원·방화벽·IPS 카운터 위젯을 2·3차에서 앞당긴다.

### 6.1 PoC 1차 — 위젯 15개 (순서 그대로, SC-D8)

| 순서 | 화면 | 위젯 | 데이터 | 이유 |
|---|---|---|---|---|
| 1 | Dashboard | D1 차단, D2 위협 탐지, D3 고위험, D4 DDoS 공격 (타일 4) | 있음(stats) | 빈 대시보드를 바로 채운다 |
| 2 | Dashboard | D5 이벤트 추이 | 있음 | 언제 늘었나 |
| 3 | Dashboard | D7 상위 공격 | 있음(threat) | |
| 4 | Dashboard | D8 상위 출발지 국가(표, 지도는 3차) | 있음 | |
| 5 | Monitor › Firewall | M-FW1 허용/차단 추이 | 있음 | 사용자 요구(방화벽 = 허용/차단) |
| 6 | Monitor › Firewall | M-FW3 상위 차단 출발지 | 원본 | |
| 7 | Monitor › Firewall | M-FW6 존 간 흐름 | 원본 | 존 필드가 traffic에 있다 |
| 8 | Monitor › IPS | M-IPS1 탐지 추이(차단·탐지만) | 있음 | 사용자 요구(IPS = 공격/탐지) |
| 9 | Monitor › IPS | M-IPS3 상위 공격명 | 있음 | |
| 10 | Monitor › IPS | M-IPS6 고위험 탐지 흐름 | 검색 | |
| 11 | Monitor › DDoS | M-DD1 공격 타임라인 | 원본 2회 → S7·H14 뒤 IR `min`·`max` | 사용자 요구 |
| 12 | Monitor › DDoS | M-DD2 진행 중 공격 표 | 원본 | |
| 13 | Monitor › DDoS | M-DD3 공격 유형 분포 | 있음 | |
| 14 | Monitor › DDoS | M-DD5 인/아웃바운드 × 프로토콜 트래픽 | `bridgePort` 매핑 + 펼치기(G1) | 사용자 요구 — 1차에 공백을 메운다 |
| 15 | Monitor › DDoS | M-DD6 존별 트래픽 | 같음 | 사용자 요구 |

**새 사실로 다시 본 것 (2026-12-09)**

| 질문 | 판단 |
|---|---|
| G1을 1차 안에서 앞당기나? | **예 — 시작 순서만.** 위젯 순서(1~15)는 사용자 확정이라 그대로 두되, G1은 사슬이 가장 길다(S7 → A11·D5 → F11 → J). 그래서 S7·B5를 첫 작업으로 함께 시작한다. 대상 모듈은 `bridgePort` → `physicalPort` → `dpxStatus` 순(사용자 요구 M-DD5·DD6이 `bridgePort` 하나로 답해진다) |
| 1차 범위를 늘리나? | **아니오.** M-DD9(장비 자원)는 `dpxStatus` 매핑이 G1 묶음에 들어가 추가 비용이 거의 없지만, 사용자가 정한 15개를 바꾸지 않고 2차 맨 앞에 둔다 |
| G1이 늦어지면 | 14·15는 "데이터 없음 — 카운터 로그 저장 필요"로 자리를 먼저 잡는다(v0와 같다) |

### 6.2 그다음 순서

| 단계 | 내용 | v0에서 바뀐 것 |
|---|---|---|
| 2차 | **M-DD9 장비 자원**(`dpxStatus`·`NMS_Performance_Data`), **M-DD7 통과 vs 차단**(`bridgePort` + `*_Status`), M-DD8 임계값, A-T1 대상 조사, A-DD1 공격 상세, A-IPS1 차단 vs 탐지만, M-FW2·4·5, M-IPS2·4·5·7, D6·D9·D10·D11·D12, G2 중 매핑 부분(A12), G4(A12), **M-FW8·M-IPS8**(`stat_system`·`stat_monitor`·`Aips_Interface`) | M-DD9·M-FW8·M-IPS8을 3차에서 2차로 — 펼치기 규칙만 생기면 매핑 콘텐츠라서 |
| 3차 | Report R-D1·R-W1~W4·R-M1~M2(화면), A-DD3 공격 이력, A-X1, `stat_interface`·`stat_allow_deny_traffic`·`Aips_Securityzone` 위젯, G6 VPN·관리·ATP·EPP 화면(**매핑만이라 단계 2에서 당김**), G7 가용성, G5 중 적중 정책, D8 지도(G10), 내부 대역 방향(G2 나머지, IC v2 뒤) | G6을 단계 2에서 3차로 |
| 단계 2 | 정책 위생 중 "한 번도 안 쓴 정책"(정책 대장, **MVP 밖**), 사건·SOC 지표(G9, **MVP 밖**), 사용자 위젯 편집. **보고서 예약·PDF는 v1.2에서 MVP로 당겼다(SC-D10)** | |

**2차 콘텐츠 상태 (2026-12-09, A15):** 콘텐츠에 있음 — M-DD7, M-DD8(존별 최고 속도만, 임계값선 없음), M-DD9, A-IPS1(새 화면 `analysis.ips_block_detect`, D2에서 연다), M-FW2(타일 3 — 차단 비율 없음), M-FW4·FW5·FW8, M-IPS2(타일 3 — 차단율 없음)·IPS4·IPS5·IPS7·IPS8(+ IPS 장비 자원), D6·D9·D10·D11. 이미 있던 것: A-T1(A13), A-DD1·D12(A14), G2·G4 매핑(A12). 빠진 부분(비율 타일, 임계값선, D11 숫자 타일, D10 화면별 드릴다운)과 이유는 [A15.md](../plan/tasks/A15.md).

**2차 콘텐츠 상태 (2026-12-09, S10·A16):** 형식(S10)으로 닫고 콘텐츠(A16)에 더함 — M-FW2 차단 비율 타일(`fw.block_ratio`), M-IPS2 차단율 타일(`ips.block_ratio`), M-DD7 차단 비율 선(`ddos.drop_ratio`, 방향별), D11 숫자 타일(`dashboard.disconnected_count`), D10 장비 유형별 Monitor 화면 드릴다운(`routes`). 생성기 V14·V15 검사. 남은 것: 자원 위젯 CPU 80% 기준선(제품 기준 미확정), M-DD8 임계값선(`threshold_*` 단위 미정, A14b), 회선 용량선(CT-Q3), M-DD7 방어 기능별(`*_Status` 매핑) — [A16.md](../plan/tasks/A16.md).

### 6.3 작업 (작업 문서로 만든다)

> 쉬운 요약: 계약(spec)을 먼저 정하고, 매핑·엔진·화면이 그 뒤를 따른다. 화살표는 "끝나야 시작".

| ID | 흐름 | 내용 | 입력(이 명세의 절) | 선행 |
|---|---|---|---|---|
| **S6** | spec | 콘텐츠 팩 형식(`schema/content/widgets`·`boards` JSON Schema, §4.6 칸·규칙), `/api/v1/content/boards`·`/boards/{id}` OpenAPI | §4.6, SC-D1·D4·D6 | – |
| **S7** | spec | ① IR v0에 지표 `min`·`max`·`avg` ② 매핑 변환 `expand`(칸 명시 목록 → 키 필드 + `bytes`·`pkts`)와 **Journal 한 줄 → 여러 레코드 규칙**(연속 offset + `expand_index`·`expand_count`, 원문은 머리 레코드만 — S7에서 정했다) ③ `metrics` 카테고리 필드 확장(`stat_zone`·`stat_direction`·`outcome`·`interval_ms`·`summary`, 인터페이스는 기존 `interface_name`, 기존 `proto`·`bytes`·`pkts`는 공통). 결과: [S7.md](../plan/tasks/S7.md), [spec/journal/expand.md](../../spec/journal/expand.md), [spec/ir/README.md](../../spec/ir/README.md) §3.2 | §5.2 G1·G3, §5.3, SC-D2 | – |
| **B5** | B | loggen 카운터 모듈: 주기 송출, 칸 일관성(drop ≤ rx, total = 합), bps·pps·자원 칸 흔들기, 공격 구간 동조, 예시 없는 모듈 값 | §5.4 | – (S7과 함께 시작) |
| **A12** | A | G4: threat에 `zone`·`attack_id` + `dpxIps` 매핑 수정. G2: `aips_pkt_dir` 사전(추정 표시) + `Aips_Event` 매핑 | §5.2 G2·G4 | – |
| **A11** | A | `metrics` 카테고리 + 카운터 매핑: 1묶음 `bridgePort`·`physicalPort`·`dpxStatus`, 2묶음 `NMS_Performance_Data`·`Threshold-based_*_Status`·`stat_system`·`stat_monitor`·`Aips_Interface`·`Aips_System_*`. 골든 테스트는 예시값 | §5.3 | S7 |
| **A13** | A | 1차 위젯 15개·화면 4개(Dashboard, Monitor Firewall·IPS·DDoS) 콘텐츠 파일 + 생성기 검사 | §4.2·§4.3·§6.1 | S6 (M-DD5·DD6 파일은 A11 뒤) |
| **D5** | D | ingest 매핑 엔진에 `expand` 구현(줄 하나 → 레코드 N개, 배치 안에서 할당 없이) | S7 | S7 |
| **F11** | F | `metrics` 원본 테이블(`table.categories`에 추가, `expand_index` 보관) + `counter` 롤업(차원 device_id·`stat_zone`·`stat_direction`·proto·outcome·`summary`, 합 bytes·pkts, 자원 칸의 `min`·`max` 상태와 `avg`용 합·값 있는 수 — spec/ir/README.md §3.2 3.29) + `threat` 롤업 `zone` 차원. `metrics`는 `stats` 롤업 원천에 넣지 않는다(이벤트 건수에 섞이지 않게) | §5.2 G1·G3·G4 | A11, S7 |
| **H14** | H | 콘텐츠 API(S6) + IR `min`·`max`·`avg` 실행(ClickHouse·기준 구현) | §4.6, G3 | S6, S7 |
| **J14** | J | Dashboard·Monitor Firewall·IPS·DDoS 화면을 콘텐츠 API로 그리기, 공통 부품(stat·line·stacked_bar·mirror_area·gantt·top_table·matrix) | §4.2·§4.3·§4.7 | H14, A13 (부품은 S6 뒤 바로) |
| (이후) | A·F·H·J·I | A7 묶음으로 G6 매핑 + `table.categories`, IC v2(내부 대역) → D·H, G7 가용성(H), G8 측정(I) | §6.2 | 2·3차 |

시작 순서

```
1단: S6 · S7 · B5 · A12          (서로 무관, 동시에)
2단: A11 · D5 (S7 뒤)   A13 · H14 (S6 뒤, H14는 S7도)
3단: F11 (A11 뒤)       J14 (H14·A13 뒤)
→ 1차 15개 위젯 완성. M-DD5·DD6은 F11까지 끝나야 실제 값
```

---

## 7. 결정 기록

| 날짜 | 결정 | 출처 |
|---|---|---|
| 2026-12-06 | 메뉴: Dashboard·Search·Analysis·Monitor·Report·System. Dashboard·Monitor는 보안 장비 운영자 관점 | J10, [navigation.md](../ui/navigation.md) |
| 2026-12-07 | 겉모습은 J12 색 + J10 셸을 그대로 쓴다 | J12 |
| 2026-12-06 | 장비별 지식은 schema 콘텐츠로만(엔진에 장비 분기 없음) | ADR-0009 |
| 2026-12-07 | 이 문서는 초안 — 구현하지 않는다 | 사용자 요청(조사·초안 먼저) |
| 2026-12-09 | **SC-D1** 위젯·화면 정의는 `schema/content/` 콘텐츠 파일에 두고 생성기가 검사한다. 사용자 편집은 단계 2에 그 위에 얹는다 | 사용자 (SC-Q1 추천대로) |
| 2026-12-09 | **SC-D2** 카운터 로그는 한 줄을 여러 레코드로 **펼친다**(방향·프로토콜·결과마다 한 레코드, 값은 `bytes`·`pkts`). 매핑 변환과 Journal 규칙을 spec에서 먼저 정한다(S7) | 사용자 (SC-Q2 (a)) |
| 2026-12-09 | **SC-D3** 방향은 장비 값이 있으면 그것, 없으면 site별 내부 대역(CIDR)으로 정한다. 내부 대역은 System › Devices의 site 설정(수신 설정 후속). 존 이름 규칙은 쓰지 않는다 | 사용자 (SC-Q3 (a)+(b)) |
| 2026-12-09 | **SC-D4** 장비가 없는 장비 유형의 Monitor 화면은 메뉴에 흐리게 보이고 "장비 등록" 안내를 둔다 | 사용자 (SC-Q4 (b)) — **v2에서 대체: SC2-D16**(탭을 숨기고 "＋ 다른 장비 유형") |
| 2026-12-09 | **SC-D5** Monitor "실시간" 1차는 1분 롤업을 10초마다 다시 읽는다. DDoS 트래픽만 5초 목표로 시험, 부족하면 단계 2 realtime | 사용자 (SC-Q5 (a)) |
| 2026-12-09 | **SC-D6** 위젯마다 `/api/v1/stats/query`를 부른다. 묶음 실행은 측정에서 느릴 때만 | 사용자 (SC-Q6 (a)) |
| 2026-12-09 | **SC-D7** Analysis 메뉴에는 대상 조사·DDoS 공격 이력 두 개만, 나머지는 드릴다운으로 | 사용자 (SC-Q7 (a)) — **v2에서 대체: SC2-D18**(Analysis = 조사(IP·존·공격명·공격·장비) · DDoS 공격 이력 · Statistics) |
| 2026-12-09 | **SC-D8** 1차 범위에 DDoS 카운터 저장(G1)을 넣는다(M-DD5·DD6 실제 값) | 사용자 (SC-Q8 (a)) |
| 2026-12-09 | **SC-D9** 고위험 = 위험도 사전 high·critical·fatal(4·5·6, 99 other 제외). 콘텐츠의 상수로 둔다 | 사용자 (SC-Q9 (a)) |
| 2026-12-09 | 공백은 "로그 정의 매핑으로 닫히는 것"과 "엔진·계약 작업"으로 나눈다. 130개 모듈의 정의·예시값이 있으므로 PoC 데이터는 loggen 템플릿으로 만들고, 실제 장비 확인은 어플라이언스 시험에 남긴다 | 사용자 ("로그 정의 내용을 보고 생성해서 사용하면 되지 않나?"), 이 판 §5 |
| 2026-12-09 | 1차 위젯 15개와 순서는 그대로. G1 기반 작업(S7·B5)을 첫 단에 시작하고, M-DD9·M-FW8·M-IPS8은 2차, G6은 3차로 당긴다 | 이 판 §6 |
| 2026-12-09 | **CT-Q1·SC-R8** "진행 중 공격" = 공격 단위 행(IR 원천 `attacks`)의 `attack_state = open`(끝 로그를 못 본 공격). M-DD1·M-DD2·D4 "진행 중 N / 기간 내 M"·D12·A-DD3이 이 원천을 쓰고, 화면 거르기(`row_filter phases = 1`)는 지웠다. A-DD1 공격 상세는 인자 하나(`attack_id`·`threat_attack_id`)로 공격·탐지 로그를 함께 거른다 | lead 결정 (F11 결정 필요 1 (a), A13b 결정 필요 1 (a)) → S8 계약, A14 콘텐츠 |
| 2026-12-09 | **M-DD5·DD6 카운터 규칙** 장비 전체(M-DD5) = `summary = true AND stat_ip_version = all` AND 모듈 `bridgePort`(3014) 하나, 존별(M-DD6) = `summary = false` AND 같은 모듈. 모듈 조건이 없으면 bridgePort·physicalPort 합계가 더해진다 | **lead 잠정** — SC-Q10 (a) 위의 규칙, 사용자 확인 전 (S8 q14, A14 콘텐츠) |
| 2026-12-21 | **SC-D10** 보고서 예약·메일·PDF·Excel·생성 이력은 MVP다. SC-R6·§4.5의 "단계 2"를 대체한다 | MG-D7(RP-G2·G3), 점검 C §7.2 |
| 2026-12-21 | **SC-D11** Dashboard·Monitor는 **롤업 우선, 원본으로 되면 롤업 없음.** 롤업마다 근거를 적는다. "롤업만"을 대체한다 | MG PA-1·MG-D2, 점검 a-datapath §6.2 |
| 2026-12-21 | **SC-D12** 값 누르기: 개체 값 = 옆 패널, 범주 값 = 거르기, 칸 구분은 화면 시안에서 확정(SC-R5의 규칙을 좁힘, SC2-D19와 같이 고침) | G7 (mvp-gap §4), MG CORE-2 |
| 2026-12-21 | **SC-D13** 화면 질문 한 줄을 늘 보이게 한다(SC-R11) | G8, MG AN-K1 |
| 2026-12-21 | **SC-D14** 새 장비 유형 콘텐츠는 업그레이드로 허용, 서버 코드 상수(공격 단위 원천·개체 종류)는 콘텐츠로(SC-R12) | G9, MG AN-K3 |
| 2026-12-26 | **SC-D15** 카운터 합계 행 규칙(SC-Q10)은 (a)로 확정한다 — 합계 행도 저장하고 `summary` 필드로 거른다(위임, 사용자가 원하면 다시 연다) | S7 lead 잠정 → 확정, FX9 |
| 2026-12-21 | **v1.2** MVP 목표 v2에 맞춰 SC-R6·SC-N1·SC-R5를 고치고 SC-R11·R12를 더했다. MVP 밖 표시: R-M3 월간 정책 위생, 사건·SOC 지표(G9) | 점검 C §7.1·§7.2, 사용자 결정 2026-12-21 |
| 2026-12-09 | **v1.1** 보안 콘텐츠 v2 확정으로 SC-R3·SC-R5·SC-D4·SC-D7·§4.7이 바뀌었다(SC2-D15~D21). 각 자리에 "→ v2" 표시 | 사용자 (SC2-Q1~Q21 추천대로) |

---

## 8. 미결정

> 쉬운 요약: v0의 질문 9개는 모두 정해졌다(§7). 이번에 로그 정의를 읽다가 새로 나온 질문 하나만 남았다.

| 번호 | 질문 | 선택지 | 추천 |
|---|---|---|---|
| ~~SC-Q10~~ **SC-D15** | **닫음 (2026-12-26, lead — 사용자 위임): (a)로 확정.** 2026-12-09 S7에서 lead가 잠정 (a)로 적용했고(콘텐츠 규칙은 S8·A14 — §7 "M-DD5·DD6 카운터 규칙") 그 뒤 화면·보고서가 이 규칙으로 구현돼 2주 넘게 쓰였다. 사용자가 다른 안을 원하면 다시 연다. 필드는 `metrics.summary`(bool), 규칙은 [spec/journal/expand.md](../../spec/journal/expand.md) §3.4. (b)·(c)로 바뀌면 ingest 규칙 한 줄만 바뀐다. 카운터 로그의 **합계 행**(`bridgePort` 등의 `summary_type`=1 "Total Zone", `zone_type`, `nif_total`)을 어떻게 다루나? 개별 존 행과 함께 오므로 그냥 더하면 두 번 센다 | (a) 합계 행도 저장하고, 레코드에 `summary`(합계 여부) 필드를 둔다. 존별 위젯은 개별 행만, 전체 위젯은 합계 행만 쓴다(콘텐츠의 `query` 필터) (b) 합계 행을 버리고 전체는 개별 행을 더해 만든다 (c) 개별 행을 버리고 합계 행만 | **(a).** 장비가 계산한 합계가 진짜 값이다(개별 존에 속하지 않는 트래픽도 합계에는 들어갈 수 있다 — **추정**). 필터는 콘텐츠에 적으므로 엔진 분기가 없다. S7에서 필드 이름을 정한다 |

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
