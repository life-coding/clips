# 수신 설정 명세 (ingest-config)

| 항목 | 값 |
|---|---|
| 상태 | **확정 v1** (2026-12-06) — **모든 절 확정.** 사용자: 미결정 Q1~Q14 전부 추천대로, 기본 구조(리스너 = 포트·프로토콜만, 장비 유형·로그 형식은 장비 등록에서, 장비는 리스너에 묶지 않음)도 추천대로 · **v2 개정 (2026-12-21)** — MVP 목표 v2(IN·SY 기준)에 맞춰 "MVP 밖" 표시와 단계 표기·등록 흐름 정리 (§6.4 IC-D16~D20). 구현된 것은 그대로 둔다 |
| 판 이력 | 초안(2026-12-06, lead, PR #130) → **확정 v1**(2026-12-06, 사용자) → v1.1(2026-12-10, S16: 한 로그 유형 안의 여러 형식 — §4.3.1·IC-R21·IC-D15, lead 결정) → **v2 (2026-12-21, S21)**: IC-R16·R17·R18·R21·R11 일부에 "MVP 밖"(구현된 것은 유지), IC-R5 알림은 알람 구현 때 기본 알람으로, IC-N10 단계 2 → MVP, §2.1 등록 흐름 축소 목표, IC-N8은 판정 기준 10초 |
| 구현 작업 | [S5](../plan/tasks/S5.md) spec → [H9](../plan/tasks/H9.md) server · [D4](../plan/tasks/D4.md) ingest → [J11](../plan/tasks/J11.md) web, [H10](../plan/tasks/H10.md) loadgen 제품 빌드 제외 (순서는 §8) |
| 접두어 | `IC` (기능 `IC-R*`, 비기능 `IC-N*`, 결정 `IC-D*` — 초안의 미결정 `IC-Q<n>`이 `IC-D<n>`이 됐다) |
| 틀 | [README.md](README.md) |
| 관련 ADR | [0002 테넌트](../adr/0002-organization-tenant-hierarchy.md), [0004 장비 모델](../adr/0004-device-model-and-connector.md), [0005 PostgreSQL 스키마 분리](../adr/0005-postgresql-schema-separation.md), [0008 이름](../adr/0008-api-and-naming-conventions.md), [0009 장비 중립](../adr/0009-data-engine-device-neutrality.md), [0010 메타데이터 저장소](../adr/0010-metadata-store.md), [0011 OCSF](../adr/0011-ocsf-conformance.md) |
| 관련 문서 | [architecture.md §4.1](../architecture.md#41-clips-ingest), [ui/log-onboarding.md](../ui/log-onboarding.md), [ui/navigation.md](../ui/navigation.md)(J10, #129), [tasks/D3.md](../plan/tasks/D3.md) |
| 관련 계약 | [spec/openapi/ops-metrics.yaml](../../spec/openapi/ops-metrics.yaml)(리스너·지표), [ingest.yaml](../../spec/openapi/ingest.yaml)(HTTP 수집), [log-onboarding.yaml](../../spec/openapi/log-onboarding.yaml)(로그 유형 등록) |

> **권한·감사 표기 (S28, 2026-12-21 — [access.md](access.md) 확정 v1에 맞춤).** 이 문서의 "관리자"는 **일반 관리자 이상**(계정 종류 `admin`·`superadmin`)이다(AC-D2).
> 수신 설정 변경은 `change`, 격리분 원본 보기는 `view`(세 계정 종류 모두 — 읽기 관리자도 원본을 본다, AC-D1)다. 설정 변경은 감사에 남고(AC-R15),
> **원본·격리분 조회 감사는 MVP 다음**이다(AC-D4). 아래 본문의 해당 문구는 이 판에 맞춰 고쳤고, 결정 기록(IC-D1)은 당시 문구를 두고 주석을 달았다.

용어 (처음 한 번 풀어 둔다)

| 용어 | 뜻 |
|---|---|
| **장비**(device) | 로그를 보내는 보안 장비 한 대(방화벽 한 대, IPS 한 대). "누가 보내나" |
| **장비 유형**(device type) | 장비의 종류. 한 단계다(NGFW·IPS·DDOS·ATP·EPP·SYSTEM + 사용자 정의) — [device-type.json](../../schema/dictionaries/device-type.json) |
| **리스너**(listener) | 이 제품이 로그를 받으려고 여는 문(프로토콜 + 포트, 예: UDP 514). "어디로 받나" |
| **로그 유형**(log type) | 로그 한 줄을 어떻게 읽을지의 정의 = **파서**(줄을 칸으로 나누는 규칙) + **매핑**(칸을 OCSF 표준 이름에 대응). "어떻게 해석하나" |
| **ingest** | 로그를 받아 해석하고 Journal(디스크 기록)에 쓰는 프로세스 |
| **server** | 관리 화면·API를 내는 프로세스. 설정을 PostgreSQL에 저장한다 |
| **스냅샷**(snapshot) | 어떤 순간의 수신 설정 전체(장비·리스너·로그 유형)를 한 덩어리로 묶은 것 |
| **리비전**(revision) | 스냅샷의 번호. 설정이 바뀔 때마다 1씩 커진다 |
| **미등록 장비** | 등록된 어느 장비와도 맞지 않는 출발지. 로그는 저장한다 |
| **처음 보는 로그 종류** | 등록된 장비가 보냈지만 그 장비의 로그 유형이 모르는 줄(`unknown_module`). 원본을 격리 보관한다 |
| **격리 보관**(quarantine) | 검색에 넣지 않고 따로 짧게(7일) 보관하는 것. 콘솔에서 보기 권한(`view`, 세 계정 종류 모두 — AC-D1)으로 본다. 검색·전송에는 쓰지 않는다 |

---

## 1. 목적과 범위

> 쉬운 요약: "어떤 장비가, 어느 문으로, 어떤 모양의 로그를 보내는지"를 관리자가 화면에서 등록하고,
> 그 설정이 한 곳에 저장되어 수신 프로세스에 끊김 없이 반영되게 한다.

| 다룬다 | 다음 문서로 넘긴다 |
|---|---|
| 장비 등록(식별 키, 장비 유형, 로그 유형, 시간대, HTTP 토큰) | 파서·매핑 형식의 세부(장비 ID 칸 표시, RFC 3164 연도 보정), 파싱 실패 규칙 → 파싱·정규화(`PN`) |
| 리스너(프로토콜·포트·바인드·TLS 프로필·상한) | Journal 레코드·세그먼트 → Journal(`JN`) |
| 로그 유형의 **선택**(어느 장비에 어느 로그 유형) | ClickHouse 적재·보관 기간 → 저장(`ST`) |
| 미등록 장비·처음 보는 로그 종류(원본 격리 보관·재처리 포함) | 검색 화면 → 검색·통계(`SS`) |
| 설정의 저장(단일 기준)과 ingest로의 전달, 실행 중 반영, 기동 시 복원 | 장비 관리 연결(`logging.configure` 커넥터, ADR-0004) → 단계 2 |
| 수신 상태 화면(System › Ingestion › Status)이 필요로 하는 지표 | TLS 인증서 관리 화면 → 단계 2 (IC-D9) |

---

## 2. 사용자 시나리오

> 쉬운 요약: 관리자가 실제로 하는 네 가지 일. 각 단계 끝의 `IC-R*`는 그 단계가 기대는 요구사항이다.

### 2.1 장비를 등록하고 로그가 검색에 보이기까지

> **v2 목표 (MG IN-K1):** 아래 여섯 단계를 **화면 3개 이내·5분 안**으로 줄인다. 장비 등록 화면 안에서 "적용됨 → 첫 수신"을 바로 보여 주어 3·5·6단계가 한 화면에서 끝나게 한다(리스너는 기본이 열려 있어 1단계는 생략). 단계 자체의 설계는 그대로고, 화면 연결만 합친다 — 화면은 시안에서 확정한다. 근거: 점검 a-datapath §6.2.

| # | 관리자가 하는 일 | 시스템이 하는 일 | 요구사항 |
|---|---|---|---|
| 1 | System › Ingestion › Listeners에 리스너가 있는지 본다(기본 UDP·TCP 514) | 기본 리스너가 이미 열려 있다 | IC-R1, IC-R2 |
| 2 | System › Devices › 장비 등록: 이름, 장비 유형(예: NGFW), site, 출발지 IP, (선택) 헤더 장비 ID·syslog 호스트 이름, 시간대 | 장비 유형의 기본 로그 유형을 채운다. 키 중복을 막는다 | IC-R3, IC-R4, IC-R6, IC-R8 |
| 3 | 저장 | PostgreSQL에 쓰고 리비전을 올린다. ingest가 새 스냅샷을 받아 배치 경계에서 바꿔 끼운다 | IC-R12, IC-R13, IC-R14 |
| 4 | 장비에서 로그 전송 대상을 이 제품의 주소·포트로 맞춘다(지금은 장비 관리 화면에서 사람이 한다) | – | (단계 2: ADR-0004 `logging.configure`) |
| 5 | Monitor › Devices에서 "수신 중"을 본다 | 장비별 마지막 수신 시각·EPS를 server가 준다 | IC-R10 |
| 6 | Search에서 그 장비 로그를 찾는다 | 레코드에 `tenant_id`·`site_id`·`device_id`·장비 유형이 붙어 저장됐다 | IC-R4 |

### 2.2 새 로그 종류 등록 (다른 회사 장비·새 펌웨어)

| # | 관리자 | 시스템 | 요구사항 |
|---|---|---|---|
| 1 | Status에서 "처음 보는 로그 종류" 경고를 본다 | 등록 장비인데 로그 유형이 맞지 않는 줄을 후보별로 세고 **원본을 격리 보관**한다 | IC-R9 |
| 2 | System › Ingestion › Log types에서 후보를 고르고 샘플을 고른다 | 실시간 원본과 **격리 보관한 원본(최근 7일)**을 보인다 | IC-R9 |
| 3 | 자동 제안을 받아 매핑을 고치고 미리보기 후 적용 | 로그 유형을 저장하고 리비전을 올린다 → ingest 반영 | IC-R7, IC-R13 |
| 4 | (선택) "격리분 재처리" | 그 후보의 격리 원본을 새 로그 유형으로 다시 읽어 저장한다(수신 시각 유지) | IC-R18 |
| 5 | 장비의 로그 유형을 새것으로 바꾼다(필요하면) | 장비 단위로 바뀐다. 같은 장비 유형의 다른 장비는 그대로 | IC-R6 |

### 2.3 미등록 장비 처리

| # | 관리자 | 시스템 | 요구사항 |
|---|---|---|---|
| 1 | Status·Monitor › Devices의 "미등록 장비 N" 타일을 누른다 | 미등록 출발지 표(출발지 IP·호스트 이름·헤더 장비 ID·받은 리스너·건수·처음·마지막 시각·짐작한 장비 유형)를 보인다 | IC-R5 |
| 2 | 행의 "이 장비 등록" | 등록 화면이 위 값으로 채워져 열린다 | IC-R3 |
| 3 | 저장 | 그 출발지가 미등록 목록에서 빠지고, 이후 로그는 그 장비로 저장된다. **등록 전 로그는 `device_id = 0`으로 이미 저장돼 있다**(지난 로그를 다시 붙이지는 않는다) | IC-R5 |

### 2.4 장애 확인 (System › Ingestion › Status)

| 증상 | 화면에서 보는 곳 | 필요한 지표 | 요구사항 |
|---|---|---|---|
| 로그가 안 들어온다 | 수신 단계 → 리스너별 EPS·오류, 장비별 마지막 수신 | 리스너 카운터(있음), 장비별 마지막 수신(S5에서 추가) | IC-R10 |
| 들어오는데 검색이 안 된다 | 파싱 단계 → 실패·부분 파싱·모듈별, 처음 보는 로그 종류 | 전체 합(있음), 모듈별 실패·부분·후보(S5에서 추가) | IC-R11 |
| 늦게 보인다 | 단계별 지연 p99 | Journal·저장 지연(있음), 수신 단계 지연(S5에서 추가) | IC-R11 |
| 설정을 바꿨는데 반영이 안 됐다 | 설정 리비전: server 리비전 vs ingest 적용 리비전 | S5에서 추가 | IC-R15 |
| 디스크가 찰 것 같다 | Monitor › System | 일 사용량(있음), 남은 보관 기간·DB 상태·격리 보관 사용량(S5에서 추가) | IC-R11 |

---

## 3. 요구사항 (SRS)

> 쉬운 요약: "무엇을 해야 하나"의 목록. R은 기능(할 일), N은 품질(얼마나 빨리·안전하게·오래).

### 3.1 기능 요구사항

| ID | 요구사항 | 근거 |
|---|---|---|
| IC-R1 | 리스너는 **프로토콜·바인드·포트·TLS 프로필·수신 버퍼**만 가진다. 장비 유형·로그 포맷 버전을 갖지 않는다. 한 리스너로 여러 장비 유형이 섞여 들어와도 된다 | 점검 1·8, 기본 구조 결정 |
| IC-R2 | 리스너를 화면·API로 추가·수정·중지·삭제할 수 있고 **저장된다**. 재기동하면 저장된 리스너가 그대로 열린다 | 점검 3 |
| IC-R3 | 장비를 화면·API로 등록·수정·삭제한다. 가진 것: 이름, 장비 유형, `tenant_id`·`site_id`, 식별 키(출발지 IP 목록·syslog 호스트 이름·헤더 장비 ID), 식별 방법, 허용 출발지, 로그 유형, 시간대, HTTP 수집 토큰(HTTP로 보내는 장비만), 사용 여부. **장비는 리스너에 묶지 않는다** | 점검 2, ADR-0004 §로그 매칭, 기본 구조 결정 |
| IC-R4 | ingest는 받은 줄마다 **§4.2 순서**로 장비를 식별하고 레코드에 그 장비의 `tenant_id`·`site_id`·`device_id`·장비 유형을 붙인다 | 점검 5, ADR-0002 |
| IC-R5 | 식별되지 않은 출발지는 **저장하되**(`device_id = 0`, `FLAG_DEVICE_UNKNOWN`) 미등록 출발지 목록에 남기고 알림을 낸다(**알림은 알람(AL) 구현 때 기본 알람에 포함한다 — 지금은 목록·바로 등록까지, IN-K2**). 목록에서 바로 등록할 수 있다. 격리 큐에 넣지 않는다 | 점검 6, IC-D2 |
| IC-R6 | 파서·매핑은 **장비 → 장비 유형 → 기본** 순으로 고른다. 장비 단위로 바꿀 수 있다. 리스너는 관여하지 않는다. 미등록 장비는 **syslog 봉투만 읽고 본문은 원문 그대로** 저장한다 | 점검 1·8, IC-D3 |
| IC-R7 | 로그 유형(사용자 등록분 포함)은 화면에서 등록·적용·되돌리기 할 수 있다 (J5 흐름 그대로) | ADR-0011 §9, log-onboarding.md |
| IC-R8 | 장비마다 **시간대**를 정한다. 시각에 시간대가 없는 형식(RFC 3164 등)은 장비 시간대로 해석한다. 정하지 않으면 어플라이언스 시간대 | 점검 9 |
| IC-R9 | 등록 장비가 보낸 줄이 로그 유형에 맞지 않으면(처음 보는 로그 종류) 후보별로 세고 **원본을 격리 보관**한다(§4.10: 7일, 용량 상한 1 GiB, 조회는 `view` — AC-D1). 일반 관리자 이상은 실시간 원본과 격리분을 보고 등록할 수 있다 | 점검 7, **IC-D1 (2026-12-03 결정 변경)** |
| IC-R10 | server는 **장비별** 마지막 수신 시각·최근 EPS·상태(수신 중·끊김·받은 적 없음)를 준다. 실시간 값은 ingest 지표, 이력("마지막으로 받은 날")은 ClickHouse 일 요약 | J10 남은 문제 3, IC-D8 |
| IC-R11 | **(일부 MVP 밖: 수신 단계 지연 p99·모듈별 `by_module`·격리 사용량 등 세부 지표는 상세 화면(Ingestion Status) 몫이다. MVP 시스템 상태 기준(SY-G1)은 다섯 가지뿐이다)** 수신 상태 화면용 지표(ops-metrics 보완, 한 spec PR): 모듈별 파싱 실패·부분 파싱, 수신 단계 지연 p99, 실행 중 등록 모듈의 `by_module`, 장비별 수신, 설정 리비전 적용 상태, 미등록 출발지·처음 보는 로그 종류 후보, 격리 보관 사용량·삭제 건수, DB 상태(PostgreSQL·ClickHouse), 남은 보관 기간 | J10 남은 문제 10~12, IC-D13 |
| IC-R12 | 수신 설정(장비·리스너·로그 유형·사용자 장비 유형)의 **단일 기준은 server의 PostgreSQL**이다. 설정 파일은 기동 부트스트랩 값(server 주소, 내부 포트, Journal 경로)과 **첫 기동 씨앗**(`listeners`·`devices`, DB가 비었을 때 한 번만)만 가진다 | 점검 4, ADR-0010, IC-D10 |
| IC-R13 | 설정이 바뀌면 리비전이 오르고, ingest는 재기동 없이 **배치 경계에서 한 번에** 새 설정으로 바꾼다. 반쯤 적용된 상태가 없다 | D3 |
| IC-R14 | ingest는 기동할 때 마지막 설정을 복원한다. server에 닿지 못해도 마지막으로 적용한 스냅샷으로 수신을 시작한다 | IC-N7 |
| IC-R15 | 화면은 "server 리비전 / ingest마다 적용한 리비전 / 적용 실패 이유"를 보인다 | §2.4 |
| IC-R16 | **(MVP 밖)** 리스너에 테스트 로그를 보낼 수 있다(그 리스너로만, 1,000건 이하, 100 EPS 이하, **server가 강제**) | J10 결정 2a·남은 문제 1 |
| IC-R17 | **(MVP 판정 대상 아님 — 이미 구현된 것은 유지)** HTTP 수집은 **장비별 토큰**으로 장비를 식별한다. 토큰이 없거나 틀리면 `401`. 이 명세 구현과 함께 필수 | 점검 10, IC-D7 |
| IC-R18 | **(MVP 밖 — 격리분 "보관"(IC-R9)은 유실 방지라 유지, 재처리만 제외)** 처음 보는 로그 종류를 등록·적용한 뒤 관리자가 고르면 그 후보의 **격리분을 새 로그 유형으로 재처리**해 저장한다(수신 시각 유지, 후보당 한 번) | IC-D1 |
| IC-R19 | 장비를 삭제해도 저장된 로그는 그대로 두고, 장비는 "삭제됨"으로 남겨 검색 결과의 장비 이름을 유지한다 | IC-D14 |
| IC-R20 | 부하 생성 API(`/api/v1/ops/loadgen`)는 **개발 빌드에만** 있다. 제품 빌드에서는 경로가 없다(`404`) | J10 남은 문제 4 |
| IC-R21 | **(MVP 판정 대상 아님 — 구현된 것은 유지, 새 작업이면 MVP 밖)** 한 장비가 로그 종류마다 다른 형식(CSV·LEEF 등)으로 보내도 **로그 유형 하나**로 받는다. 로그 유형의 파서 정의가 형식 묶음에 들어 있으면 ingest가 줄 머리의 정해진 바이트 비교로 묶음 안의 정의를 고른다(정규식 없음, 비교 길이 상한, 맞는 것이 없으면 기본 정의 또는 거절·계수). 리스너·장비 식별·미등록 처리(IC-R1·R6·IC-D3)는 그대로 | S16, A23 PR 2(ATP CSV + LEEF) |

### 3.2 비기능 요구사항

| ID | 분류 | 요구사항 | 근거 |
|---|---|---|---|
| IC-N1 | 성능 | 장비 식별·파서 선택은 줄마다 **할당 없이** 정수 표 조회로 한다(맵 조회 1~2번). 문자열을 만들지 않는다 | AGENTS.md §5.6 |
| IC-N2 | 성능 | 설정 교체는 수신을 멈추지 않는다. 교체 중 버림 0건(같은 포트 리스너를 다시 여는 경우만 예외, UDP drop으로 센다). 교체 비용은 수신 경로 밖에서 낸다 | D3 원자 교체 |
| IC-N3 | 성능 | 상한: 장비 10,000대, 장비당 식별 키 32개, 리스너 32개(기존 `data.ingest.listeners.max`), 로그 유형은 D3 상한(`mapcompile/limits.go`), 미등록 출발지 65,536개(기존 `maxUnregisteredTracked`), 처음 보는 로그 종류 후보 1,000개 | 어플라이언스 규모 추정치. S5에서 spec 상한으로 적는다 |
| IC-N4 | 보안 | 로그 본문·HTTP 본문의 `tenant_id`·`site_id`·`device_id`는 **읽지 않는다**(위조 가능). 테넌트는 장비 등록에서만 온다 | ingest.yaml "장비 식별과 테넌트" |
| IC-N5 | 보안 | 호스트 이름·헤더 장비 ID 식별은 위조할 수 있으므로 **장비별로 켜고**, 켤 때 허용 출발지(IP·CIDR)를 함께 둔다. 허용 출발지 밖에서 온 같은 이름은 그 장비로 맞추지 않는다 | 점검 5, IC-D4 |
| IC-N6 | 보안 | 설정 변경은 `change` 권한(일반 관리자 이상 — access.md §4.2, ADR-0003)을 검사하고 감사 이벤트(ADR-0006, 변경 전후 — AC-R15)를 남긴다. 토큰·인증서 키는 API 응답·로그에 내보내지 않는다(토큰은 해시로 저장) | coding-rules.md, AGENTS.md §8 |
| IC-N7 | 가용성 | server·PostgreSQL이 멈춰도 ingest는 마지막 스냅샷으로 계속 받는다. 설정만 못 바꾼다 | 수신 유실 방지 |
| IC-N8 | 운영 | 설정 반영 지연(저장 → 모든 ingest 적용) 목표 **5초 이내**(MVP 판정 기준은 MG IN-K6의 **10초** — 더 엄격하므로 충돌 없음) | 목표치. D4에서 측정 |
| IC-N9 | 운영 | 스냅샷은 검증한 뒤에만 적용한다. 검증 실패면 앞 스냅샷을 유지하고 이유를 server에 보고한다 | D3 `Applier` |
| IC-N10 | 운영 | 설정은 내보내기·가져오기(백업·복원, 어플라이언스 교체)가 된다 | **MVP** (v2: 설정 백업·복원은 MG SY-G4 ●. 단계 2였던 표기를 고침) |
| IC-N11 | 중립성 | 장비 유형·로그 유형은 **데이터**다. ingest 코드에 장비 유형별 분기를 두지 않는다 | ADR-0009 |
| IC-N12 | 이름 | API 경로·설정 키·DB 스키마에 제품명을 쓰지 않는다 | ADR-0008 |
| IC-N13 | 보안 | 격리 보관 원본은 로그인한 계정이 보기 권한(`view`, 세 계정 종류 모두 — AC-D1)으로 조회한다. 조회 감사는 MVP 다음이다(AC-D4). 7일·1 GiB를 넘으면 오래된 것부터 지우고 지운 건수를 센다. 원본은 디스크에 그대로 두되 다른 용도(검색·전송·AI 보조)로 내보내지 않는다 | IC-D1, coding-rules.md §3.5 |

---

## 4. 설계 (SDS)

### 4.1 개념 모델

> 쉬운 요약: 장비 = **누가** 보내나, 리스너 = **어디로** 받나, 로그 유형 = **어떻게** 읽나. 셋은 서로 독립이고 **장비가 로그 유형을 고른다.**
> 리스너는 문일 뿐이라 누가 들어오는지 모른다.

```
  [리스너]  UDP/TCP 514, HTTP 8080 …   ── 포트·프로토콜만
      │ 줄 + 출발지 IP (HTTP는 + 토큰)
      ▼
  [장비 식별]  syslog 호스트 이름·헤더 장비 ID → 출발지 IP/토큰 → 미등록     (§4.2)
      │ device_id, tenant_id, site_id
      ▼
  [로그 유형 선택]  장비 → 장비 유형 → 기본(봉투만)                        (§4.3)
      │ 파서 + 매핑 + 시간대
      ▼
  파싱 ─┬─ 맞음 → OCSF 정규화 → Journal → 저장
        └─ 처음 보는 로그 종류 → 후보 카운터 + 원본 격리 보관(7일)        (§4.10)
```

| 대상 | 질문 | 가진 것 | 어디서 관리 | 저장 (ADR-0005 스키마) |
|---|---|---|---|---|
| 장비 | 누가 | 이름, 장비 유형, tenant·site, 식별 키·허용 출발지, 로그 유형, 시간대, 토큰 | System › Devices | `device` |
| 리스너 | 어디로 | 프로토콜·바인드·포트·TLS 프로필·버퍼·사용 여부 | System › Ingestion › Listeners | `data` |
| 로그 유형 | 어떻게 | 파서 정의 + 매핑(버전·활성판) | 기본 제공(`schema/`) + System › Ingestion › Log types | `data` |
| 장비 유형 | 무엇의 종류 | 코드, 이름, 기본 로그 유형 | 기본 제공 + 사용자 정의(코드 1000+) | `data`(사용자분) |

**장비는 리스너에 묶지 않는다**(사용자 결정 2026-12-06). J10 초안(navigation.md §3.2-1)은 "장비가 리스너를 고를 수 있다"를 두었으나 이 명세가 대신한다 —
장비는 어느 리스너로 보내도 같은 장비다. 그래서 J10 남은 문제 5("등록 장비가 다른 리스너로 보내면?")는 **생기지 않는다.**
포트를 바꿔 끼어드는 위험은 출발지 IP·허용 출발지·토큰으로 막는다(IC-N5, IC-R17). navigation.md는 J11에서 맞춘다.

### 4.2 장비 식별 순서

> 쉬운 요약: 로그가 오면 "이게 누구 로그지?"를 정한다. 로그 안에 적힌 이름(가장 구체적) → 보낸 주소 → 모르면 미등록.

| 순서 | 키 | 어디서 읽나 | 쓰는 경우 | 비고 |
|---|---|---|---|---|
| 1 | **syslog 호스트 이름** 또는 **헤더 장비 ID** | 호스트 이름: syslog 봉투(RFC 3164·5424 HOSTNAME, [scan/envelope.go](../../services/ingest/go/internal/parse/scan/envelope.go)) — 모든 형식에 공통이라 장비 중립. 헤더 장비 ID: 로그 유형이 "장비 ID 칸"으로 지정한 칸 | 중계 서버·NAT 뒤에서 여러 장비가 같은 IP로 보낼 때 | **장비별로 켠다.** 켠 장비만 이 표에 들어간다. 허용 출발지 안에서 온 것만 맞춘다(IC-N5) |
| 2 | **출발지 IP** (HTTP는 **토큰**) | 소켓의 출발지 주소 / HTTP 헤더의 토큰 | 대부분의 장비 | HTTP는 토큰이 필수다(IC-R17) |
| – | 맞는 것 없음 | – | – | **미등록**: `device_id = 0`, `FLAG_DEVICE_UNKNOWN`, 미등록 출발지 목록에 기록(IC-R5) |

규칙

1. 장비마다 **식별 방법**을 고른다: `IP만`(기본) / `호스트 이름 우선, 없으면 IP` / `헤더 장비 ID 우선, 없으면 IP`.
2. 한 키(IP·호스트 이름·헤더 ID·토큰)는 한 테넌트 안에서 장비 하나에만 속한다. 등록할 때 막는다(호스트 이름·헤더 ID는 대소문자 무시).
3. 헤더 장비 ID는 본문 안에 있으므로 **파서를 먼저 골라야** 읽을 수 있다. 그래서 헤더 장비 ID 식별은 "출발지 IP로 1차 후보(중계 서버 등으로 등록한 장비)를 고르고 → 그 후보의 로그 유형으로 파싱 → 장비 ID 칸으로 실제 장비를 다시 정한다"의 두 단계다. 로그 유형에 "장비 ID 칸" 표시가 필요하다(파서 정의 형식 — `PN` 문서, A 작업). 형식이 생기기 전에는 호스트 이름·IP만 동작한다.
4. 식별 표는 정수 키(IP는 16바이트 배열, 문자열 키는 해시)로 만든다. 문자열 비교는 해시 충돌 확인 때만 한다(IC-N1).
5. 호스트 이름·헤더 장비 ID로 맞춘 장비라도 출발지가 그 장비의 허용 출발지 밖이면 맞추지 않고 출발지 IP 단계로 넘어간다(IC-N5).

### 4.3 파서(로그 유형) 선택

> 쉬운 요약: 장비에 로그 유형을 정해 두었으면 그것, 아니면 장비 유형의 기본값. 리스너는 관여하지 않는다.

| 순서 | 출처 | 예 |
|---|---|---|
| 1 | 장비에 직접 정한 로그 유형 | 장비 "본사 FW-2" → 사용자 등록 "NGFW 펌웨어 4.x" |
| 2 | 장비 유형의 기본 로그 유형 | NGFW → `xtg-syslog-csv-v1` |
| 3 | 기본(장비를 모를 때) | **syslog 봉투만 읽고 본문은 원문 그대로 저장**(IC-D3). 줄마다 여러 파서를 시험하지 않는다. 장비 유형 짐작은 미등록 목록 화면에서 샘플로 한다 |

- 한 로그 유형 안에서 `module_id`로 세부 종류를 가른다(기존 파서 정의 `select`, [parse-rules.json](../../schema/parsers/parse-rules.json)). 이 단계에서 맞는 모듈이 없으면 "처음 보는 로그 종류"(IC-R9) — 원본을 격리 보관한다(§4.10).
- **포맷 버전(format_version)은 리스너가 아니라 로그 유형이 가진다.** 펌웨어가 섞인 장비들은 장비마다 다른 로그 유형을 고르면 된다(점검 8 해소).
- 한 장비가 형식 여럿을 보내면 로그 유형의 파서 정의를 **형식 묶음**으로 묶는다 — §4.3.1.
- 시간대: 파서 정의의 `default_timezone`(예: [xtg-syslog-csv-v1.json](../../schema/parsers/xtg-syslog-csv-v1.json) `"UTC"`)보다 **장비 시간대가 앞선다**. 시각 안에 시간대가 있으면(RFC 5424, ISO 8601) 그 값이 가장 앞선다. RFC 3164는 연도도 없으므로 수신 시각의 연도를 쓰고 12월/1월 경계를 보정한다(세부는 `PN` 문서).

#### 4.3.1 한 로그 유형 안의 여러 형식 — 줄 모양으로 고르기 (S16, IC-R21)

> 쉬운 요약: 한 장비가 로그 종류마다 **다른 형식**으로 보내는 일이 있다(ATP(MDS): 탐지 로그는 CSV, 콜백 로그는 LEEF). 장비의 로그 유형은
> 그대로 하나이고, 그 유형의 파서 정의가 **형식 묶음**(shape group)에 들어 있으면 ingest가 줄 머리 몇 바이트를 보고 묶음 안의 정의 하나를 고른다.
> 정규식이 아니라 정해진 바이트 비교만 하고, 비교 길이에 상한이 있다.

**파서 정의의 칸** — `select.shape`(선택). 없으면 지금과 같다(정의 하나).

```json
"select": {
  "device_types": ["ATP"],
  "format_version": "3",
  "shape": { "group": "mds", "order": 10, "when": [{ "contains": "LEEF:", "within": 512 }] }
}
```

| 칸 | 규칙 |
|---|---|
| `group` | 묶음 이름 `^[a-z][a-z0-9_-]{0,31}$`. 같은 이름의 정의들이 한 묶음이다. 묶음 안의 정의는 `device_types`가 같아야 한다(다른 장비 유형의 정의를 섞지 않는다) |
| `order` | 0~1000 정수, 묶음 안에서 유일. 작은 것부터 본다 |
| `when` | 1~4개, **모두 맞아야**(AND) 그 정의다. 없으면 그 정의가 묶음의 **기본** — 묶음에 0~1개, 순서와 무관하게 **맨 마지막**에 고른다 |
| `when[].starts_with` | 1~32바이트(출력 가능한 ASCII 0x20~0x7E). 줄의 **0번째 바이트부터** 같다 |
| `when[].contains` + `within` | `contains` 1~32바이트(같은 글자 규칙), `within` 1~1024. 그 바이트열이 줄의 앞 `within` 바이트 **안에서 시작해 끝난다**(syslog 봉투 뒤의 `LEEF:`처럼 위치가 조금 움직이는 머리) |
| 비교 | 대소문자 구분, 원문 줄 바이트 그대로(봉투를 벗기기 전 — 정의마다 봉투가 다를 수 있어서). 줄이 짧으면 그 비교는 거짓 |
| 묶음 크기 | 정의 2~8개 |

**고르는 순서**(줄마다):

1. 장비 → 로그 유형 → 파서 정의(§4.3 표 그대로, IC-R6). 그 정의에 `shape`가 없으면 끝(지금과 같다).
2. 있으면 그 묶음의 정의들을 `order` 순으로 보며 `when`이 모두 맞는 **첫** 정의를 고른다. 맞는 것이 없으면 묶음의 기본 정의.
3. 기본도 없으면 그 줄을 거절한다 — 거절 이유 `shape_unmatched`(parse-rules.json `reject_reasons` 끝에 더한다). 다른 거절과 같이
   `FLAG_PARSE_FAILED`로 원문을 남기고 센다(ops-metrics `IngestMetrics.shape_unmatched_total`). **격리하지 않는다** — 격리(§4.10)는
   "형식은 알지만 모르는 로그 종류"(`unknown_module`)의 등록·재처리용이고, 형식을 모르는 줄은 로그 유형을 고친 뒤에도 같은 줄로 다시 읽을 수 없다.
4. 고른 정의 안에서 `module_id`로 세부 종류를 가르는 것(`module_id_source`)과 `unknown_module` 격리는 지금과 같다.

| 규칙 | 내용 |
|---|---|
| 적대적 입력 | 줄마다 비교 바이트 상한 = 묶음 크기 8 × 조건 4 × 1024 = 32 KiB(실제로는 `within`까지만). 정규식·되돌림 없음. 할당 없음(D6 시험) |
| 미등록 장비 | 바뀌지 않는다 — 봉투만 읽고 본문 원문(IC-D3). 묶음은 **장비의 로그 유형**으로만 쓰인다. "줄마다 여러 파서를 시험"하지 않는다 — 비교는 머리 바이트 몇 개뿐이고 파싱은 고른 정의 하나만 한다 |
| 리스너 | 관여하지 않는다(IC-R1) |
| 장비 중립 | 묶음·조건은 **콘텐츠**(파서 정의)다. 엔진은 장비 이름을 모른다(ADR-0009) |
| 검증 | 생성기(콘텐츠)와 ingest 묶음 컴파일(사용자 로그 유형)이 같은 규칙으로 거절한다: 칸 모양, 묶음 안 `device_types` 같음, `order` 유일, 기본 ≤ 1, 크기 2~8, 묶음이 하나뿐인 정의 금지(묶음이면 둘 이상). 묶음 정의끼리는 (장비 유형, 포맷 버전)이 같아도 된다 — 지금의 "선택 키 유일" 규칙은 묶음 밖에만 |
| 포맷 버전 | 로그 유형의 형식 판(§4.3)은 그대로다. 묶음 정의끼리 `format_version`이 달라도 되고 같아도 된다(묶음이 고른다) |

예 — ATP(MDS): `mds-csv-v3`(탐지 1001, 백틱 CSV, 기본 — `when` 없음)와 `mds-leef2-v1`(콜백 vm_callback, `when: [{contains: "LEEF:", within: 512}]`)이
묶음 `mds`. ATP 장비의 로그 유형은 하나(장비 유형 기본 `mds-csv-v3`)이고 두 형식이 모두 읽힌다.

### 4.4 데이터 모델

> 쉬운 요약: PostgreSQL에 들어갈 표. 칸 이름·타입의 최종 모양은 S5(spec)·H9(마이그레이션)에서 정한다.

| 표 (스키마) | 주요 칸 | 제약·비고 |
|---|---|---|
| `device.device` | `id`(bigint), `tenant_id`, `site_id`, `name`, `device_type_code`, `log_type_id`(null=장비 유형 기본), `timezone`(IANA 이름, null=어플라이언스), `ident_mode`(`ip`·`hostname_first`·`header_id_first`), `enabled`, `deleted_at`(null=사용 중, IC-R19), `created_at`·`updated_at` | 삭제되지 않은 것 중 `(tenant_id, name)` 유일. ADR-0004의 모델·펌웨어·시리얼·관리 연결은 단계 2에 칸 추가 |
| `device.device_match_key` | `device_id`, `kind`(`ip`·`hostname`·`header_id`·`allowed_source`), `value`(정규화된 값, `allowed_source`는 IP·CIDR) | `ip`·`hostname`·`header_id`는 `(tenant_id, kind, value)` 유일. 장비당 32개 |
| `device.device_token` | `device_id`, `token_hash`, `created_at`, `last_used_at` | 원문은 발급할 때 한 번만 보여 준다(IC-N6) |
| `data.listener` | `id`, `name`, `protocol`, `bind`, `port`, `tls_profile`, `recv_buffer_bytes`, `enabled`, `instance`(null=모든 ingest) | `(instance, protocol, bind, port)` 유일 |
| `data.log_type` 외 | J5 `log-onboarding.yaml`의 로그 유형·버전·활성판(`LogType`, `MappingVersion`, activation) | spec 있음. server 구현은 H9 |
| `data.device_type` | `code`(1000+), `name`, `display_name`, `default_log_type_id` | 사용자 정의분만. 내장(1~999)은 콘텐츠 팩 |
| `data.config_revision` | `revision`(bigint), `created_at`, `actor`, `summary` | 한 행씩 증가(§4.5 리비전 규칙). 이력 본문은 감사 이벤트로(ADR-0010 §2) — 최근 N개만 남긴다 |
| (메모리) 미등록 출발지 | 출발지 IP·호스트 이름·헤더 ID·리스너·건수·처음·마지막 시각 | ingest가 상한 있는 표로 세고 server가 ingest 여럿을 모은다(IC-D5). PostgreSQL에 쓰지 않는다 |
| (메모리) 처음 보는 로그 종류 후보 | 후보 키(장비·로그 유형·모듈 칸 값)·건수·처음·마지막 시각 | 같다(IC-D5). 후보 1,000개 상한 |
| (ingest 로컬 디스크) 격리 보관 | 후보 키별 원본 줄, 수신 시각, 장비 | §4.10. PostgreSQL·Journal에 쓰지 않는다 |
| (메모리 + ClickHouse) 장비별 마지막 수신 | `device_id`, 마지막 시각, 최근 EPS | 실시간: ingest 지표 → server 메모리. 이력: ClickHouse 일 요약(`rollup_device_types_1d`의 `device_id`) (IC-D8) |

모든 표에 `tenant_id`를 둔다(ADR-0002, 온프레미스 기본 0). `device` 스키마는 `device-*` 모듈, `data` 스키마는 `data-*` 모듈만 쓴다(ADR-0005 규칙 2).

### 4.5 설정 저장과 ingest 전달

> 쉬운 요약: 설정의 원본은 PostgreSQL 한 곳이다. ingest는 server에서 **번호가 붙은 설정 묶음(스냅샷)**을 가져가고,
> 바뀌었다는 신호를 받으면 바로 다시 가져간다.

**단일 기준:** server의 PostgreSQL(ADR-0010). 지금 설정이 있는 네 곳의 앞날:

| 지금 있는 곳 | 앞으로 |
|---|---|
| ingest 설정 파일의 `listeners`·`devices` | **첫 기동 씨앗**: DB가 비었을 때 한 번만 DB에 넣는다. 그 뒤엔 무시하고 ingest가 경고 로그를 남긴다(IC-D10) |
| 운영 API(`/internal/listeners`)로 연 리스너 | server API가 PostgreSQL에 쓰고 스냅샷으로 전달한다. `/internal/listeners`의 추가·삭제는 없애고 조회만 남긴다 |
| 빌드 콘텐츠(`schema/` → 생성 코드·콘텐츠 팩) | **바닥**(리비전 = `schema_version`). 사용자 설정이 그 위에 얹힌다 |
| server 등록 매핑(J5 spec) | PostgreSQL `data` 스키마. 스냅샷에 포함 |

**전달 방식** (비교는 기록용)

| 방식 | 어떻게 | 좋은 점 | 나쁜 점 |
|---|---|---|---|
| (가) 가져가기(pull) | ingest가 `GET 스냅샷?since=<리비전>` | 기동 복원과 같은 경로. ingest가 여럿이어도 각자 가져간다. server가 ingest 주소를 몰라도 된다 | 폴링 주기만큼 늦다 |
| (나) 밀어주기(push) | server가 ingest에 POST | 즉시 | server가 모든 ingest 주소·상태를 알아야 한다. 꺼져 있던 동안의 변경은 결국 (가)가 필요 |
| (다) LISTEN/NOTIFY | ingest가 PostgreSQL에 직접 붙는다 | 즉시 | ingest가 DB 자격 증명·스키마를 알아야 한다 → 계층 위반(ADR-0005 규칙 2), Go ingest에 PG 의존 |

**결정: (가) 가져가기 + 변경 알림**(IC-D6). server 안에서는 PostgreSQL `LISTEN/NOTIFY`로 변경을 알고(ADR-0010 결정 1-2 그대로), ingest에는
"새 리비전 있음" 신호만 long-poll(`GET /internal/config/snapshot?since=<리비전>&wait=30s`)로 준다. ingest는 신호가 끊겨도 같은 경로로 다시 묻는다.
기동 복원·평상시·장애 복구가 한 경로이고 ingest가 DB를 모른다. 묶음 형식은 D3 `Bundle`([bundle.go](../../services/ingest/go/internal/mapcompile/bundle.go))을 스냅샷 안에 그대로 싣는다(J5 D11 해소).

**스냅샷 내용(본문은 S5):** `revision`, `listeners[]`, `devices[]`(식별 키·허용 출발지·로그 유형·시간대·토큰 해시), `device_types[]`(사용자분),
`log_types[]`(D3 `Bundle`), 검증용 해시.

**리비전 규칙**

| 규칙 | 이유 |
|---|---|
| 전역 하나(장비·리스너·로그 유형 공통, IC-D11) | 장비가 가리키는 로그 유형과 로그 유형 정의가 언제나 같은 판에서 온다 |
| **콘텐츠 `schema_version` + 1에서 시작**(IC-D12; 지금 바닥 = 3([columns.json](../../schema/ddl/clickhouse/columns.json))이므로 4부터). 콘텐츠 팩이 올라가 바닥이 지금 리비전 이상이 되면 다음 리비전을 바닥 + 1로 건너뛴다 | ADR-0011 결정 6(`schema_version`과 합친 전역 리비전), D3 남은 문제 6 |
| **증가만 한다.** ingest는 지금보다 작거나 같은 리비전을 버린다 | 늦게 온 옛 스냅샷이 새 설정을 덮지 않게(`Applier`가 이미 단조 증가만 받는다) |
| 레코드의 `schema_version`에는 그 줄을 해석한 스냅샷의 리비전을 적는다 | 어떤 매핑으로 읽었는지 나중에 안다. 장비만 바꿔도 값이 오르지만 해가 없다 |

### 4.6 실행 중 반영

> 쉬운 요약: 새 설정은 옆에서 미리 다 만들어 두고, 다음 묶음(배치)을 처리하기 직전에 포인터 하나만 바꾼다. 처리 중인 묶음은 옛 설정으로 끝까지 간다.

| 대상 | 방식 | 재사용 |
|---|---|---|
| 로그 유형(파서·매핑) | 묶음 컴파일 → 불변 표 → 배치 경계 교체 | D3 [`Applier`](../../services/ingest/go/internal/mapcompile/apply.go), [`catalog.Active`](../../services/ingest/go/internal/catalog/active.go)(`atomic.Pointer`) |
| 장비 식별 표 | 같은 방식으로 불변 표를 만들어 `atomic.Pointer`로 교체. 지금은 리스너마다 기동 때 만든다([endpoint.go](../../services/ingest/go/internal/recv/endpoint.go) `NewEndpoint`) — 리스너와 떼어 프로세스에 하나로 둔다 | 새로 만든다 |
| 리스너 | 스냅샷과 지금 열린 것을 비교해 **더할 것·뺄 것·바꿀 것**만 처리. 같은 포트의 설정을 바꾸면 닫고 다시 연다(짧은 빈틈은 UDP drop으로 센다) | 기존 [listenapi.go](../../services/ingest/go/internal/app/listenapi.go)의 열기·닫기 |

순서: 받기 → 검증·컴파일(실패면 앞판 유지, 이유 보고) → 리스너 외 표를 한 번에 교체 → 리스너 차이 반영 → 로컬 스냅샷 저장 → "적용한 리비전" 보고.

### 4.7 기동 시 복원

| 순서 | 동작 |
|---|---|
| 1 | 설정 파일에서 부트스트랩 값(server 주소, 내부 포트, Journal 경로)을 읽는다 |
| 2 | 콘텐츠 팩(빌드 내장)을 바닥으로 싣는다 |
| 3 | server에서 최신 스냅샷을 가져온다 |
| 4 | 못 가져오면 **로컬에 남긴 마지막 스냅샷**(적용할 때마다 디스크에 쓰고 해시를 붙인다)을 싣는다 |
| 5 | 둘 다 없으면(첫 설치, server 미기동) 설정 파일의 씨앗 리스너만 열고 모든 출발지를 미등록으로 받는다. server가 뜨면 씨앗을 DB에 넣고(DB가 비었을 때만) 스냅샷을 내려 준다 |
| 6 | 리스너를 연 뒤 long-poll로 계속 따라간다 |

### 4.8 API 목록

> 경로·동작만. 요청·응답 본문과 오류 코드는 S5(`spec/openapi/` PR)에서 정한다. 경로에 제품명을 쓰지 않는다(ADR-0008).

| 경로 | 동작 | 비고 |
|---|---|---|
| `GET/POST /api/v1/devices` | 장비 목록·등록 | 새로 |
| `GET/PUT/DELETE /api/v1/devices/{deviceId}` | 조회·수정·삭제("삭제됨"으로 남김, IC-R19) | 새로 |
| `POST /api/v1/devices/{deviceId}/tokens` · `DELETE …/tokens/{tokenId}` | HTTP 수집 토큰 발급·폐기 | 새로. 원문은 발급 응답에만 |
| `GET /api/v1/devices/unregistered` | 미등록 출발지 목록 | 새로 |
| `GET /api/v1/devices/status` | 장비별 마지막 수신·EPS·상태 | 새로 (IC-R10) |
| `GET/POST /api/v1/ops/listeners`, `GET/PUT/DELETE …/{listenerId}` | 리스너 관리 — **저장한다**, `device_type`·`format_version` 칸 제거 | 기존 변경 |
| `POST /api/v1/ops/listeners/{listenerId}/test-logs` | 테스트 로그(그 리스너로만, ≤1,000건, ≤100 EPS, 서버 강제) | J10 목 초안 → spec |
| `GET/POST /api/v1/device-types`, `…/{code}` | 사용자 정의 장비 유형(1000+) | `DeviceTypeDefinition`(data-query.yaml) 재사용 |
| `/api/v1/ingest/log-types*`, `/api/v1/ingest/candidates*` | 로그 유형 등록 (J5) | 기존 spec |
| `GET /api/v1/ingest/candidates/{candidateId}/quarantine` | 격리 보관 원본 조회(`view`, 조회 감사는 MVP 다음 — AC-D4) | 새로 (IC-R9) |
| `POST /api/v1/ingest/candidates/{candidateId}/reprocess` | 격리분 재처리(적용된 로그 유형으로) | 새로 (IC-R18) |
| `GET /api/v1/ingest/config/revision` | server 리비전, ingest별 적용 리비전·실패 이유 | 새로 (IC-R15) |
| `GET /internal/config/snapshot?since=&wait=` | ingest가 스냅샷을 가져간다(내부 전용, 루프백·mTLS) | 새로 — server가 연다 |
| `POST /internal/config/applied` | ingest가 적용 결과(리비전·실패 이유)를 보고 | 새로 — server가 연다 |
| `GET /internal/quarantine?candidate=`, `POST /internal/quarantine/reprocess` | server가 ingest의 격리분을 읽고 재처리를 시킨다 | 새로 — ingest가 연다 |
| `GET /internal/metrics` | 장비별 수신·후보·격리 사용량 등 추가(IC-R11) | 기존 변경 |
| `GET/PUT /api/v1/ops/loadgen` | **제품 빌드에서 뺀다**(개발 빌드만) | IC-R20 |

### 4.9 화면 연결 (J10 navigation.md)

| 화면 | 이 명세의 요구사항 |
|---|---|
| System › Devices | IC-R3·R5(미등록 표, "이 장비 등록")·R8·R17·R19. J10 목 화면의 "리스너 고르기" 칸은 뺀다(§4.1) |
| System › Ingestion › Listeners | IC-R1·R2·R16. "장비 유형" 칸 제거 |
| System › Ingestion › Log types | IC-R7·R9·R18 (J5 + 격리분 보기·재처리) |
| System › Ingestion › Status | IC-R11·R15, 미등록 타일 → System › Devices `?unregistered=1` |
| Monitor › Devices | IC-R10 (장비 단위로 바꾼다. 지금은 장비 유형 단위·화면이 본 마지막 시각) |

### 4.10 처음 보는 로그 종류의 원본 격리 보관

> 쉬운 요약: 등록된 장비가 모르는 모양의 로그를 보내면 버리지 않고 **7일 동안 따로 보관**한다. 검색에는 안 나오고 수신 설정 화면에서만 본다.
> 그 사이에 로그 유형을 등록하면 보관분을 다시 읽어 저장할 수 있다. 2026-12-03의 "원본 저장 안 함" 결정을 바꾼 것이다(IC-D1).

| 항목 | 규칙 |
|---|---|
| 대상 | 등록 장비가 보냈고 그 장비의 로그 유형에서 `unknown_module`로 거절된 줄. 미등록 장비의 줄은 대상이 아니다(그것은 저장된다, IC-R5) |
| 어디에 | **ingest 로컬 디스크**의 격리 디렉터리(Journal과 같은 볼륨, 별도 디렉터리). Journal·ClickHouse·PostgreSQL에 쓰지 않는다 |
| 형식 | 후보 키별로 덧붙이는 파일(줄 원본 + 수신 시각 + `device_id`). 줄 길이 상한은 수신 상한과 같다 |
| 기간·용량 | **7일**, **1 GiB**(ingest 하나당). 넘으면 오래된 파일부터 지운다. 지운 건수·바이트를 지표로 센다(IC-R11) |
| 쓰기 비용 | 배치 단위로 묶어 쓴다. 수신 경로를 막지 않는다 — 격리 쓰기가 밀리면 그 줄은 버리고 `quarantine_dropped`로 센다 |
| 조회 | 보기 권한(`view`, 세 계정 종류 모두 — AC-D1), server를 거쳐(`GET /api/v1/ingest/candidates/{id}/quarantine`). 조회 감사는 MVP 다음(IC-N13, AC-D4) |
| 재처리 | 일반 관리자 이상이 로그 유형을 적용한 뒤 고르면 server가 ingest에 재처리를 시킨다. ingest는 그 후보의 격리분을 **지금 활성 표**로 다시 파싱해 Journal에 쓴다(수신 시각 유지). 재처리한 파일은 지운다. 후보당 한 번 |
| 실시간 보기 | 기존 SSE(`GET /api/v1/ingest/unmatched/stream`)는 그대로 둔다 — 화면은 실시간 + 격리분을 함께 보인다 |
| 초안 샘플 | 기존 규칙 그대로(관리자가 고른 20건·64 KiB를 매핑 초안에 저장) |
| 법적 보관 | 격리분은 원본 아카이브(Journal 세그먼트)에 들어가지 않는다. 7일 안에 등록·재처리하면 아카이브에 들어간다. 7일을 넘긴 미처리분은 지운 건수로만 남는다 |

---

## 5. 현재 구현과의 차이

> 쉬운 요약: 지금 코드가 위 설계와 어디가 다른지, 그래서 무슨 일이 생기는지, 무엇을 바꿀지, 어느 작업이 맡는지.

| # | 현재 | 문제 | 영향 | 바꿀 것 | 작업 |
|---|---|---|---|---|---|
| 1 | 리스너가 장비 유형 하나를 가진다 — [ops-metrics.yaml `ListenerSpec.device_type`](../../spec/openapi/ops-metrics.yaml)(1380행), [config.go `Listener.DeviceType`](../../services/ingest/go/internal/config/config.go)(106행). ingest는 이 값으로 파서를 고른다 | 장비들이 514 하나로 섞어 보내는 현실과 안 맞다 | NGFW·IPS를 같은 포트로 받으면 한쪽이 전부 파싱 실패 | 리스너는 포트·프로토콜만(IC-R1), 파서는 장비에서(IC-R6) | S5 → D4 |
| 2 | 장비 목록이 ingest 설정 파일에만 있다 — [ingest.example.json `devices`](../../services/ingest/go/ingest.example.json), [endpoint.go](../../services/ingest/go/internal/recv/endpoint.go) | API·화면·저장소 없음 | 장비를 추가하려면 파일을 고치고 재기동 | `device` 스키마 + 장비 API(IC-R3) | S5 → H9 → J11 |
| 3 | API로 연 리스너는 저장하지 않는다 — ops-metrics.yaml `/internal/listeners` "v0는 저장하지 않는다"(200행) | 재기동하면 사라진다 | 정전·업데이트 뒤 수신이 조용히 줄어든다 | PostgreSQL 저장 + 스냅샷 전달(IC-R2) | S5 → H9 → D4 |
| 4 | 설정이 네 곳(설정 파일, 운영 API, 빌드 콘텐츠, server 등록 매핑(J5 spec, server 미구현)) | 단일 기준이 없다 | 어느 값이 이기는지 모호, 백업·복원 불가 | PostgreSQL 단일 기준 + 스냅샷(§4.5) | H9 + D4 |
| 5 | 장비 식별이 출발지 IP만 — [endpoint.go](../../services/ingest/go/internal/recv/endpoint.go) `Source(addr)`(82행). [ADR-0004](../adr/0004-device-model-and-connector.md) 24행은 "헤더 장비 ID, 출발지 IP 목록" | NAT·중계 서버 뒤 장비를 가를 수 없다 | 여러 장비가 한 장비로 합쳐 저장 | 식별 순서 §4.2 | D4 (+ A: 장비 ID 칸 형식, 후속) |
| 6 | 미등록 장비: 코드는 `device_id = 0` + 리스너 장비 유형으로 **저장**([endpoint.go](../../services/ingest/go/internal/recv/endpoint.go) 22~24행). architecture.md §4.1은 "격리 큐 + 알림"이었고 지표 설명도 "격리 큐"([ops-metrics.yaml](../../spec/openapi/ops-metrics.yaml) `quarantined_events_total`) | 문서끼리 불일치 | 작업자가 추측 | 저장 + 미등록 목록·알림(IC-R5). **architecture.md는 이 PR에서 고쳤다.** 지표 설명은 S5 | S5, D4 |
| 7 | 처음 보는 로그 종류(`unknown_module`): 원본 미저장(2026-12-03 결정) vs [parse-rules.json](../../schema/parsers/parse-rules.json) `notes` "격리 큐" | 불일치. 결정대로면 펌웨어 업데이트로 새 종류가 생기면 등록 전까지 소리 없이 유실, 법적 보관 공백 | 감사·사고 조사 때 그 기간 로그가 없다 | 원본 7일 격리 보관 + 재처리(§4.10). **ADR-0011·log-onboarding.md·parse-rules.json notes는 이 PR에서 고쳤다** | S5 → D4 · H9 · J11 |
| 8 | 포맷 버전도 리스너당 하나 — `ListenerSpec.format_version`(1393행) | 펌웨어가 섞인 장비를 한 리스너로 못 받는다 | 업그레이드 과도기에 일부 장비 파싱 실패 | 로그 유형이 버전을 가진다, 장비별 선택(§4.3) | 1과 함께 |
| 9 | 시간대가 파서 정의의 기본값 — `default_timezone: "UTC"`(xtg·dpx·aips 파서 정의) | RFC 3164 등은 시간대·연도가 없다 | 한국 시간 장비의 로그가 9시간 어긋나 저장 | 장비별 시간대(IC-R8) | S5 → H9 → D4 (연도 보정은 `PN`) |
| 10 | HTTP 수집도 출발지 IP로만 식별 — [http.go](../../services/ingest/go/internal/recv/http.go) 155행. 인증은 단계 2 선언만([ingest.yaml](../../spec/openapi/ingest.yaml) 68·130행) | 프록시 뒤면 모두 한 IP. 누구나 보낼 수 있다 | 위조 로그 주입 | 장비별 토큰 필수(IC-R17) | S5 → H9 → D4 |
| 11 | TLS 리스너는 인증서 프로필 이름만, 인증서는 설정 파일 | 화면에서 인증서를 관리할 수 없다 | 인증서 교체에 셸 접근 필요 | 단계 2(IC-D9) | 단계 2 |
| 12 | 미등록 후보 카운터: ADR-0011 결정 8은 "server 메모리", D3 산출물은 ingest(`Table.Snapshot()`), 내보낼 지표 경로 없음 | 위치·합산 방법 미정 | Log types 화면이 후보를 못 받는다 | ingest가 세고 server가 모은다(IC-D5). ADR-0011은 이 PR에서 고쳤다 | S5 → D4 · H9 |
| 13 | 실행 중 등록한 모듈은 `by_module` 지표에 없다(D3 남은 문제 4) | 모듈 목록이 기동 때 고정 | 새 로그 유형의 처리량이 안 보인다 | 지표의 모듈 목록을 스냅샷과 함께 바꾼다 | S5 → D4 |
| 14 | 사용자 정의 장비 유형(1000+)을 ingest 컴파일러가 모른다(D3 남은 문제 5) | 콘텐츠 팩 장비 유형만 받는다 | 타사 장비 등록 불가 | 스냅샷에 `device_types[]` | H9 + D4 |
| 15 | server→ingest 전달 경로가 없어 D3 `Applier`가 `app`에 붙지 않았다(D3 남은 문제 1) | 실행 중 반영이 동작하지 않는다 | J5 화면에서 "적용"해도 ingest가 모른다 | §4.5(IC-D6) | S5 → H9 + D4 |
| 16 | 장비별 마지막 수신 시각을 server가 주지 않는다(J10 남은 문제 3) | – | 장비 하나가 끊겨도 같은 유형 다른 장비가 보내면 안 보인다 | IC-R10 | S5 → D4 · H9 → J11 |
| 17 | 테스트 로그 API가 spec에 없다(목 서버에만), H6 loadgen API가 제품 빌드에 있다(J10 남은 문제 1·4) | 상한을 server가 강제하지 않는다 | 제품 콘솔에서 부하 도구로 임의 주소에 보낼 수 있다 | IC-R16, IC-R20 | S5 → H9 / H10 |
| 18 | Status 화면이 못 보이는 지표: 모듈별 파싱 실패·부분 파싱, 수신 단계 지연, DB 상태·남은 보관 기간(J10 남은 문제 10~12) | ops-metrics spec에 없다 | 장애 원인을 화면에서 못 찾는다 | IC-R11 | S5 → D4 · H9 → J11 |

---

## 6. 결정 기록

> 쉬운 요약: 이미 정해져서 이 명세가 따르는 것. 6.1은 이 명세 이전의 결정, 6.2는 이 명세를 확정하면서 정한 것.

### 6.1 이전 결정

| 날짜 | 결정 | 출처 |
|---|---|---|
| 2026-12-03 | OCSF 1.10.0 기준, 저장은 평탄화 이름, `module_id`는 내부 키로 유지. 화면에서 새 로그를 실행 중 매핑으로 등록 | [ADR-0011](../adr/0011-ocsf-conformance.md) §1·§8·§9 |
| 2026-12-03 | 레코드의 사용자 매핑 버전 = `schema_version`과 합친 **전역 리비전 하나** | ADR-0011 결정 6 |
| 2026-12-03 | 사용자 등록 번호는 10억 이상(`module_id`·`field_id`) | ADR-0011 결정 7 |
| 2026-12-03 | ~~처음 보는 로그 종류는 원본을 저장하지 않는다~~ → **2026-12-06 IC-D1로 바뀜**(원본 7일 격리 보관). 후보 카운터(1,000개 상한)·SSE 실시간 보기·초안 샘플(20건·64 KiB)은 그대로 | ADR-0011 결정 8, [log-onboarding.md §2.1](../ui/log-onboarding.md) |
| 2026-12-03 | 자동 매핑 제안은 규칙 기반부터 | ADR-0011 결정 9 |
| 2026-12-06 | ADR-0011 승인 | ADR-0011 머리, PR #126 |
| 2026-12-06 | 로그 형식은 표준 형식을 모두: syslog 봉투(RFC 3164·5424·자동) + 본문(CSV RFC 4180·LEEF 1.0/2.0·CEF·kv·JSON) | A10, PR #122·#125, ADR-0011 결정 10 |
| 2026-12-06 | 장비 유형은 한 단계(제품 계층 없음): NGFW·IPS·DDOS·ATP·EPP·SYSTEM, 내장 코드 1~999, 사용자 정의 1000+, 이름 규칙, `OTHER` 예약 | A8·A9, [device-type.json](../../schema/dictionaries/device-type.json) |
| 2026-12-06 | OCSF 확장 이름 `secdev`, 벤더 이름 `Clips, Inc.`(사전 한 곳에만) | ADR-0011 결정 1, A9 |
| 2026-12-06 | 콘솔 메뉴: Dashboard·Search·Analysis·Monitor·Report·System. 수신 설정은 System › Ingestion(Listeners·Log types·Status)과 System › Devices. Status = 파이프라인 전 구간 한 화면 | J10, PR #129 |
| 2026-12-06 | 부하 생성(loadgen)은 개발 전용. 콘솔은 리스너 행의 "테스트 로그 보내기"만(자기 리스너, ≤1,000건, ≤100 EPS) | J10 결정 2a·2b |
| 2026-12-06 | 기능 영역별 살아 있는 명세(`docs/spec/`), 확정된 절만 구현. 첫 영역 = 수신 설정 | 사용자 결정, [README.md](README.md) |
| 기존 | 설정 메타데이터는 PostgreSQL, 변경 전파는 `LISTEN/NOTIFY`(Redis 대체), 이력은 PostgreSQL 밖 | [ADR-0010](../adr/0010-metadata-store.md) |
| 기존 | 로그 본문·HTTP 본문의 테넌트·장비 값은 읽지 않는다(위조 가능) | [ingest.yaml](../../spec/openapi/ingest.yaml) "장비 식별과 테넌트" |

### 6.2 이 명세의 결정 (2026-12-06, 사용자: 전부 추천대로)

기본 구조: **리스너 = 포트·프로토콜만, 장비 유형·로그 형식은 장비 등록에서, 장비는 리스너에 묶지 않는다**(§4.1).

| ID | 질문 | 결정 | 이유 |
|---|---|---|---|
| **IC-D1** | 처음 보는 로그 종류의 원본 | **원본만 짧게 격리 보관**: 7일, 용량 상한 1 GiB(ingest당), 관리자만 조회, 등록 후 재처리 가능(§4.10). **2026-12-03 결정(원본 미저장)을 바꾼다** — *S28 주석: "관리자만 조회"는 access.md v1에서 보기 권한(세 계정 종류 모두, AC-D1)으로 읽는다. 원본을 검색·전송에 쓰지 않는 취지는 그대로다* | 원본 미저장이면 펌웨어 업데이트로 새 종류가 생길 때 등록 전까지 소리 없이 유실되고 법적 원본 보관에 공백이 생긴다. 짧은 기간·관리자만으로 개인정보를 오래 남기지 않는다는 원래 취지는 지킨다 |
| IC-D2 | 미등록 장비의 로그 | **저장**(`device_id = 0`, 미등록 표시) + 미등록 목록·알림. 격리 큐 없음 | 지금 코드와 같고, 등록을 깜빡해도 로그가 남는다. SaaS(단계 5)에서는 인증 주체가 테넌트를 정하므로 그때 다시 본다 |
| IC-D3 | 미등록 장비 줄의 로그 유형 | **syslog 봉투만 읽고 본문은 원문 저장** | 장비 중립이고 빠르다. 여러 파서 시험은 비싸고 오판한다 |
| IC-D4 | 호스트 이름·헤더 장비 ID 식별 | **장비별로 켜고, 켤 때 허용 출발지(IP·CIDR)를 함께** | NAT·중계 뒤 장비를 가르면서 호스트 이름 위조를 막는다 |
| IC-D5 | 미등록 출발지·처음 보는 로그 종류 카운터 위치 | **ingest가 상한 있는 표로 세고 지표로 내보냄 → server가 ingest 여럿을 합산** | 데이터가 있는 곳에서 세면 싸고, server가 잠시 꺼져도 수가 남는다 |
| IC-D6 | server → ingest 전달 | **가져가기 + 변경 알림(long-poll)**, 묶음은 D3 `Bundle` | 기동 복원·평상시·복구가 한 경로, ingest가 DB를 모른다 |
| IC-D7 | HTTP 수집 토큰 | **이 명세 구현과 함께 필수**(없으면 401) | 프록시 뒤면 IP로 장비를 못 가르고 누구나 보낼 수 있다 |
| IC-D8 | 장비별 마지막 수신 시각 | **실시간은 ingest 지표 → server 메모리, 이력은 ClickHouse 요약** | "지금 끊겼나"는 초 단위, "마지막으로 받은 날"은 재기동 뒤에도 남아야 한다 |
| IC-D9 | TLS 인증서 화면 관리 | **단계 2** | 인증서 키 저장·교체·권한은 따로 설계할 일 |
| IC-D10 | 설정 파일의 `listeners`·`devices` | **첫 기동 씨앗으로만**(DB가 비었을 때 한 번, 이후 무시 + 경고) | 개발·벤치는 파일로 바로 뜨고, 제품은 DB가 기준 |
| IC-D11 | 리비전 개수 | **장비·리스너·로그 유형 공통 하나** | 장비가 가리키는 로그 유형이 항상 같은 판에 있다 |
| IC-D12 | 리비전 시작값 | **콘텐츠 `schema_version` + 1**(지금 4), 팩이 오르면 바닥 + 1로 건너뜀 | 하나의 증가 수열이라 비교가 단순 |
| IC-D13 | ops-metrics 보완 범위 | **한 spec PR(S5)로**: 모듈별 파싱 실패·부분 파싱, 수신 단계 지연 p99, 실행 중 등록 모듈 `by_module`, 장비별 수신, 리비전 적용 상태, 미등록·후보 카운터, 격리 보관 사용량, DB 상태, 남은 보관 기간 | 화면(J10)이 자리를 이미 만들어 두었다 |
| IC-D14 | 장비 삭제 시 저장된 로그 | **로그는 그대로**, 장비는 "삭제됨"으로 남김 | 로그는 보관 정책이 정한다. 장비 이름 표시가 유지된다 |

이 결정으로 함께 고친 문서(PR #130): [architecture.md §4.1](../architecture.md#41-clips-ingest)(장비 식별·격리 문구), [ADR-0011](../adr/0011-ocsf-conformance.md) 결정 8, [log-onboarding.md](../ui/log-onboarding.md) §2.1·§9.2, [parse-rules.json](../../schema/parsers/parse-rules.json) `notes`(콘텐츠 값·`schema_version`은 그대로).

### 6.3 S16 결정 (2026-12-10, lead)

| ID | 질문 | 결정 | 이유 |
|---|---|---|---|
| **IC-D15** | 한 장비가 형식 여럿을 보낼 때(ATP CSV + LEEF) | **파서 정의의 형식 묶음 + 줄 머리 바이트 비교**(§4.3.1). 장비의 로그 유형은 하나 | 장비를 형식별로 두 번 등록하면 출발지 IP가 같아 식별(§4.2)이 둘 중 하나만 고른다. 로그 유형에 파서를 여럿 걸면 로그 유형 계약(log-onboarding.yaml `LogType`, 파서 하나)이 바뀐다. 정규식 조건은 비용·되돌림 위험(AGENTS.md §5.6). 정해진 비교 둘(`starts_with`·`contains within`)이면 LEEF·CEF·JSON(`{`)·syslog(`<`) 머리를 모두 가를 수 있다 |

대안 비교:

| 후보 | 판단 |
|---|---|
| (a) **묶음 + 바이트 비교 (고름)** | 콘텐츠만으로 표현, 장비 중립, 비용 상한, 로그 유형·장비 대장 계약 그대로 |
| (b) 장비를 형식별로 두 번 등록 | 버렸다 — 같은 출발지 IP를 두 장비가 가질 수 없다(식별 키 유일) |
| (c) 로그 유형에 파서 목록 | 버렸다 — 로그 유형 API·화면·리비전 계약이 바뀌고, 고르는 규칙은 결국 (a)와 같은 조건이 필요하다 |
| (d) 실패하면 다음 파서로 다시 파싱 | 버렸다 — 줄마다 파싱 여러 번(비용 배수), 부분 성공을 성공으로 오판한다(IC-D3과 같은 이유) |

### 6.4 v2 결정 (2026-12-21, S21 — MVP 목표 v2·점검 결정)

| ID | 결정 | 출처 |
|---|---|---|
| IC-D16 | **MVP 밖 표시**: IC-R16 리스너 테스트 로그, IC-R18 격리분 재처리, IC-R11 세부 지표. IC-R17 HTTP 수집·IC-R21 여러 형식은 구현된 대로 유지하되 MVP 판정 대상이 아니다. 지우지 않는다 | MG IN-G2·G4, SY-G1. 점검 a-datapath §6.1 |
| IC-D17 | **설정 내보내기·가져오기(IC-N10)는 MVP**다. 단계 2였던 표기를 고친다 | MG SY-G4 ●. 점검 a-datapath §6.2 |
| IC-D18 | 미등록 출발지 **알림**(IC-R5)은 알람 구현 때 기본 알람으로 만든다. 지금 범위는 목록·바로 등록 | MG IN-K2, AL-G1. 점검 a-datapath §6.2 |
| IC-D19 | 등록 흐름을 **화면 3개·5분**으로 줄이는 것이 목표다(§2.1). 장비 등록 화면에서 적용·첫 수신을 바로 보인다 | MG IN-K1 |
| IC-D20 | TLS **수신**은 단계 2로 둔다(IC-D9 그대로) — MG IN-G5 ○와 충돌 없음. 로그 **전송**(forwarder)의 TLS는 별도 영역(forwarding.md) | MG IN-G5, FW-G2 |

---

## 7. 미결정

> 쉬운 요약: v1 기준으로 남은 질문은 **없다.** 새 질문은 `IC-Q15`부터 번호를 붙이고, 답이 오면 §6에 `IC-D15`로 옮긴다.

구현 중 따로 정할 세부(명세의 결정을 바꾸지 않는 것)는 작업 문서의 "결과" 절에 적는다: 격리 파일 형식, long-poll 대기 시간, 상한 수치의 spec 표기.

---

## 8. 구현 작업과 순서

> 쉬운 요약: 계약(spec)을 먼저 정하고, server와 ingest를 나란히 만든 뒤, 화면을 실제 서버에 붙인다. loadgen 빼기는 따로 언제든.

```
S5 (spec) ──┬──▶ H9 (server: 장비 대장·설정 저장·리비전·스냅샷) ──┐
            └──▶ D4 (ingest: 가져가기·식별·실행 중 반영·격리) ────┴──▶ J11 (web 실제 연결)
H10 (loadgen 제품 빌드 제외) — 선행 없음
```

| ID | 내용 | 선행 | 맡는 요구사항 |
|---|---|---|---|
| [S5](../plan/tasks/S5.md) | spec: 장비·리스너·장비 유형·설정 스냅샷·격리분 API, ops 지표 보완, 테스트 로그 API, HTTP 토큰 | 이 명세 v1 | §4.8 전부, IC-R11, IC-N3 |
| [H9](../plan/tasks/H9.md) | server: 장비 대장, 설정 저장, 리비전, 변경 알림, 스냅샷 제공, 미등록·후보 합산, 장비별 수신, 테스트 로그 | S5 | IC-R2·R3·R5·R10·R12·R15·R16·R19 |
| [D4](../plan/tasks/D4.md) | ingest: 스냅샷 가져가기·기동 복원, 장비 식별, 실행 중 반영(D3 연결), 미등록 처리, 원본 격리 보관·재처리, 토큰, 지표 | S5 (H9와 병렬, 통합 시험은 H9 뒤) | IC-R1·R4·R6·R8·R9·R13·R14·R17·R18 |
| [J11](../plan/tasks/J11.md) | web: System › Devices·Listeners·Log types(격리분)·Status·Monitor › Devices를 실제 API에 연결 | H9·D4 (목 서버로는 S5 뒤 시작 가능). J10은 충족(#129) | §4.9 |
| [H10](../plan/tasks/H10.md) | server: loadgen API 제품 빌드 제외 | 없음 | IC-R20 |
| [S16](../plan/tasks/S16.md) | spec: 형식 묶음·줄 모양 고르기(§4.3.1), 지표 `shape_unmatched_total` | A23 PR 2 | IC-R21, IC-D15 |
| D6 | ingest: 묶음 컴파일·줄 모양 고르기(할당 없음)·거절·지표 + schema: 생성기 검증, 거절 이유, ATP `mds-leef2-v1`·vm_callback 매핑·골든 | S16 | IC-R21 |
