# 수신 설정 명세 (ingest-config)

| 항목 | 값 |
|---|---|
| 상태 | **초안** (lead, 2026-12-06) — 사용자 검토 전. 구현에 쓰지 않는다 |
| 접두어 | `IC` (기능 `IC-R*`, 비기능 `IC-N*`, 미결정 `IC-Q*`) |
| 틀 | [README.md](README.md) |
| 관련 ADR | [0002 테넌트](../adr/0002-organization-tenant-hierarchy.md), [0004 장비 모델](../adr/0004-device-model-and-connector.md), [0005 PostgreSQL 스키마 분리](../adr/0005-postgresql-schema-separation.md), [0008 이름](../adr/0008-api-and-naming-conventions.md), [0009 장비 중립](../adr/0009-data-engine-device-neutrality.md), [0010 메타데이터 저장소](../adr/0010-metadata-store.md), [0011 OCSF](../adr/0011-ocsf-conformance.md) |
| 관련 문서 | [architecture.md §4.1](../architecture.md#41-clips-ingest), [ui/log-onboarding.md](../ui/log-onboarding.md), ui/navigation.md(J10, [PR #129](https://github.com/life-coding/clips/pull/129) 병합 전 — 병합 뒤 `../ui/navigation.md`), [tasks/D3.md](../plan/tasks/D3.md) |
| 관련 계약 | [spec/openapi/ops-metrics.yaml](../../spec/openapi/ops-metrics.yaml)(리스너·지표), [ingest.yaml](../../spec/openapi/ingest.yaml)(HTTP 수집), [log-onboarding.yaml](../../spec/openapi/log-onboarding.yaml)(로그 유형 등록) |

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

---

## 1. 목적과 범위

> 쉬운 요약: "어떤 장비가, 어느 문으로, 어떤 모양의 로그를 보내는지"를 관리자가 화면에서 등록하고,
> 그 설정이 한 곳에 저장되어 수신 프로세스에 끊김 없이 반영되게 한다.

| 다룬다 | 다음 문서로 넘긴다 |
|---|---|
| 장비 등록(식별 키, 장비 유형, 로그 유형, 시간대) | 파서·매핑 형식의 세부, 파싱 실패 규칙 → 파싱·정규화(`PN`) |
| 리스너(프로토콜·포트·바인드·TLS 프로필·상한) | Journal 레코드·세그먼트 → Journal(`JN`) |
| 로그 유형의 **선택**(어느 장비에 어느 로그 유형) | ClickHouse 적재·보관 기간 → 저장(`ST`) |
| 미등록 장비·처음 보는 로그 종류를 어떻게 다루나 | 검색 화면 → 검색·통계(`SS`) |
| 설정의 저장(단일 기준)과 ingest로의 전달, 실행 중 반영, 기동 시 복원 | 장비 관리 연결(`logging.configure` 커넥터, ADR-0004) → 단계 2 |
| 수신 상태 화면(System › Ingestion › Status)이 필요로 하는 지표 | TLS 인증서 관리 화면 → 단계 2 (IC-Q9) |

---

## 2. 사용자 시나리오

> 쉬운 요약: 관리자가 실제로 하는 네 가지 일. 각 단계 끝의 `IC-R*`는 그 단계가 기대는 요구사항이다.

### 2.1 장비를 등록하고 로그가 검색에 보이기까지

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
| 1 | Status에서 "처음 보는 로그 종류" 경고를 본다 | 등록 장비인데 로그 유형이 맞지 않는 줄을 센다(후보별 카운터) | IC-R9 |
| 2 | System › Ingestion › Log types에서 후보를 고르고 샘플을 고른다 | 원본 샘플을 보인다(IC-Q1에 따라 실시간 또는 격리 보관분) | IC-R9 |
| 3 | 자동 제안을 받아 매핑을 고치고 미리보기 후 적용 | 로그 유형을 저장하고 리비전을 올린다 → ingest 반영 | IC-R7, IC-R13 |
| 4 | 장비의 로그 유형을 새것으로 바꾼다(필요하면) | 장비 단위로 바뀐다. 같은 장비 유형의 다른 장비는 그대로 | IC-R6 |

### 2.3 미등록 장비 처리

| # | 관리자 | 시스템 | 요구사항 |
|---|---|---|---|
| 1 | Status·Monitor › Devices의 "미등록 장비 N" 타일을 누른다 | 미등록 출발지 표(출발지 IP·호스트 이름·헤더 장비 ID·받은 리스너·건수·처음·마지막 시각·짐작한 장비 유형)를 보인다 | IC-R5 |
| 2 | 행의 "이 장비 등록" | 등록 화면이 위 값으로 채워져 열린다 | IC-R3 |
| 3 | 저장 | 그 출발지가 미등록 목록에서 빠지고, 이후 로그는 그 장비로 저장된다. **등록 전 로그는 `device_id = 0`으로 이미 저장돼 있다**(IC-Q2 추천안) | IC-R5 |

### 2.4 장애 확인 (System › Ingestion › Status)

| 증상 | 화면에서 보는 곳 | 필요한 지표 | 요구사항 |
|---|---|---|---|
| 로그가 안 들어온다 | 수신 단계 → 리스너별 EPS·오류, 장비별 마지막 수신 | 리스너 카운터(있음), 장비별 마지막 수신(**없음**) | IC-R10 |
| 들어오는데 검색이 안 된다 | 파싱 단계 → 실패·부분 파싱·모듈별 | 전체 합(있음), **모듈별 실패·부분(없음)** | IC-R11 |
| 늦게 보인다 | 단계별 지연 p99 | Journal·저장 지연(있음), **수신 단계 지연(없음)** | IC-R11 |
| 설정을 바꿨는데 반영이 안 됐다 | 설정 리비전: server 리비전 vs ingest 적용 리비전 | **없음** | IC-R15 |
| 디스크가 찰 것 같다 | Monitor › System | 일 사용량(있음), **남은 보관 기간·DB 상태(없음)** | IC-R11 |

---

## 3. 요구사항 (SRS)

> 쉬운 요약: "무엇을 해야 하나"의 목록. R은 기능(할 일), N은 품질(얼마나 빨리·안전하게·오래).

### 3.1 기능 요구사항

| ID | 요구사항 | 근거 |
|---|---|---|
| IC-R1 | 리스너는 **프로토콜·바인드·포트·TLS 프로필·수신 버퍼**만 가진다. 장비 유형·로그 포맷 버전을 갖지 않는다. 한 리스너로 여러 장비 유형이 섞여 들어와도 된다 | 점검 1·8, navigation.md §3.2-3 |
| IC-R2 | 리스너를 화면·API로 추가·수정·중지·삭제할 수 있고 **저장된다**. 재기동하면 저장된 리스너가 그대로 열린다 | 점검 3 |
| IC-R3 | 장비를 화면·API로 등록·수정·삭제한다. 가진 것: 이름, 장비 유형, `tenant_id`·`site_id`, 식별 키(출발지 IP 목록·syslog 호스트 이름·헤더 장비 ID), 식별 방법 선택, 로그 유형, 시간대, HTTP 수집 토큰(HTTP로 보내는 장비만), 사용 여부 | 점검 2, ADR-0004 §로그 매칭 |
| IC-R4 | ingest는 받은 줄마다 **§4.2 순서**로 장비를 식별하고 레코드에 그 장비의 `tenant_id`·`site_id`·`device_id`·장비 유형을 붙인다 | 점검 5, ADR-0002 |
| IC-R5 | 식별되지 않은 출발지는 **저장하되**(`device_id = 0`, 미등록 표시) 미등록 출발지 목록에 남기고 알림을 낸다. 목록에서 바로 등록할 수 있다 | 점검 6 (IC-Q2) |
| IC-R6 | 파서·매핑은 **장비 → 장비 유형 → 기본** 순으로 고른다. 장비 단위로 바꿀 수 있다. 리스너의 장비 유형은 쓰지 않는다(미등록 장비의 기본 로그 유형은 IC-Q3) | 점검 1·8 |
| IC-R7 | 로그 유형(사용자 등록분 포함)은 화면에서 등록·적용·되돌리기 할 수 있다 (J5 흐름 그대로) | ADR-0011 §9, log-onboarding.md |
| IC-R8 | 장비마다 **시간대**를 정한다. 시각에 시간대가 없는 형식(RFC 3164 등)은 장비 시간대로 해석한다. 정하지 않으면 어플라이언스 시간대 | 점검 9 |
| IC-R9 | 등록 장비가 보낸 줄이 로그 유형에 맞지 않으면(처음 보는 로그 종류) 후보별로 세고, 관리자가 원본을 보고 등록할 수 있다. 원본 처리는 IC-Q1 | 점검 7, ADR-0011 결정 8 |
| IC-R10 | server는 **장비별** 마지막 수신 시각·최근 EPS·상태(수신 중·끊김·받은 적 없음)를 준다 | J10 남은 문제 3 |
| IC-R11 | 수신 상태 화면용 지표: 모듈별 파싱 실패·부분 파싱, 수신 단계 지연, DB 상태, 남은 보관 기간 | J10 남은 문제 10~12 |
| IC-R12 | 수신 설정(장비·리스너·로그 유형·사용자 장비 유형)의 **단일 기준은 server의 PostgreSQL**이다. 설정 파일은 기동 부트스트랩 값(설정 저장소 주소, 내부 포트 등)만 가진다 | 점검 4, ADR-0010 |
| IC-R13 | 설정이 바뀌면 리비전이 오르고, ingest는 재기동 없이 **배치 경계에서 한 번에** 새 설정으로 바꾼다. 반쯤 적용된 상태가 없다 | D3 |
| IC-R14 | ingest는 기동할 때 마지막 설정을 복원한다. server에 닿지 못해도 마지막으로 적용한 스냅샷으로 수신을 시작한다 | IC-N7 |
| IC-R15 | 화면은 "server 리비전 / ingest마다 적용한 리비전 / 적용 실패 이유"를 보인다 | §2.4 |
| IC-R16 | 리스너에 테스트 로그를 보낼 수 있다(그 리스너로만, 1,000건 이하, 100 EPS 이하, **server가 강제**) | J10 결정 2a·남은 문제 1 |
| IC-R17 | HTTP 수집은 **장비별 토큰**으로 장비를 식별한다. 토큰 없는 요청은 거절한다(단계 2 기본값, IC-Q7) | 점검 10 |

### 3.2 비기능 요구사항

| ID | 분류 | 요구사항 | 근거 |
|---|---|---|---|
| IC-N1 | 성능 | 장비 식별·파서 선택은 줄마다 **할당 없이** 정수 표 조회로 한다(맵 조회 1~2번). 문자열을 만들지 않는다 | AGENTS.md §5.6 |
| IC-N2 | 성능 | 설정 교체는 수신을 멈추지 않는다. 교체 중 버림 0건. 교체 비용은 수신 경로 밖(별도 고루틴)에서 낸다 | D3 원자 교체 |
| IC-N3 | 성능 | 상한(초안): 장비 10,000대, 장비당 식별 키 32개, 리스너 32개(기존 `data.ingest.listeners.max`), 로그 유형은 D3 상한(`mapcompile/limits.go`) | 추정 — 어플라이언스 규모 |
| IC-N4 | 보안 | 로그 본문·HTTP 본문의 `tenant_id`·`site_id`·`device_id`는 **읽지 않는다**(위조 가능). 테넌트는 장비 등록에서만 온다 | ingest.yaml "장비 식별과 테넌트" |
| IC-N5 | 보안 | 호스트 이름·헤더 장비 ID 식별은 위조할 수 있으므로 **장비별로 켜고**, 켤 때는 허용 출발지(IP·CIDR)를 함께 둘 수 있다(IC-Q4) | 점검 5 |
| IC-N6 | 보안 | 설정 변경은 관리자 권한(ADR-0003)과 감사 이벤트(ADR-0006, 변경 전후)를 남긴다. 토큰·인증서 키는 API 응답·로그에 내보내지 않는다(저장은 해시) | coding-rules.md, AGENTS.md §8 |
| IC-N7 | 가용성 | server·PostgreSQL이 멈춰도 ingest는 마지막 스냅샷으로 계속 받는다. 설정만 못 바꾼다 | 수신 유실 방지 |
| IC-N8 | 운영 | 설정 반영 지연(저장 → 모든 ingest 적용) 목표 **5초 이내**(초안) | 추정 |
| IC-N9 | 운영 | 스냅샷은 검증한 뒤에만 적용한다. 검증 실패면 앞 스냅샷을 유지하고 이유를 server에 보고한다 | D3 `Applier` |
| IC-N10 | 운영 | 설정은 내보내기·가져오기(백업·복원, 어플라이언스 교체)가 된다 | 추정 — 단계 2 |
| IC-N11 | 중립성 | 장비 유형·로그 유형은 **데이터**다. ingest 코드에 장비 유형별 분기를 두지 않는다 | ADR-0009 |
| IC-N12 | 이름 | API 경로·설정 키·DB 스키마에 제품명을 쓰지 않는다 | ADR-0008 |

---

## 4. 설계 (SDS)

### 4.1 개념 모델

> 쉬운 요약: 장비 = **누가** 보내나, 리스너 = **어디로** 받나, 로그 유형 = **어떻게** 읽나. 셋은 서로 독립이고 **장비가 로그 유형을 고른다.**
> 리스너는 문일 뿐이라 누가 들어오는지 모른다.

```
  [리스너]  UDP/TCP 514, HTTP 8080 …   ── 포트·프로토콜만
      │ 줄 + 출발지 IP
      ▼
  [장비 식별]  syslog 호스트 이름·헤더 장비 ID → 출발지 IP → 미등록     (§4.2)
      │ device_id, tenant_id, site_id
      ▼
  [로그 유형 선택]  장비 → 장비 유형 → 기본                            (§4.3)
      │ 파서 + 매핑 + 시간대
      ▼
  파싱 → OCSF 정규화 → Journal → 저장
```

| 대상 | 질문 | 가진 것 | 어디서 관리 | 저장 (ADR-0005 스키마) |
|---|---|---|---|---|
| 장비 | 누가 | 이름, 장비 유형, tenant·site, 식별 키, 로그 유형, 시간대, 토큰 | System › Devices | `device` |
| 리스너 | 어디로 | 프로토콜·바인드·포트·TLS 프로필·버퍼·사용 여부 | System › Ingestion › Listeners | `data` |
| 로그 유형 | 어떻게 | 파서 정의 + 매핑(버전·활성판) | 기본 제공(`schema/`) + System › Ingestion › Log types | `data` |
| 장비 유형 | 무엇의 종류 | 코드, 이름, 기본 로그 유형 | 기본 제공 + 사용자 정의(코드 1000+) | `data`(사용자분) |

**J10 초안(navigation.md §3.2-1)과의 차이:** J10은 "장비가 리스너를 고를 수 있다"를 두었다. 이 명세는 **장비를 리스너에 묶지 않는다** — 장비는 어느 리스너로 보내도 같은 장비다.
그래서 J10 남은 문제 5("등록 장비가 다른 리스너로 보내면?")는 **생기지 않는다.** 포트를 바꿔 끼어드는 위험은 출발지 IP·토큰으로 막는다(IC-N5, IC-R17).

### 4.2 장비 식별 순서

> 쉬운 요약: 로그가 오면 "이게 누구 로그지?"를 정한다. 로그 안에 적힌 이름(가장 구체적) → 보낸 주소 → 모르면 미등록.

| 순서 | 키 | 어디서 읽나 | 쓰는 경우 | 비고 |
|---|---|---|---|---|
| 1 | **syslog 호스트 이름** 또는 **헤더 장비 ID** | 호스트 이름: syslog 봉투(RFC 3164·5424 HOSTNAME, [scan/envelope.go](../../services/ingest/go/internal/parse/scan/envelope.go)) — 모든 형식에 공통이라 장비 중립. 헤더 장비 ID: 로그 유형이 "장비 ID 칸"을 지정한 경우 그 칸 | 중계 서버·NAT 뒤에서 여러 장비가 같은 IP로 보낼 때 | **장비별로 켠다.** 켠 장비만 이 표에 들어간다(IC-N5) |
| 2 | **출발지 IP** (HTTP는 **토큰**) | 소켓의 출발지 주소 / HTTP 헤더의 토큰 | 대부분의 장비 | 지금 구현은 이것만 있다 |
| – | 맞는 것 없음 | – | – | **미등록**: `device_id = 0`, 미등록 플래그, 미등록 출발지 목록에 기록(IC-R5) |

규칙

1. 장비마다 **식별 방법**을 고른다: `IP만`(기본) / `호스트 이름 우선, 없으면 IP` / `헤더 장비 ID 우선, 없으면 IP`.
2. 한 키(IP·호스트 이름·헤더 ID·토큰)는 한 테넌트 안에서 장비 하나에만 속한다. 등록할 때 막는다(대소문자 무시).
3. 헤더 장비 ID는 본문 안에 있으므로 **파서를 먼저 골라야** 읽을 수 있다. 그래서 헤더 장비 ID 식별은 "출발지 IP로 1차 후보(중계 서버 등)를 고르고 → 그 후보의 로그 유형으로 파싱 → 장비 ID 칸으로 실제 장비를 다시 정한다"의 두 단계다(IC-Q4).
4. 식별 표는 정수 키(IP는 16바이트 배열, 문자열 키는 해시)로 만든다. 문자열 비교는 해시 충돌 확인 때만 한다(IC-N1).

### 4.3 파서(로그 유형) 선택

> 쉬운 요약: 장비에 로그 유형을 정해 두었으면 그것, 아니면 장비 유형의 기본값. 리스너는 관여하지 않는다.

| 순서 | 출처 | 예 |
|---|---|---|
| 1 | 장비에 직접 정한 로그 유형 | 장비 "본사 FW-2" → 사용자 등록 "NGFW 펌웨어 4.x" |
| 2 | 장비 유형의 기본 로그 유형 | NGFW → `xtg-syslog-csv-v1` |
| 3 | 기본(장비를 모를 때) | IC-Q3: **추천 = 표준 syslog 봉투만 읽고 본문은 원문 그대로 저장** |

- 한 로그 유형 안에서 `module_id`로 세부 종류를 가른다(기존 파서 정의 `select`, [parse-rules.json](../../schema/parsers/parse-rules.json)). 이 단계에서 맞는 모듈이 없으면 "처음 보는 로그 종류"(IC-R9)다.
- **포맷 버전(format_version)은 리스너가 아니라 로그 유형이 가진다.** 펌웨어가 섞인 장비들은 장비마다 다른 로그 유형을 고르면 된다(점검 8 해소).
- 시간대: 파서 정의의 `default_timezone`(예: [xtg-syslog-csv-v1.json](../../schema/parsers/xtg-syslog-csv-v1.json) `"UTC"`)보다 **장비 시간대가 앞선다**. 시각 안에 시간대가 있으면(RFC 5424, ISO 8601) 그 값이 가장 앞선다. RFC 3164는 연도도 없으므로 수신 시각의 연도를 쓰고 12월/1월 경계를 보정한다(세부는 `PN` 문서).

### 4.4 데이터 모델 (표 초안)

> 쉬운 요약: PostgreSQL에 들어갈 표의 초안. 칸 이름·타입은 spec PR·마이그레이션에서 확정한다.

| 표 (스키마) | 주요 칸 | 제약·비고 |
|---|---|---|
| `device.device` | `id`(bigint), `tenant_id`, `site_id`, `name`, `device_type_code`, `log_type_id`(null=장비 유형 기본), `timezone`(IANA 이름, null=어플라이언스), `ident_mode`(`ip`·`hostname_first`·`header_id_first`), `enabled`, `created_at`·`updated_at` | `(tenant_id, name)` 유일. ADR-0004의 모델·펌웨어·시리얼·관리 연결은 단계 2에 칸 추가 |
| `device.device_match_key` | `device_id`, `kind`(`ip`·`cidr`·`hostname`·`header_id`), `value`(정규화된 값) | `(tenant_id, kind, value)` 유일. 장비당 32개 |
| `device.device_token` | `device_id`, `token_hash`, `created_at`, `last_used_at` | 원문은 만들 때 한 번만 보여 준다(IC-N6) |
| `data.listener` | `id`, `name`, `protocol`, `bind`, `port`, `tls_profile`, `recv_buffer_bytes`, `enabled`, `instance`(null=모든 ingest) | `(instance, protocol, bind, port)` 유일 |
| `data.log_type` 외 | J5 `log-onboarding.yaml`의 로그 유형·버전·활성판(`LogType`, `MappingVersion`, activation) | 이미 spec 있음. server 구현 없음 |
| `data.device_type` | `code`(1000+), `name`, `display_name`, `default_log_type_id` | 사용자 정의분만. 내장(1~999)은 콘텐츠 팩 |
| `data.config_revision` | `revision`(bigint), `created_at`, `actor`, `summary` | 한 행씩 증가. 이력 본문은 감사 이벤트로(ADR-0010 §2: PostgreSQL에 이력을 쌓지 않는다) — 최근 N개만 남긴다 |
| (메모리) 미등록 출발지 | 출발지 IP·호스트 이름·헤더 ID·리스너·건수·처음·마지막 시각 | ingest가 상한 있는 표로 세고 server가 모은다(IC-Q5). PostgreSQL에 쓰지 않는다 |
| (메모리 또는 ClickHouse) 장비별 마지막 수신 | `device_id`, 마지막 시각, 최근 EPS | ingest 지표 → server 집계(IC-Q8) |

모든 표에 `tenant_id`를 둔다(ADR-0002, 온프레미스 기본 0). `device` 스키마는 `device-*` 모듈, `data` 스키마는 `data-*` 모듈만 쓴다(ADR-0005 규칙 2).

### 4.5 설정 저장과 ingest 전달

> 쉬운 요약: 설정의 원본은 PostgreSQL 한 곳이다. ingest는 server에서 **번호가 붙은 설정 묶음(스냅샷)**을 가져가고,
> 바뀌었다는 신호를 받으면 바로 다시 가져간다.

**단일 기준:** server의 PostgreSQL(ADR-0010). 지금 설정이 있는 네 곳의 앞날:

| 지금 있는 곳 | 앞으로 |
|---|---|
| ingest 설정 파일의 `listeners`·`devices` | 첫 기동 때 한 번 가져오는 **씨앗 값**으로만 남기거나 없앤다(IC-Q10). 설정 파일엔 부트스트랩 값만 |
| 운영 API(`/internal/listeners`)로 연 리스너 | server API가 PostgreSQL에 쓰고 스냅샷으로 전달한다. `/internal/listeners`의 추가·삭제는 없애고 조회만 남긴다 |
| 빌드 콘텐츠(`schema/` → 생성 코드·콘텐츠 팩) | **바닥**(리비전 = `schema_version`). 사용자 설정이 그 위에 얹힌다 |
| server 등록 매핑(J5 spec) | PostgreSQL `data` 스키마. 스냅샷에 포함 |

**전달 방식 비교**

| 방식 | 어떻게 | 좋은 점 | 나쁜 점 |
|---|---|---|---|
| (가) 가져가기(pull) | ingest가 주기적으로 `GET 스냅샷?since=<리비전>` | 기동 복원과 같은 경로. ingest가 여럿이어도 각자 가져간다. server가 ingest 주소를 몰라도 된다 | 주기만큼 늦다(1~5초 폴링이면 부하 작음) |
| (나) 밀어주기(push) | server가 ingest `/internal/config`에 POST | 즉시 | server가 모든 ingest 주소·상태를 알아야 한다. ingest가 꺼져 있던 동안의 변경은 결국 (가)가 필요하다 |
| (다) LISTEN/NOTIFY | ingest가 PostgreSQL에 직접 붙어 알림을 받는다 | 즉시, ADR-0010이 말한 수단 | **ingest가 DB 자격 증명·스키마를 알아야 한다** → 계층 위반(데이터 경로가 server 모듈 스키마에 직접 접근, ADR-0005 규칙 2). Go ingest에 PG 의존 추가 |

**추천: (가) 가져가기 + 변경 알림.** server 안에서는 PostgreSQL `LISTEN/NOTIFY`로 변경을 알고(ADR-0010 결정 1-2 그대로), ingest에는
"새 리비전 있음" 신호만 내부 경로로 보낸다(SSE 또는 long-poll `GET …/snapshot?wait=30s`). ingest는 신호를 받든 못 받든 같은 가져가기로 스냅샷을 받는다.
이유: 기동 복원·평상시·장애 복구가 한 경로이고, ingest가 DB를 모른다(IC-Q6).

**스냅샷 내용(초안, 본문은 spec PR):** `revision`, `listeners[]`, `devices[]`(식별 키·로그 유형·시간대·토큰 해시), `device_types[]`(사용자분),
`log_types[]`(D3 `Bundle` — [bundle.go](../../services/ingest/go/internal/mapcompile/bundle.go)), 검증용 해시.

**리비전 규칙**

| 규칙 | 이유 |
|---|---|
| 전역 하나(장비·리스너·로그 유형 공통) | 장비가 가리키는 로그 유형과 로그 유형 정의가 언제나 같은 판에서 온다 |
| **콘텐츠 `schema_version`보다 큰 값에서 시작**(지금 바닥 = 3, [columns.json](../../schema/ddl/clickhouse/columns.json)). 콘텐츠 팩이 올라가 바닥이 사용자 리비전을 넘으면 다음 리비전을 바닥 + 1로 올린다 | ADR-0011 결정 6(`schema_version`과 합친 전역 리비전), D3 남은 문제 6 |
| **증가만 한다.** ingest는 지금보다 작거나 같은 리비전을 버린다 | 늦게 온 옛 스냅샷이 새 설정을 덮지 않게 (`Applier`가 이미 단조 증가만 받는다) |
| 레코드의 `schema_version`에는 그 줄을 해석한 스냅샷의 리비전을 적는다 | 어떤 매핑으로 읽었는지 나중에 안다 |

### 4.6 실행 중 반영

> 쉬운 요약: 새 설정은 옆에서 미리 다 만들어 두고, 다음 묶음(배치)을 처리하기 직전에 포인터 하나만 바꾼다. 처리 중인 묶음은 옛 설정으로 끝까지 간다.

| 대상 | 방식 | 재사용 |
|---|---|---|
| 로그 유형(파서·매핑) | 묶음 컴파일 → 불변 표 → 배치 경계 교체 | D3 [`Applier`](../../services/ingest/go/internal/mapcompile/apply.go), [`catalog.Active`](../../services/ingest/go/internal/catalog/active.go)(`atomic.Pointer`) |
| 장비 식별 표 | 같은 방식으로 불변 표를 만들어 `atomic.Pointer`로 교체. 지금은 리스너마다 기동 때 만든다([endpoint.go](../../services/ingest/go/internal/recv/endpoint.go) `NewEndpoint`) | 새로 만든다 |
| 리스너 | 스냅샷과 지금 열린 것을 비교해 **더할 것·뺄 것·바꿀 것**만 처리. 바뀐 것은 새로 열고 옛것을 닫는다(같은 포트면 닫고 연다 — 짧은 빈틈은 UDP drop으로 센다) | 기존 [listenapi.go](../../services/ingest/go/internal/app/listenapi.go)의 열기·닫기 |

순서: 받기 → 검증·컴파일(실패면 앞판 유지, 이유 보고) → 리스너 외 표를 한 번에 교체 → 리스너 차이 반영 → "적용한 리비전" 보고.

### 4.7 기동 시 복원

| 순서 | 동작 |
|---|---|
| 1 | 설정 파일에서 부트스트랩 값(설정 저장소 주소, 내부 포트, Journal 경로)을 읽는다 |
| 2 | 콘텐츠 팩(빌드 내장)을 바닥으로 싣는다 |
| 3 | server에서 최신 스냅샷을 가져온다 |
| 4 | 못 가져오면 **로컬에 남긴 마지막 스냅샷**(적용할 때마다 디스크에 쓰고 해시를 붙인다)을 싣는다 |
| 5 | 둘 다 없으면(첫 설치) 설정 파일의 씨앗 리스너만 열고 모든 출발지를 미등록으로 받는다 |
| 6 | 리스너를 연 뒤 server 신호를 기다리며 (가) 경로로 계속 따라간다 |

### 4.8 API 초안 목록

> 경로·동작만. 요청·응답 본문과 오류 코드는 `spec/openapi/`의 별도 PR에서 정한다. 경로에 제품명을 쓰지 않는다(ADR-0008).

| 경로 | 동작 | 비고 |
|---|---|---|
| `GET/POST /api/v1/devices` | 장비 목록·등록 | 새로 |
| `GET/PUT/DELETE /api/v1/devices/{deviceId}` | 조회·수정·삭제 | 새로 |
| `POST /api/v1/devices/{deviceId}/tokens` · `DELETE …/tokens/{tokenId}` | HTTP 수집 토큰 발급·폐기 | 새로. 원문은 발급 응답에만 |
| `GET /api/v1/devices/unregistered` | 미등록 출발지 목록 | 새로 |
| `GET /api/v1/devices/status` | 장비별 마지막 수신·EPS·상태 | 새로 (IC-R10) |
| `GET/POST /api/v1/ops/listeners`, `GET/PUT/DELETE …/{listenerId}` | 리스너 관리 — **저장한다**, `device_type`·`format_version` 칸 제거 | 기존 변경 |
| `POST /api/v1/ops/listeners/{listenerId}/test-logs` | 테스트 로그(그 리스너로만, ≤1,000건, ≤100 EPS, 서버 강제) | J10 목 초안 → spec |
| `GET/POST /api/v1/device-types`, `…/{code}` | 사용자 정의 장비 유형(1000+) | `DeviceTypeDefinition`(data-query.yaml) 재사용 |
| `/api/v1/ingest/log-types*`, `/api/v1/ingest/candidates*` | 로그 유형 등록 (J5) | 기존 spec |
| `GET /api/v1/ingest/config/revision` | server 리비전, ingest별 적용 리비전·실패 이유 | 새로 (IC-R15) |
| `GET /internal/config/snapshot?since=&wait=` | ingest가 스냅샷을 가져간다(내부 전용, 루프백·mTLS) | 새로 — server가 연다 |
| `POST /internal/config/applied` | ingest가 적용 결과(리비전·실패 이유)를 보고 | 새로 |
| `PUT /api/v1/ops/loadgen` | **제품 빌드에서 뺀다**(개발 빌드만) | J10 남은 문제 4, H6 |

### 4.9 화면 연결 (J10 navigation.md)

| 화면 | 이 명세의 요구사항 |
|---|---|
| System › Devices | IC-R3·R5(미등록 표, "이 장비 등록")·R8·R17. J10 목 화면의 "리스너 고르기" 칸은 뺀다(§4.1) |
| System › Ingestion › Listeners | IC-R1·R2·R16. "장비 유형" 칸 제거 |
| System › Ingestion › Log types | IC-R7·R9 (J5) |
| System › Ingestion › Status | IC-R11·R15, 미등록 타일 → System › Devices `?unregistered=1` |
| Monitor › Devices | IC-R10 (장비 단위로 바꾼다. 지금은 장비 유형 단위·화면이 본 마지막 시각) |

---

## 5. 현재 구현과의 차이

> 쉬운 요약: 지금 코드가 위 설계와 어디가 다른지, 그래서 무슨 일이 생기는지, 무엇을 바꿀지.

| # | 현재 | 문제 | 영향 | 바꿀 것 | 작업 후보 |
|---|---|---|---|---|---|
| 1 | 리스너가 장비 유형 하나를 가진다 — [ops-metrics.yaml `ListenerSpec.device_type`](../../spec/openapi/ops-metrics.yaml)(1380행), [config.go `Listener.DeviceType`](../../services/ingest/go/internal/config/config.go)(106행). ingest는 이 값으로 파서를 고른다 | 장비들이 514 하나로 섞어 보내는 현실과 안 맞다 | NGFW·IPS를 같은 포트로 받으면 한쪽이 전부 파싱 실패 | 리스너는 포트·프로토콜만(IC-R1), 파서는 장비에서(IC-R6) | spec(ops-metrics) → D(ingest) |
| 2 | 장비 목록이 ingest 설정 파일에만 있다 — [ingest.example.json `devices`](../../services/ingest/go/ingest.example.json), [endpoint.go](../../services/ingest/go/internal/recv/endpoint.go) | API·화면·저장소 없음 | 장비를 추가하려면 파일을 고치고 재기동 | `device` 스키마 + 장비 API(IC-R3) | spec → server(device-registry 신설) → D |
| 3 | API로 연 리스너는 저장하지 않는다 — ops-metrics.yaml `/internal/listeners` "v0는 저장하지 않는다"(200행) | 재기동하면 사라진다 | 정전·업데이트 뒤 수신이 조용히 줄어든다 | PostgreSQL 저장 + 스냅샷 전달(IC-R2) | spec → H(server) → D |
| 4 | 설정이 네 곳(설정 파일, 운영 API, 빌드 콘텐츠, server 등록 매핑(J5 spec, server 미구현)) | 단일 기준이 없다 | 어느 값이 이기는지 모호, 백업·복원 불가 | PostgreSQL 단일 기준 + 스냅샷(§4.5) | lead(결정) → H·D |
| 5 | 장비 식별이 출발지 IP만 — [endpoint.go](../../services/ingest/go/internal/recv/endpoint.go) `Source(addr)`(82행). [ADR-0004](../adr/0004-device-model-and-connector.md) 24행은 "헤더 장비 ID, 출발지 IP 목록" | NAT·중계 서버 뒤 장비를 가를 수 없다 | 여러 장비가 한 장비로 합쳐 저장 | 식별 순서 §4.2(호스트 이름·헤더 ID → IP) | D + A(로그 유형에 장비 ID 칸 표시) |
| 6 | 미등록 장비: 코드는 `device_id = 0` + 리스너 장비 유형으로 **저장**([endpoint.go](../../services/ingest/go/internal/recv/endpoint.go) 22~24행). [architecture.md §4.1](../architecture.md#41-clips-ingest)(198행)은 "격리 큐 + 알림", 지표 설명도 "격리 큐"([ops-metrics.yaml](../../spec/openapi/ops-metrics.yaml) `quarantined_events_total`) | 문서끼리 불일치. 격리 큐 구현은 없다 | 무엇이 맞는지 작업자가 추측 | **저장 + 미등록 목록·알림**(IC-R5, IC-Q2). architecture.md·지표 설명 고침 | lead(문서) + spec |
| 7 | 처음 보는 로그 종류(`unknown_module`): 원본 미저장(2026-12-03 결정, [log-onboarding.md §2.1](../ui/log-onboarding.md#21-미등록-로그는-저장하지-않는다-사용자-결정-2026-12-03)) vs [parse-rules.json](../../schema/parsers/parse-rules.json) `notes`(65행) "raw 그대로 격리 큐로" | 불일치. 그리고 결정대로면 **펌웨어 업데이트로 새 종류가 생기면 등록 전까지 소리 없이 유실**되고, 법적 원본 보관에 공백이 생긴다 | 감사·사고 조사 때 그 기간 로그가 없다 | IC-Q1(추천: 원본만 짧게 격리 보관) | 사람(결정) → A·D·H |
| 8 | 포맷 버전도 리스너당 하나 — `ListenerSpec.format_version`(1393행) | 펌웨어가 섞인 장비를 한 리스너로 못 받는다 | 업그레이드 과도기에 일부 장비 파싱 실패 | 로그 유형이 버전을 가진다, 장비별 선택(§4.3) | 1과 함께 |
| 9 | 시간대가 파서 정의의 기본값 — `default_timezone: "UTC"`(xtg·dpx·aips 파서 정의) | RFC 3164 등은 시간대·연도가 없다. 장비마다 시간대가 다를 수 있다 | 한국 시간 장비의 로그가 9시간 어긋나 저장 | 장비별 시간대 칸(IC-R8) | spec + D + A(`PN`에서 연도 보정) |
| 10 | HTTP 수집도 출발지 IP로만 식별 — [http.go](../../services/ingest/go/internal/recv/http.go) 155행. 인증은 단계 2 선언만([ingest.yaml](../../spec/openapi/ingest.yaml) 68·130행) | 프록시 뒤면 모두 한 IP. 누구나 보낼 수 있다 | 위조 로그 주입 | 장비별 토큰 필수(IC-R17) | spec(ingest.yaml) → D |
| 11 | TLS 리스너는 인증서 프로필 이름만, 인증서는 설정 파일 — `tls_profile`, config.go "tls는 단계 2" | 화면에서 인증서를 관리할 수 없다 | 인증서 교체에 셸 접근 필요 | 단계 2(IC-Q9) | 단계 2 |
| 12 | 미등록 후보 카운터: ADR-0011 결정 8은 "server 메모리", D3 산출물은 ingest(`Table.Snapshot()`), 내보낼 지표 경로 없음 | 위치·합산 방법 미정 | Log types 화면이 후보를 못 받는다 | IC-Q5 | spec + lead |
| 13 | 실행 중 등록한 모듈은 `by_module` 지표에 없다(D3 남은 문제 4) | 모듈 목록이 기동 때 고정 | 새 로그 유형의 처리량이 안 보인다 | 지표의 모듈 목록을 스냅샷과 함께 바꾼다 | spec + D |
| 14 | 사용자 정의 장비 유형(1000+)을 ingest 컴파일러가 모른다(D3 남은 문제 5) | 콘텐츠 팩 장비 유형만 받는다 | 타사 장비 등록 불가 | 스냅샷에 `device_types[]` | H + D |
| 15 | server→ingest 전달 경로가 없어 D3 `Applier`가 `app`에 붙지 않았다(D3 남은 문제 1) | 실행 중 반영이 동작하지 않는다 | J5 화면에서 "적용"해도 ingest가 모른다 | §4.5 추천안 | lead(결정, IC-Q6) → H + D |
| 16 | 장비별 마지막 수신 시각을 server가 주지 않는다 — Monitor › Devices는 장비 유형 단위·화면이 본 값(J10 남은 문제 3) | – | 장비 하나가 끊겨도 같은 유형 다른 장비가 보내면 안 보인다 | IC-R10, IC-Q8 | spec + D + H |
| 17 | 테스트 로그 API가 spec에 없다(목 서버에만), H6 loadgen API가 제품 빌드에 있다(J10 남은 문제 1·4) | 상한을 server가 강제하지 않는다 | 제품 콘솔에서 부하 도구로 임의 주소에 보낼 수 있다 | IC-R16, loadgen 개발 빌드 전용 | spec → H |
| 18 | Status 화면이 못 보이는 지표: 모듈별 파싱 실패·부분 파싱, 수신 단계 지연, DB 상태·남은 보관 기간(J10 남은 문제 10~12) | ops-metrics spec에 없다 | 장애 원인을 화면에서 못 찾는다 | IC-R11 — ops-metrics 보완 | spec → D·H |

---

## 6. 결정 기록

> 쉬운 요약: 이미 정해져서 이 명세가 따르는 것.

| 날짜 | 결정 | 출처 |
|---|---|---|
| 2026-12-03 | OCSF 1.10.0 기준, 저장은 평탄화 이름, `module_id`는 내부 키로 유지. 화면에서 새 로그를 실행 중 매핑으로 등록 | [ADR-0011](../adr/0011-ocsf-conformance.md) §1·§8·§9 |
| 2026-12-03 | 레코드의 사용자 매핑 버전 = `schema_version`과 합친 **전역 리비전 하나** | ADR-0011 결정 6 |
| 2026-12-03 | 사용자 등록 번호는 10억 이상(`module_id`·`field_id`) | ADR-0011 결정 7 |
| 2026-12-03 | **처음 보는 로그 종류는 원본을 저장하지 않는다.** 후보별 카운터만(1000개 상한), 원본은 SSE로 보고 있는 화면에만, 관리자가 고른 샘플만 초안에 저장(20건·64 KiB) | ADR-0011 결정 8, [log-onboarding.md §2.1](../ui/log-onboarding.md#21-미등록-로그는-저장하지-않는다-사용자-결정-2026-12-03) — **IC-Q1에서 재검토 제안** |
| 2026-12-03 | 자동 매핑 제안은 규칙 기반부터 | ADR-0011 결정 9 |
| 2026-12-06 | ADR-0011 승인 | ADR-0011 머리, PR #126 |
| 2026-12-06 | 로그 형식은 표준 형식을 모두: syslog 봉투(RFC 3164·5424·자동) + 본문(CSV RFC 4180·LEEF 1.0/2.0·CEF·kv·JSON) | A10, PR #122·#125, ADR-0011 결정 10 |
| 2026-12-06 | 장비 유형은 한 단계(제품 계층 없음): NGFW·IPS·DDOS·ATP·EPP·SYSTEM, 내장 코드 1~999, 사용자 정의 1000+, 이름 규칙, `OTHER` 예약 | A8·A9, [device-type.json](../../schema/dictionaries/device-type.json) |
| 2026-12-06 | OCSF 확장 이름 `secdev`, 벤더 이름 `Clips, Inc.`(사전 한 곳에만) | ADR-0011 결정 1, A9 |
| 2026-12-06 | 콘솔 메뉴: Dashboard·Search·Analysis·Monitor·Report·System. 수신 설정은 System › Ingestion(Listeners·Log types·Status)과 System › Devices. Status = 파이프라인 전 구간 한 화면 | J10, PR #129(병합 전) |
| 2026-12-06 | 부하 생성(loadgen)은 개발 전용. 콘솔은 리스너 행의 "테스트 로그 보내기"만(자기 리스너, ≤1,000건, ≤100 EPS) | J10 결정 2a·2b |
| 2026-12-06 | 기능 영역별 살아 있는 명세(`docs/spec/`), 확정된 절만 구현. 첫 영역 = 수신 설정 | 사용자 결정, [README.md](README.md) |
| 기존 | 설정 메타데이터는 PostgreSQL, 변경 전파는 `LISTEN/NOTIFY`(Redis 대체), 이력은 PostgreSQL 밖 | [ADR-0010](../adr/0010-metadata-store.md) |
| 기존 | 로그 본문·HTTP 본문의 테넌트·장비 값은 읽지 않는다(위조 가능) | [ingest.yaml](../../spec/openapi/ingest.yaml) "장비 식별과 테넌트" |

---

## 7. 미결정

> 쉬운 요약: 사용자가 정해 줘야 하는 것. 질문마다 **추천안**을 맨 앞에 둔다. 답이 오면 §6으로 옮긴다.

| ID | 질문 | 선택지 | 추천안과 이유 |
|---|---|---|---|
| **IC-Q1** | 처음 보는 로그 종류(등록 장비가 보냈지만 로그 유형이 모르는 줄)의 원본을 어떻게 할까? **2026-12-03 결정을 바꾸는 질문이다** | (가) 지금 결정 유지: 원본 미저장, 카운터·실시간 화면만 / (나) **원본만 짧게 격리 보관**: 예 7일, 용량 상한(예 1 GiB, 넘으면 오래된 것부터), 관리자만 조회, 등록 후 재처리 가능 / (다) 일반 로그처럼 원문 그대로 저장(파싱 안 된 칸은 비움) | **(나).** 펌웨어 업데이트로 새 종류가 생기면 (가)는 등록할 때까지 **소리 없이 유실**되고 법적 원본 보관에 공백이 생긴다. (나)는 개인정보를 오래 남기지 않는다는 원래 취지(짧은 기간·관리자만)를 지키면서 유실을 막고, 등록 뒤 그 기간 로그를 되살릴 수 있다 |
| **IC-Q2** | 미등록 장비(누가 보냈는지 모르는 줄)를 저장할까? | (가) **저장**(`device_id = 0`, 미등록 표시) + 미등록 목록·알림 / (나) 격리 큐(architecture.md §4.1)에 두고 등록 뒤 넣기 / (다) 버림 | **(가).** 지금 코드와 같고, 장비 등록을 깜빡해도 로그가 남는다. 테넌트가 하나인 온프레미스에서는 위험이 작다. SaaS(단계 5)에서는 리스너·인증 주체가 테넌트를 정하므로 그때 다시 본다 |
| **IC-Q3** | 미등록 장비의 줄은 어떤 로그 유형으로 읽나? (리스너 장비 유형을 없애면 기본값이 없다) | (가) **봉투만 읽고 본문은 원문 저장**(시각·호스트 이름만 칸으로) / (나) 리스너에 "미등록용 기본 로그 유형" 칸을 남긴다 / (다) 모든 로그 유형으로 시험해 맞는 것 | **(가).** 장비 중립이고 빠르다. (다)는 줄마다 여러 파서를 돌려 비싸고 오판한다. 짐작은 미등록 목록 화면에서 샘플로 한다(navigation.md §3.5-5) |
| **IC-Q4** | 호스트 이름·헤더 장비 ID 식별을 어떻게 허용할까? | (가) **장비별로 켜고, 켤 때 허용 출발지(IP·CIDR)를 함께** / (나) 전역으로 켬 / (다) IP만(지금) | **(가).** NAT·중계 서버 뒤 장비를 가르면서, UDP로 호스트 이름만 위조해 다른 장비로 끼어드는 것을 막는다. 헤더 장비 ID는 파싱 뒤 다시 정하는 두 단계라 로그 유형에 "장비 ID 칸" 표시가 필요하다(A 작업) |
| **IC-Q5** | 미등록 출발지·처음 보는 로그 종류 카운터를 어디에 두고 어떻게 내보낼까? (ADR-0011 결정 8 "server" vs D3 "ingest", log-onboarding.md §9.2 D2) | (가) **ingest가 상한 있는 표로 세고 `/internal/metrics`(또는 별도 내부 경로)로 내보냄 → server가 ingest 여럿을 합산** / (나) ingest가 줄마다 server로 보내 server가 셈 | **(가).** 세는 곳이 데이터가 있는 곳이라 싸고, server가 잠시 꺼져도 수가 남는다. ADR-0011 결정 8 본문은 "server가 **모아** 보인다"로 고친다. spec(ops-metrics) 변경 필요 |
| **IC-Q6** | server → ingest 설정 전달 방식과 묶음 형식(J5 D11) | (가) 가져가기 / (나) 밀어주기 / (다) ingest가 PostgreSQL LISTEN/NOTIFY 직접 / (라) **(가) + 변경 알림(SSE·long-poll)** | **(라).** 기동 복원·평상시·복구가 한 경로이고 ingest가 DB 자격 증명을 몰라도 된다(§4.5). 묶음은 D3 `Bundle`을 스냅샷 안에 그대로 싣는다 |
| **IC-Q7** | HTTP 수집에 장비별 토큰을 언제부터 필수로? | (가) **이 명세 구현과 함께 필수**(토큰 없는 요청 401) / (나) 단계 2 인증(mTLS·API 키) 때 / (다) 선택 | **(가).** HTTP는 프록시 뒤면 IP로 장비를 못 가르고 누구나 보낼 수 있다. 토큰은 구현이 작다(해시 비교) |
| **IC-Q8** | 장비별 마지막 수신 시각을 어디서 만들까? | (가) **ingest가 장비별 카운터·마지막 시각을 지표로 내고 server가 메모리에 합침** / (나) ClickHouse 요약 테이블(`rollup_device_types_1d`처럼 분 단위)에서 server가 읽음 | **(가)를 실시간용, (나)를 이력용으로 둘 다.** "지금 끊겼나"는 초 단위여야 하고, server 재기동 뒤에도 "마지막으로 받은 날"은 (나)가 답한다 |
| **IC-Q9** | TLS 인증서를 화면에서 관리할까? | (가) **단계 2**(지금은 설정 파일의 프로필 이름만) / (나) 이번에 | **(가).** 인증서 키 저장·교체·권한이 따로 설계할 일이다(비밀정보, ADR-0010 §2 작게 유지) |
| **IC-Q10** | 설정 파일의 `listeners`·`devices`를 어떻게 할까? | (가) **첫 기동 씨앗으로만**(DB가 비었을 때 한 번 가져오고 이후 무시) / (나) 없앤다(설치 마법사가 기본 리스너 생성) / (다) 계속 둘 다 | **(가).** 개발·벤치(loggen) 환경이 파일로 바로 뜨고, 제품은 DB가 기준이 된다. 무시할 때 경고 로그를 남긴다 |
| **IC-Q11** | 리비전을 장비·리스너·로그 유형 공통 하나로 할까? | (가) **하나**(§4.5) / (나) 로그 유형 리비전과 장비·리스너 리비전을 나눔 | **(가).** 장비가 가리키는 로그 유형이 항상 같은 판에 있다. 장비만 바꿔도 레코드 `schema_version`이 오르는 것은 해가 없다(값이 커질 뿐) |
| **IC-Q12** | 리비전 시작값 | (가) **콘텐츠 `schema_version` + 1**(지금 4), 팩이 오르면 바닥 + 1로 건너뜀 / (나) 큰 고정값(예 1,000,000)부터 | **(가).** 하나의 증가 수열이라 비교가 단순하다. (나)는 팩 버전이 그 값을 넘을 일은 없지만 "레코드 번호로 팩 판을 안다"는 성질이 깨진다 |
| **IC-Q13** | ops-metrics spec 보완 범위(Status 화면용) | 모듈별 파싱 실패·부분 파싱, 수신 단계 지연 p99, 실행 중 등록 모듈의 `by_module`, 장비별 수신, 설정 리비전 적용 상태, DB(PostgreSQL 연결·ClickHouse 상태), 남은 보관 기간 | **한 spec PR로 묶어 낸다**(F4 흐름). 화면(J10)이 이미 자리를 만들어 두어 값만 채우면 된다 |
| **IC-Q14** | 장비 삭제 시 그 장비의 저장된 로그는? | (가) **로그는 그대로**, 장비는 "삭제됨"으로 남겨 이름 표시를 유지 / (나) 로그도 지움 | **(가).** 로그는 보관 정책이 정한다. 장비 행을 지우면 검색 결과의 장비 이름이 사라진다 |
