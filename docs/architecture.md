# clips 시스템 아키텍처

> 상태: 초안 (설계 논의 정리본) · **MVP 현재 칸 추가(2026-12-26)**
> 범위: clips의 시스템 구성, 데이터 흐름, 배포·운영·보안·테스트 구조
> 미결정 사항은 [12. 미결정 사항](#12-미결정-사항)에 정리
>
> **이 문서는 전체 그림(단계 3·4까지의 방향)이다.** MVP에서 실제로 만든 범위는 [spec/mvp-goals.md](spec/mvp-goals.md)가 우선하고, 지금 구현과 어긋나는 절에는 **"MVP 현재"** 상자를 달았다. 같은 내용의 최신 판정은 [spec/mvp-gap/final-2026-12.md](spec/mvp-gap/final-2026-12.md)에 있다.

---

## 1. 개요

clips는 보안 장비 로그를 수신·저장하고 검색, 통계·분석, 보고서, 실시간 모니터링, 로그 전송, AI Assistant를 제공하는 보안 로그 분석 시스템이다.

### 1.1 대상 로그

| 구분 | 장비 | 포맷 |
|---|---|---|
| 방화벽 (VPN·ZTNA 포함) | XTG | Syslog RFC 5424 + CSV(backtick) |
| IPS | AIPS | LEEF 2.0 (key=value, Tab) |
| DDoS | DPX | CSV(backtick) |
| 자체 로그 | TMS | CSV(backtick, pipe) |

> A8(2026-12-06): 지원 장비는 위 표와 MDS·EPP뿐이다. TG·NGFW C·옛 IPS는 지원하지 않는다(코드 2·3·6 폐기).
> 장비 유형 이름은 제품명이 아니라 종류다 — NGFW(XTG), IPS(AIPS), DDOS(DPX), ATP(MDS), EPP, SYSTEM(자체 로그).
> 사전: `schema/dictionaries/device-type.json`. 이 문서의 다른 절에 남은 TG 로그 번호는 설계 당시의 예시다.
| 기타 자사 | MDS, EPP | LEEF 2.0(pipe), Syslog RFC 3164 + JSON |
| 외부 | 타사 보안 장비 | Syslog, CEF, LEEF, JSON, **OCSF** |

- 로그 정의는 `log-schema.json`에 있다(159개 모듈, 모듈당 필드 8~117개).
- 장비별 필드명이 다르다(예: `sip` / `source_ip_address`, `sessionid` / `session_id`). 따라서 **정규화 계층이 필수**다.

### 1.2 제공 서비스 (기능 요구사항)

| # | 서비스 | 내용 |
|---|---|---|
| S1 | **로그 검색** | **통합 검색**: 장비 종류와 관계없이 하나의 검색창과 공통 필드로 모든 로그를 검색한다. 장비별 검색: 장비 고유 필드로 상세하게 검색한다 |
| S2 | **통계 검색** | 기간, 조건, 기준 필드별 집계(Top-N, 추이, 다차원 통계)와 기간 비교 |
| S3 | **장비별 분석** | 장비 유형에 맞춘 분석 화면. 예: XTG 정책·트래픽·VPN·ZTNA 분석, AIPS 공격 분석, DPX DDoS 공격 분석, MDS 악성파일 분석 |
| S4 | **실시간 모니터링** | ① 장비 기본 모니터링(상태, 리소스, 회선, HA) ② **장비 유형별 서비스 모니터링**(예: 트래픽, XTG 로그 기반 VPN 연결 상태, DDoS 공격 진행, IPS 공격 현황) ③ **통합 모니터링 화면**(전체 장비와 서비스를 한 화면에서) |
| S5 | **알람** | 실시간·주기 탐지 룰, 임계치 알람, 장비 상태 알람, 알림 채널(메일, SMS, 메신저, Webhook), 알람 이력과 처리 상태 |
| S6 | **보고서** | 템플릿 기반 정기·수시 보고서. PDF, Excel, HWP |
| S7 | **로그 전송** | **수신한 로그**와 **clips 자체 분석 로그**(알람, 인시던트, 통계 요약, 감사로그 등)를 외부로 전송한다. 필터링, 필드 편집, 포맷 변환을 지원한다 |
| S8 | **연동 REST API** | EDR, XDR, SOAR가 호출하는 REST API를 제공한다(로그·알람 조회, 엔티티 이력 조회, 대응 요청) |
| S9 | **AI Assistant** | 여러 LLM과 연동하는 AI Assistant (상세 설계는 별도 진행) |

> **MVP 현재.** S1·S2·S3·S4(로그로만 판단 — 장비 커넥터 없음, MG-D6)·S5(채널은 메일·Webhook)·S6(**PDF·Excel만, HWP 없음** — MG-D3)·S7(**수신 로그 전송만.** 알람·감사 같은 자체 분석 로그 전송은 MVP 다음, FW-G3)을 만든다. S8(연동 REST API)·S9(AI)는 MVP 밖이다(mvp-goals §3.14).

### 1.3 비기능 요구사항

| # | 요구사항 |
|---|---|
| R1 | 온프레미스(어플라이언스, VM)와 SaaS를 하나의 코드베이스로 지원한다. 온프레미스는 컨테이너 환경이 아닐 수 있다 |
| R2 | 온프레미스 수신 성능: 4c/16G 2만 eps, 16c/64G 5만 eps, 32c/128G 10만 eps (지속 처리 기준). 단일 장비를 넘어서면 수평 확장한다 |
| R3 | 저장은 ClickHouse를 쓴다. 검색, 통계·분석, 보고서는 저장된 데이터로, 실시간 모니터링은 수신과 동시에 처리한다 |
| R4 | 성능과 함께 안정성(유실 방지, 장애 격리)을 보장한다 |
| R5 | 보안을 고려해 설계하고 구현한다 |
| R6 | 컨테이너 환경에서 테스트할 수 있어야 한다. 테스트용 도구는 clips-tools에 둔다 |
| R7 | 로그 수신과 전송 모두 UDP, TCP, TLS를 지원한다 |
| R8 | **수신 로그는 포맷이 달라도 내부적으로 하나의 공통 모델(OCSF 기반)로 변환한다.** 원본과 장비 고유 필드는 보존한다 (§4.2) |
| R9 | SaaS는 테넌트를 격리한다. 온프레미스는 단일 고객이다 |
| R10 | 설정, 검색, 분석, 보고서를 쉽게 쓸 수 있어야 한다 |

### 1.4 설계 원칙

1. **하나의 코드, 여러 배포 형태:** 바이너리는 한 번만 빌드한다. 환경 차이는 설정(프로파일)과 capability로만 표현한다.
2. **장애·자원 특성에 따라 프로세스를 분리한다:** 수신 경로는 가장 단순하고 안정적으로 유지한다.
3. **파싱은 한 번만 한다:** 수신 시 파싱한 결과를 Journal로 공유한다.
4. **쓰기 경로와 읽기 경로를 분리한다:** 실시간 처리는 Journal에서, 조회는 ClickHouse에서 한다.
5. **tenant_id를 처음부터 넣는다:** 온프레미스는 `tenant_id = 0`으로 고정한다.
6. **스키마 단일 원천:** `log-schema.json`(clips-schema)에서 파서, DDL, 필드 사전, 코드를 생성한다.

---

## 2. 배포 형태

| 형태 | 구성 | 용도 |
|---|---|---|
| **Appliance** | 하드웨어 S/M/L. 수집, 저장, 분석 전체 | 사내 완결 |
| **VM** | Appliance와 같은 구성을 가상 이미지로 | 가상화 환경, 클라우드 IaaS |
| **Cluster** | Appliance 또는 VM 여러 대. 수평 확장과 고가용성 | 대규모, MSSP |
| **Edge** | ingest + forwarder + 최소 server. ClickHouse 없음 | SaaS 고객 사이트의 수집 Gateway |
| **Cloud (SaaS)** | 멀티테넌트. K8s 기반 | 클라우드 서비스 |

- 모든 형태가 **같은 바이너리**를 쓴다. 프로파일, capability, 라이선스로만 구분한다.
- Appliance는 **Cloud Link**(선택)로 선별한 로그와 알림을 Cloud에 연계할 수 있다.

### 2.1 하드웨어 프로파일

| 프로파일 | 사양 | 목표 EPS (지속) | ClickHouse 일 저장량 (평균 500B/건, 추정) |
|---|---|---|---|
| S | 4c / 16G | 2만 | 약 80~110GB |
| M | 16c / 64G | 5만 | 약 200~270GB |
| L | 32c / 128G | 10만 | 약 400~550GB |
| Cluster | L급 노드 N대 | 10만 이상, 선형 확장 | – |

### 2.2 장비 연결 방식

| 방식 | 사용 환경 | 설명 |
|---|---|---|
| **DirectLan** | Appliance, VM | 장비가 clips로 UDP/TCP/TLS 직접 전송. clips가 장비 API로 로그 전송 설정을 자동 적용(**MVP 현재: 장비에 직접 묻는 커넥터가 없어 자동 적용도 없다 — 장비 쪽 전송 설정은 사람이 하고, MVP 수신은 UDP·TCP·HTTP**) |
| **ViaEdge** | SaaS (장비가 많은 사이트) | 장비 → Edge(LAN) → mTLS → Cloud. 인터넷 장애 시 버퍼링, 필터·압축, 외부 연결은 Edge 한 곳 |
| **CloudEnroll** | SaaS (장비 1~3대) | 장비 → Cloud 직접 연결. **TLS만 허용**, 장비 인증서 또는 등록 토큰으로 식별 |

---

## 3. 시스템 구성

### 3.1 전체 구성도

```
┌──────────────────────── 고객 현장 (온프레미스) ─────────────────────────┐
│ XTG · AIPS · DPX · TMS · MDS · EPP · 외부 장비(Syslog/CEF/LEEF/OCSF)     │
│        │ UDP / TCP / TLS                                               │
│ ┌──────▼───────────────────── clips 노드 ────────────────────────────┐ │
│ │ clips-ingest ─▶ [Journal] ─▶ (저장) ─▶ ClickHouse ◀── clips-server │ │
│ │                    ├─▶ clips-realtime ─ 실시간 탐지·통계 ─▶ server  │ │
│ │                    └─▶ clips-forwarder ─▶ 외부 SIEM / Cloud         │ │
│ │ clips-web ─▶ clips-server ◀── clips-worker ◀─▶ LLM                 │ │
│ │ clips-sysagent (권한 작업)        PostgreSQL (메타데이터)            │ │
│ └────────────────────────────────────────────────────────────────────┘ │
└───────────────────────────────┬────────────────────────────────────────┘
                                │ mTLS (Edge / Cloud Link / 장비 직접 TLS)
┌───────────────────────────────▼──────── clips Cloud (SaaS, K8s) ───────┐
│ ingest(mode=cloud, 테넌트 인증) ─▶ Journal ─▶ ClickHouse Cluster          │
│                                    ├─▶ realtime   └─▶ forwarder          │
│ server(tenancy=multi) · web · worker                                    │
│ Managed PostgreSQL · Object Storage · 통합 IdP(EDR/XDR SaaS와 공유)        │
│ Fleet: Edge·Appliance 등록, 설정, 업그레이드, 콘텐츠팩 배포                  │
└─────────────────────────────────────────────────────────────────────────┘
```

### 3.2 쓰기 경로와 읽기 경로

```
[쓰기·실시간 경로: Journal 기반]                       [읽기 경로: ClickHouse 기반]
장비 ─▶ clips-ingest ─▶ Journal ─▶ (저장) ─▶ ClickHouse ◀── clips-server ◀── clips-web
                          ├─▶ clips-realtime ── 실시간 탐지·통계·Live Tail ──▶ clips-server
                          └─▶ clips-forwarder ─▶ 외부 전송              clips-worker ◀▶ LLM
```

- **ClickHouse를 읽는 프로세스는 clips-server 하나뿐이다.**
- clips-realtime과 clips-forwarder는 Journal만 읽는다.

> **MVP 현재.** "하나뿐"은 **조회 질의**에 대해서만 맞다. ingest도 ClickHouse를 읽는다(롤업 오류 관찰 `RollupWatch`가 `system.query_views_log`를, 디스크 상한 정리가 파티션과 표별 TTL을 읽는다). 운영 명령 `clips-ctl rollup recompute`·`clips-ctl audit upkeep`도 ClickHouse를 다룬다. realtime·forwarder가 Journal만 읽는다는 것은 그대로다.

### 3.3 구성요소

| 이름 | 종류 | 역할 | 입력 | 언어 |
|---|---|---|---|---|
| **clips-ingest** | 프로세스 | UDP/TCP/TLS·OCSF 수신, 파싱·정규화·보강, Journal 기록, ClickHouse 저장, 원본 아카이브 | 장비 | **Go**(ADR-0013). Java 구현은 비교 스파이크로만 남고 제품 번들에 넣지 않는다 |
| **clips-realtime** | 프로세스 | 실시간 탐지(룰·임계치·시퀀스), 실시간 통계(카운터), **상태 관리(장비·트래픽·VPN·DDoS)**, Live Tail, 알람 생성 | Journal | Java (server와 DSL·룰 공유) |
| **clips-forwarder** | 프로세스 | 필터 → 필드 편집 → 포맷 변환 → 외부 전송 | Journal | Go 또는 Java |
| **clips-server** | 프로세스 | REST/WebSocket API, 인증·권한, 검색·통계·장비별 분석·보고서(ClickHouse 조회), 모니터링 데이터 중계, 설정, 장비 관리, 스케줄러(주기 쿼리 룰 포함), 알람 발송, **연동 REST API**, AI 데이터 API, (SaaS) 테넌트 관리 | ClickHouse, PostgreSQL, realtime | Java (기존) |
| **clips-web** | 정적 파일 | 웹 UI. server 또는 nginx가 서빙 | – | TS (기존) |
| **clips-worker** | 프로세스 (선택) | AI Assistant. **여러 LLM과 연동**하고 server API를 사용자 권한 위임으로 호출 | server API | 기존 |
| **clips-sysagent** | 프로세스 (Appliance·VM 전용) | 네트워크, 시간, 디스크, 업그레이드 등 root 권한 작업. 허용 목록 명령만 Unix socket으로 처리 | server | – (**MVP 현재: 없다.** root 작업은 운영 명령 `clips-ctl`·`clips-upgrade`·`clips-backup`과 root systemd 단위·타이머(`clips-audit-upkeep`)가 한다 — operations.md) |
| ClickHouse | 3rd-party | 로그, 롤업, 알림 저장 | | |
| PostgreSQL | 3rd-party | 메타데이터: 장비, 사용자, 룰, 전송 설정, 보고서, 케이스, 설정 | | |
| **clips-schema** | 개발 저장소 | 스키마 원천과 코드 생성 | | |
| **clips-tools** | 개발 저장소 | 테스트·운영 도구 | | Go |
| **clips-deploy** | 개발 저장소 | 패키징, 이미지, 프로파일, 설치·업그레이드 | | |

- ClickHouse 저장은 ingest 프로세스 안에서 **Journal 소비자로 구현**한다. 필요하면 별도 프로세스로 분리할 수 있다.
- Redis, Kafka/Redpanda는 쓰지 않는다(§4.4 참조).

### 3.4 프로세스 간 인터페이스

| 경로 | 방식 |
|---|---|
| web → server | REST, WebSocket |
| server → ClickHouse | SQL (Query Service가 생성) |
| ingest → ClickHouse | 배치 insert (RowBinary) |
| ingest → realtime, forwarder | Journal (공유 세그먼트 파일, 소비자별 offset). 스트림: `received`, `event` |
| realtime → Journal(event) | 알람, 상태 변화 기록 (로컬 append) |
| server → ingest | 내부 API (mTLS): 자체 분석 로그(알람, 인시던트, 감사, 통계 요약)를 event 스트림에 기록 (**MVP 현재:** event 스트림은 쓰지 않는다. server ↔ ingest·realtime·forwarder 내부 API는 **루프백 HTTP + 설치 때 만든 공유 토큰 `X-Internal-Token`**이고 mTLS는 MVP 다음이다 — access.md §4.5.2, §4.8) |
| server ↔ realtime | 내부 API (gRPC 또는 HTTP): 실시간 통계, 상태, Live Tail |
| 외부(EDR/XDR/SOAR) → server | 연동 REST API (OpenAPI, OAuth2/API 키) |
| 모든 프로세스 ← PostgreSQL | 설정 읽기. 변경은 LISTEN/NOTIFY로 즉시 반영 |
| worker → server | AI 데이터 REST API (사용자 권한 위임 토큰) |
| server → sysagent | Unix socket (허용 목록 명령) |

공통 계약은 `spec/`에서 명세와 코드 생성으로 관리한다.
- Journal 레코드 포맷 (protobuf)
- 탐지·필터 IR (JSON AST)
- 내부 API (OpenAPI / protobuf)

---

## 4. 데이터 경로 상세

### 4.1 clips-ingest

```
수신(UDP/TCP/TLS/HTTP) ─▶ 파서 선택 ─▶ 파싱 ─▶ 정규화·보강 ─▶ Journal 기록 ─▶ ClickHouse 저장
                       (장비, 포맷 버전, module_id)    (GeoIP, 자산, 코드값)        (Journal 소비자)
```

| 항목 | 내용 |
|---|---|
| 수신 | Syslog UDP(RFC 5426), TCP(RFC 6587: octet-counting과 줄바꿈 자동 판별), TLS(RFC 5425, TLS 1.2/1.3). OCSF는 HTTP(S) JSON/NDJSON 수집 API (Kafka는 선택) |
| 병렬화 | 코어별 수신 스레드(`SO_REUSEPORT`), 파싱 병렬 처리, Journal writer는 하나 |
| 파서 | 플러그인 구조. 로그 유형(파서 + 매핑)은 **장비가 고른다**: 장비에 정한 로그 유형 → 장비 유형의 기본 → (미등록 장비) syslog 봉투만 읽고 본문 원문. 로그 유형 안에서 `module_id`로 세부 종류를 가른다. 한 장비가 형식 여럿을 보내면 파서 정의의 형식 묶음에서 줄 머리 바이트 비교로 정의를 고른다(§4.3.1, S16). 리스너는 포트·프로토콜만 가진다. CSV와 LEEF는 정규식 없이 byte 단위로 분할 ([spec/ingest-config](spec/ingest-config.md) §4.3) |
| 장비 식별 | syslog 호스트 이름·로그 헤더의 장비 ID(장비별로 켬, 허용 출발지 안에서만) → 출발지 IP(HTTP는 장비별 토큰) → 미등록. **미등록 장비의 로그는 `device_id = 0`으로 저장**하고 미등록 출발지 목록·알림을 낸다. 등록 장비의 **처음 보는 로그 종류**(`unknown_module`)는 원본만 7일·1 GiB 격리 보관(관리자만, 등록 후 재처리) ([spec/ingest-config](spec/ingest-config.md) §4.2·§4.10, 2026-12-06) |
| 수신 설정 | 장비·리스너·로그 유형의 단일 기준은 server의 PostgreSQL. ingest는 리비전이 붙은 스냅샷을 가져가 배치 경계에서 교체하고, 마지막 스냅샷을 로컬에 둬 server 없이도 기동한다 ([spec/ingest-config](spec/ingest-config.md) §4.5~§4.7) |
| 역압 | TCP/TLS는 Journal이 막히면 읽기를 늦춘다. UDP는 큰 `SO_RCVBUF`를 두고 drop 수를 측정한다 |
| 저장 | 1~2초 또는 N행 단위로 배치 insert |
| 원본 보관 | 닫힌 Journal 세그먼트를 압축하고 해시체인을 붙여 아카이브로 이동 |
| 모드 | `standalone`(온프레미스), `edge`(수신 → 선별 → Cloud 전송), `cloud`(mTLS 수신, 테넌트 인증, 저장) |

### 4.2 정규화 스키마 (공통 모델)

#### 검토: 포맷이 다른 로그를 하나의 형태로 변환할 것인가

| 변환할 때의 이점 | 변환할 때의 비용·위험 |
|---|---|
| **통합 검색(S1)이 가능해진다.** `src_ip` 하나로 XTG(`source_ip_address`), TG·DPX·IPS(`sip`)를 함께 검색 | 159개 모듈의 매핑 작업이 필요하다 (clips-schema에서 관리하고 자동 생성으로 줄임) |
| 통계, 대시보드, 알람 룰, 보고서를 장비와 무관하게 한 번만 만든다 | 장비 고유 의미가 사라질 수 있다 → 고유 필드를 함께 보존해 해결 |
| 외부 장비(타사, OCSF) 로그를 같은 화면과 기능으로 수용한다 | OCSF 원형(중첩 JSON)은 저장·검색에 비효율적이다 → 평탄화한 컬럼으로 저장 |
| 로그 전송(S7) 시 OCSF·CEF·LEEF 변환을 공통 모델 하나에서 처리한다 | 상태·통계성 로그는 OCSF에 잘 맞지 않는다 → 자체 확장 클래스 정의 |
| 연동 API(S8)와 AI(S9)가 하나의 스키마만 이해하면 된다 | OCSF 버전이 바뀐다 → 매핑 버전을 스키마 레지스트리에서 관리 |

**결정: 변환한다.** 다만 OCSF를 그대로 저장 포맷으로 쓰지 않고, **OCSF 기반 공통 모델**을 정의해 3계층으로 저장한다.
OCSF 버전 고정, 분류 필드, 평탄화 이름 규칙, 승격·확장 기준은 [ADR-0011](adr/0011-ocsf-conformance.md)을 따른다.

```
┌ 1. 공통 필드 (모든 로그)      : event_time, device, category, action, severity,
│                                src/dst ip·port·country, proto, user, rule, bytes ...
│                                → 통합 검색, 공통 통계, 공통 알람
├ 2. 카테고리 필드 (카테고리별)  : traffic의 nat·zone·policy, threat의 signature·attack,
│                                ddos의 attack_id·rate, auth_vpn의 tunnel·login_result ...
│                                → 장비별 분석(S3), 서비스 모니터링(S4)
└ 3. 장비 고유 필드             : 나머지 원래 필드 (원래 필드명 유지)
                                 → 장비별 상세 검색, 원래 필드명으로 전송
  + 원본(raw)                   : Journal과 아카이브에 보존 → 원본 그대로 전송, 법적 보관
```

- 장비별 분석과 모니터링에서 자주 쓰는 고유 필드는 Map이 아니라 **타입이 있는 컬럼**으로 승격한다(Map 조회는 느리다).
- OCSF JSON으로 받고 내보낼 때는 스키마 레지스트리의 매핑으로 변환한다. 공통 모델과 OCSF 사이의 변환은 거의 손실 없이 가능하도록 설계한다.
- 검색 화면은 공통 필드명과 장비 고유 필드명을 모두 쓸 수 있게 한다(별칭).

#### 카테고리

| 카테고리 테이블 | OCSF class (예) | 대상 로그 |
|---|---|---|
| traffic | Network Activity (4001) | XTG 2101~2104, TG 1020/1021 |
| threat | Detection Finding (2004) | IPS(2201, 1100, AIPS event), C&C, 웹필터, AV |
| ddos | Detection Finding + 확장 | DPX 3020~3392 |
| auth_vpn | Authentication (3002) | 2402~2405, 1080/1090, ZTNA |
| file_malware | File Activity / Detection Finding | MDS, SITE, YARA, 1180/1181 |
| system | Device Config State, Admin Activity | 2301, 1010, 3010 |
| metrics | 자체 확장 | 2501~2514, 1011, 3011, 3013/3014 |
| **clips_event** | Detection Finding, Incident Finding, API Activity 등 | **clips 자체 분석 로그**: 알람, 인시던트, 감사로그, 통계 요약 (§4.7) |

- 공통 필드: `event_time, recv_time, tenant_id, device_id, device_type, module_id, category, action, severity, src/dst ip·port·country, proto, user, rule/signature, bytes/pkts`
- 장비 고유 필드: `Map` 컬럼(OCSF `unmapped`)
- 코드값 → 라벨: ClickHouse Dictionary (스키마의 `mapper`, `detail`이 출처)
- OCSF 경로를 평탄화한 컬럼명(`src_endpoint.ip` → `src_ip`)을 쓰고, 원래 경로와의 매핑은 스키마 레지스트리에 둔다.

### 4.3 Journal

수신한 로그를 저장, 실시간 처리, 전송 소비자에게 **각자의 속도로** 전달하는 로컬 버스다. PostgreSQL WAL과는 무관하며 직접 구현한다.

**제공하는 것:** 버퍼링, 소비자별 위치(offset) 관리, 재처리, 장애 격리.

#### 레코드

```
WAL Record
 ├─ header : event_time, recv_time, tenant_id, device_id, device_type,
 │           module_id, schema_version, flags(저장 제외 등)    ← 고정 위치
 ├─ raw    : 원본 바이트                                      ← 원본 전송, 법적 보관
 └─ fields : [field_id → typed value]                        ← 장비 고유 필드 전부
```

- 블록 단위(64KB~1MB)로 LZ4 또는 zstd-1 압축. 예상 압축률은 4~6배.
- 포맷은 **언어 중립**(protobuf)으로 정한다. ingest와 소비자의 언어가 달라도 된다.
- `field_id`는 clips-schema가 부여한다.

#### 저장 위치 모드

| 모드 | 위치 | 특성 | 대상 |
|---|---|---|---|
| **performance (기본)** | tmpfs(`/dev/shm`)에 두고, 밀리면 디스크로 넘김(spill) | 메모리 속도. 평소 디스크 쓰기 없음. **프로세스가 죽어도 유실 없음**. 전원·OS 장애 시에는 tmpfs 크기 이내로 유실 | 대부분 |
| durable | 항상 디스크(SSD 권장) | 전원 장애 시에도 fsync 간격 이내로만 유실 | 무손실 요구 고객 |

| 프로파일 | tmpfs 크기 | 메모리만으로 버티는 시간 (압축 후 유입량 기준) |
|---|---|---|
| S | 1GB | 약 3~4분 |
| M | 2GB | 약 3분 |
| L | 4GB | 약 3분 |

- spill 상한선 70%, 하한선 50%. 오래된 세그먼트부터 디스크로 이동하고, 소비자는 위치를 신경 쓰지 않고 순서대로 읽는다.
- 디스크 보관 목표는 4~12시간. 장기 원본 보관은 아카이브가 담당한다.

#### 디렉터리 구조

```
journal/
  <stream>/                    ← received(수신 로그), event(자체 분석 로그, §4.7)
    segments/  00000000000000000000.seg (256MB, 사전 할당)  + .idx (offset·시간 → 위치)
    head                       ← writer가 공개하는 기록 완료 위치
    consumers/ store.offset · realtime.offset · forward-<대상>.offset · archive.offset
```

#### 동작 규칙

| 항목 | 내용 |
|---|---|
| 쓰기 | writer 하나. group commit(fsync는 100ms~1s 또는 N MB 단위). fdatasync 사용 |
| 읽기 | `head`까지만 읽는다. 새 데이터 알림은 짧은 polling 또는 inotify |
| offset 커밋 | 임시 파일에 쓰고 rename으로 교체. 최소 1회 전달 보장 |
| 복구 | 시작 시 마지막 세그먼트의 CRC를 검사하고 잘린 꼬리를 제거 |
| 삭제 | 필수 소비자(store, archive)가 지나간 세그먼트를 삭제. 한도를 넘으면 강제 삭제하고 뒤처진 소비자를 경고 |
| 재처리 | `.idx`로 시간 기준 재전송·재처리 |
| 추상화 | `JournalWriter` / `JournalReader` 인터페이스. SaaS 규모가 커지면 Kafka나 NATS 구현으로 교체할 수 있다 |

#### 디스크 고려사항

- **RAID 5 (현재 어플라이언스, SATA HDD):** 작은 쓰기 패널티를 피하기 위해 쓰기 블록을 stripe 크기의 배수로 맞추고, fsync를 크게 묶는다. XFS의 `su/sw`를 RAID에 맞춘다. 컨트롤러 write-back 캐시(BBU/FBWC) 유무를 확인한다.
- **SSD 수명:** performance 모드에서는 평소 쓰기가 없어 영향이 거의 없다. durable 모드에서는 엔터프라이즈 SSD를 `필요 DWPD = 일 쓰기량 ÷ 용량` 기준으로 고른다(L 기준 약 2.3TB/일). SMART 마모도를 감시한다.
- **신규 하드웨어 권장:** SSD 2개 RAID 1(OS, Journal, PostgreSQL, ClickHouse hot) + 데이터 디스크 RAID 6 또는 RAID 10(ClickHouse, 아카이브).

### 4.4 Bus·캐시를 쓰지 않는 이유

| 흔한 구성 | clips에서의 대체 |
|---|---|
| Kafka / Redpanda (Bus) | Journal (어플라이언스에 Kafka는 과함) |
| Redis 세션 | **서버 세션(PostgreSQL `platform.session`)** — [ADR-0014](adr/0014-server-side-session.md). 로그아웃·종류 변경이 즉시 효과를 내야 해서 JWT를 쓰지 않는다 |
| Redis 캐시 | 프로세스 내부 캐시 |
| Redis pub/sub (설정 변경) | PostgreSQL LISTEN/NOTIFY |
| 실시간 값 공유 | realtime 내부 API |

### 4.5 clips-realtime

> **MVP 현재 (2026-12-26).** realtime은 **실시간 룰 평가기**뿐이다(`services/realtime`, Java). Journal `received`를 `realtime` 소비자로 읽고(쓰인 위치까지, 건너뛰기 허용), server에서 룰 스냅샷을 long-poll로 받아 평가하고, 발동하면 **server의 내부 API `/internal/alerting/firings`로 직접 넘긴다**(`clips_event`·`event` 스트림을 거치지 않는다). 아래 표의 **상태(State) 모델·실시간 통계·Live Tail·WebSocket은 MVP에서 만들지 않았다**(MO-G3 ○) — 모니터링 화면은 ClickHouse 질의를 화면이 폴링한다(§4.8). realtime이 재시작하면 offset 파일의 커밋 위치부터 다시 읽지만, 룰 창(N분 M건)의 건수는 비어서 시작한다 — 재시작 직후 탐지 공백은 MVP 다음에 화면에 보인다.

| 기능 | 내용 |
|---|---|
| 실시간 탐지 | 룰, 윈도우 임계치(예: 같은 출발지 IP의 차단 N회 이상), 시퀀스(VPN 로그인 실패 → 성공 → 대량 전송) |
| 실시간 통계 | 수 초~수 분 단위 카운터: 현재 EPS, 실시간 Top-N, DDoS 공격 시작·종료(3170/3171) 진행 상황 |
| Live Tail | 조건에 맞는 실시간 로그 흐름을 server를 거쳐 WebSocket으로 전달 |
| **상태 관리** | 로그에서 "현재 상태"를 만들어 유지한다(아래 표). 서비스 모니터링(S4)의 데이터 원천 |
| 룰 실행 | server가 DSL을 IR(JSON AST)로 컴파일해 PostgreSQL에 저장하면, realtime이 IR을 실행 |
| 알람 출력 | 탐지 결과를 자체 분석 로그(clips_event)로 기록한다(§4.7). **MVP 현재: server 내부 API로 직접 넘기고 PostgreSQL에 저장한다(§4.8)** |
| 클러스터 | 장비는 고정된 ingest 노드로 보내고, 장비 단위 룰은 노드 안에서 처리. 노드를 가로지르는 상관분석은 server 스케줄러의 주기적 ClickHouse 쿼리 룰(1분)로 처리 |

#### 상태(State) 모델

서비스 모니터링은 "이벤트"가 아니라 "현재 상태"가 필요하다. 예를 들어 VPN 연결 상태는 접속·해제 로그를 누적해야 알 수 있다.

| 상태 | 원천 로그 (예) | 내용 |
|---|---|---|
| 장비 상태 | XTG 2500/2501, TG 1011/1016, DPX 3011, IPS system_monitor | 마지막 수신 시각, CPU·메모리·디스크, HA, 회선, 로그 수신 여부 |
| 트래픽 | XTG 2503/2504/2506, TG 1018, DPX 3013/3014, IPS rt_interface | 인터페이스·정책별 현재 처리량, 허용·차단 비율 |
| VPN 연결 | XTG 2401~2405, 2508/2509, 2513/2514, TG 1080/1090 | 현재 접속 사용자, 터널 상태, 접속 시간, 전송량, 인증 실패 |
| DDoS 공격 | DPX 3170/3171, 3020, 3300~3392 | 진행 중인 공격, 대상, 공격량, 방어 상태 |
| 공격 현황 | IPS·XTG 2201·TG 1100 | 실시간 공격 Top-N, 급증 감지 |

- 상태는 realtime 메모리에 두고, 주기적으로 스냅샷(상태 + Journal offset)을 저장한다. 재시작하면 스냅샷을 읽고 그 offset부터 Journal을 다시 읽어 복원한다.
- 상태 변화(예: VPN 접속·해제, 장비 다운)는 이력이 남도록 ClickHouse 상태 이력 테이블에 기록한다. 과거 시점 조회와 보고서에 쓴다.
- server는 realtime의 내부 API로 현재 상태를 조회해 모니터링 화면에 보낸다.

### 4.6 clips-forwarder

```
Journal(received) ─┐
                   ├▶ ① Route(필터) ─▶ ② Transform(필드 편집) ─▶ ③ Format ─▶ ④ Output
Journal(event)  ───┘  (스트림·대상별 offset)
```

- 전송 원본은 두 가지다. **수신 로그**(received 스트림)와 **clips 자체 분석 로그**(event 스트림, §4.7).
- 전송 규칙마다 어느 스트림을 보낼지 고른다. 예: "알람만 SOAR로", "원본 로그와 알람을 함께 외부 SIEM으로".

| 단계 | 기능 |
|---|---|
| ① Route | 장비, 로그 종류, 심각도, 필드 조건. 검색·탐지와 같은 DSL(IR)을 쓴다. 헤더 조건을 먼저 평가하고 본문은 필요할 때만 해석. 같은 조건은 한 번만 평가 |
| ② Transform | 필드 선택·제외, 이름 변경, 마스킹·해시, 고정값 추가, 코드값 → 라벨, 시간 포맷·타임존 변환, 보강 필드 추가. **선언형 연산만 허용**(임의 스크립트 불가) |
| ③ Format | 원본 그대로, Syslog 3164/5424(템플릿), CEF, LEEF, OCSF JSON, 사용자 정의 JSON, CSV |
| ④ Output | UDP, TCP, TLS(mTLS), HTTP(S)/Webhook, Kafka, S3, Splunk HEC, Elasticsearch, clips Cloud. 배치, 재시도·백오프, 대상별 rate limit, 연결 풀 |

- 대상마다 Journal offset을 따로 둔다. 한 대상의 장애가 다른 대상이나 수신에 영향을 주지 않는다.
- Journal 보관 시간보다 긴 장애에 대비해, 대상별 추가 디스크 큐(spill)를 옵션으로 둔다.
- "전송만 하고 저장은 하지 않음"은 헤더 flag로 처리한다.
- 대상별 전송량, 지연, 실패율, 밀린 양을 화면에 보여주고 알림을 보낸다.

### 4.7 자체 분석 로그 (clips_event)

> **MVP 현재 (2026-12-26).** 이 절의 `event` 스트림과 `clips_event` 표는 **어디서도 쓰이지 않는다**(생산자 없음, DDL에 `clips_event` 없음). 알람·감사·진행 중 공격은 실제로 아래 §4.8의 경로로 간다. 알람·감사를 외부로 전송하는 일(FW-G3)과 "ClickHouse에 알람 이력 사본(`clips_event`)"(alerting.md AL-N2)은 **MVP 다음**이다 — 그때 이 절의 설계를 다시 본다.

clips가 스스로 만들어 내는 로그도 수신 로그와 **같은 경로**로 처리한다. 그러면 저장, 검색, 전송을 따로 구현할 필요가 없다.

| 종류 | 생성 주체 | 예 |
|---|---|---|
| 알람 | realtime(실시간 룰), server(주기 쿼리 룰) | 룰 이름, 심각도, 관련 엔티티, 근거 로그 참조 |
| 인시던트·처리 이력 | server | 알람 묶음, 상태 변경, 담당자, 조치 내용 |
| 상태 변화 | realtime | 장비 다운·복구, VPN 접속·해제, DDoS 공격 시작·종료 |
| 통계 요약 | server(스케줄러) | 시간·일 단위 요약 통계(외부 전송용) |
| 감사로그 | server | 로그인, 검색, 내보내기, 설정 변경 |

```
realtime ──(로컬 append)──────────────┐
                                      ▼
server ──(ingest 내부 API, mTLS)──▶ ingest ─▶ Journal(event 스트림) ─┬▶ ClickHouse(clips_event)
                                                                    └▶ forwarder
```

- Journal은 스트림 두 개로 나눈다: `received`(수신 로그)와 `event`(자체 분석 로그). 보관 정책과 소비자를 따로 관리할 수 있다.
- 자체 분석 로그도 공통 모델(OCSF Detection Finding, Incident Finding, API Activity 등)로 정의한다. 따라서 외부로 OCSF·CEF·Syslog 포맷으로 그대로 보낼 수 있다.

### 4.8 MVP 현재 경로 — 알람·감사·진행 중 공격

> 쉬운 요약: 설계 문서는 알람·감사·진행 중 공격을 모두 `event` 스트림으로 흘리려 했지만, 실제로는 **더 짧은 길**로 간다. 알람은 PostgreSQL에 두고 server가 바로 통지하고, 감사는 PostgreSQL 아웃박스에서 ClickHouse로 가고, 진행 중 공격은 ClickHouse 표를 화면이 폴링한다.

| 무엇 | 실제 경로 | 저장 위치 | 코드 |
|---|---|---|---|
| **실시간 알람** | Journal `received` → realtime(룰 평가) → server `/internal/alerting/firings`(루프백 HTTP) → 묶기·억제 → 메일·Webhook | PostgreSQL `data` 스키마(알람·이력·통지 기록) | `services/realtime`, `data-alerting` |
| **주기 탐지 룰** | server 스케줄러가 ClickHouse를 질의(최소 간격 10초) → 같은 알람 경로 | 같음 | `data-alerting` `PeriodicEvaluator` |
| **장애 알람**(프로세스·디스크·적체·장비 끊김 등) | server `HealthEvaluator`(1초)가 지표·수신 상태를 판정 → 같은 알람 경로 | 같음 | `data-alerting` |
| **감사** | 변경·로그인·내보내기와 **같은 PostgreSQL 트랜잭션**으로 `platform.audit_outbox`에 기록 → 전달기 `AuditDeliverer`가 체인 순번·해시를 매겨 ClickHouse에 씀 → 화면·CSV·무결성 검사는 ClickHouse에서 | PostgreSQL(전달 전), ClickHouse `audit_event_v2`(본체) | `platform-audit`, access.md §4.4 |
| **진행 중인 DDoS 공격** | 수신 로그가 ClickHouse에 들어올 때 MV가 `ddos_attack_state`를 갱신 → 화면(`monitor.ddos`, 5초)이 질의를 폴링 | ClickHouse `ddos_attack_state` | `schema/ddl/clickhouse/create.sql`, `data-query` |
| **모니터링 화면의 숫자** | 보드(`schema/content/boards/*`)의 `refresh_s`마다 server가 ClickHouse를 질의 | ClickHouse(원본·롤업) | `data-query`, `app-visibility-*` |

- **모니터링의 실시간성은 `갱신 주기 + 저장 지연`이다**(MO-K1). 화면 값이 ClickHouse에서 오므로, 수신 → 검색 가능(ST-K2)이 늦으면 5초·10초 갱신도 그만큼 늦다. 화면이 "기준 시각"을 보이는 이유다(P4).
- **알람 판정·저장·통지가 모두 server 한 프로세스와 PostgreSQL에 있다.** 둘이 멈추면 알람이 조용해지므로, 알람 화면 머리에 "알람 엔진 마지막 판정 시각"을 늘 보이고 멈추면 경고 띠를 띄운다(§9.1). 밖으로 알리는 감시는 MVP 다음이다.
- **내부 API는 루프백 HTTP + 공유 토큰이다**(`X-Internal-Token`, FX10). 토큰은 설치·업그레이드가 만들어 root 전용 비밀 파일(`server.env`와 ingest·realtime·forwarder `.env`에 같은 값)로 넘기고, `/internal/metrics`만 토큰 없이 열려 있다. 값이 없거나 개발 기본값이면 설치물은 기동하지 않는다. 같은 `clips` 계정의 프로세스까지는 막지 못한다.
- **보고서 시간대:** 보고서의 추이 막대(1일·6시간 등)는 **시스템 시간대 자정부터 간격씩** 나눈다(IR `time_series.time_zone`, 서울이면 00:00 경계). 시간대를 주지 않는 대시보드·관제 추이는 UTC 그대로다. **알람 요약**(기간 안 생긴·해결·기간 끝 미처리 알람과 평균 처리 시간)은 `GET /api/v1/alerts/summary`가 `data-alerting`의 같은 계산으로 내고 보고서 화면·PDF·Excel이 그 숫자를 쓴다.

---

## 5. 저장과 조회

### 5.1 ClickHouse

| 항목 | 방향 (상세 설계는 별도 문서) |
|---|---|
| 테이블 | §4.2의 카테고리별 테이블 + 장비 고유 필드는 Map |
| ORDER BY | `tenant_id`를 선두에 두고 카테고리, 시간, 장비, 주요 필드 순. 검색 패턴을 보고 확정 |
| 보조 인덱스 | IP·hash에는 bloom filter, URL·공격명에는 ngram/token bloom filter, 필요하면 IP 중심 projection |
| 롤업 | 1분·1시간·1일 Materialized View(AggregatingMergeTree). **통계와 대시보드는 롤업만 사용**(**MVP 현재:** "선통계는 최소로" — 원본 질의가 기준을 맞추면 롤업을 만들지 않는다, MG-D9·PA-1. 롤업을 어디까지 둘지는 장비 측정 뒤 정한다. 롤업 오류는 원본 저장을 막지 않고 알람 + `clips-ctl rollup recompute`로 다시 계산한다) |
| 보관 | 파티션과 TTL. status·메트릭성 로그는 TTL 7~30일. hot(SSD) → cold(HDD)는 storage policy로 이동 |
| 코드값 | Dictionary |
| 클러스터 | shard × replica + ClickHouse Keeper 3대. shard를 추가할 때 기존 데이터는 재배치하지 않음 |

### 5.2 clips-server의 Query Service

- 사용자는 SQL을 직접 실행하지 않는다. **검색 DSL → SQL**로 변환한다.
- 강제 사항: 테넌트 필터, 시간 범위 필수, 결과 행 수·메모리 제한, 개인정보 마스킹, 롤업·원본 테이블 자동 선택.
- ClickHouse 결과는 스트리밍으로 전달한다(힙에 모두 올리지 않음). ClickHouse에는 ORM을 쓰지 않는다.
- 같은 DSL을 검색, 실시간 탐지 룰, 전송 필터에서 공유한다. 파서는 server(Java) 한 곳에 두고, 다른 프로세스에는 IR로 전달한다.
- 저장소 교체를 위해 `QueryEngine` 인터페이스로 추상화한다(§5.3).

### 5.3 저장소 교체 구조 (Lucene / ClickHouse 비교용)

기존 제품은 Lucene으로 저장한다. 새 아키텍처에서 두 저장소를 같은 조건으로 비교할 수 있도록 저장과 조회를 인터페이스로 분리한다.

```
loggen ─▶ clips-ingest ─▶ [Journal] ─┬─▶ store-clickhouse ─▶ ClickHouse ◀─┐
                                     └─▶ store-lucene(Java, 조회 API 내장) ◀┤
clips-web ─▶ clips-server: DSL → [QueryEngine] ─┬─ ClickHouseEngine ───────┘
                                                └─ LuceneEngine
```

| 인터페이스 | 역할 |
|---|---|
| `StoreWriter` | Journal 배치를 받아 저장하고, offset을 커밋하고, 보관 기간을 관리 |
| `QueryEngine` | DSL AST 실행: 검색(필터·정렬·페이징), 집계(Top-N·시계열·distinct), 건수 |

- Lucene은 라이브러리이므로 저장과 조회를 함께 하는 Java 프로세스(store-lucene)가 필요하다. 기존 Lucene 코드를 이식해 재사용한다.
- 구조적 차이: ClickHouse는 수평 확장, 복제, 롤업, 멀티테넌시 격리를 기본 기능으로 제공한다. Lucene은 이를 직접 구현해야 한다.

| 기능 | 예상 우위 |
|---|---|
| 특정 값의 장기 이력, 부분 일치 검색 | Lucene (ClickHouse는 인덱스 설계로 보완) |
| Top-N, 시계열, 다차원 통계, 롤업 | ClickHouse |
| HDD에서 대량 결과 조회 | ClickHouse (순차 읽기) |
| 디스크 사용량, 쓰기량 | ClickHouse (5~10배 적음) |
| 수평 확장, 멀티테넌시 | ClickHouse |

---

## 6. 서비스 상세

### 6.1 서비스와 데이터 원천

| 서비스 | 데이터 원천 | 처리 프로세스 |
|---|---|---|
| S1 로그 검색 | ClickHouse 원본 테이블 | server |
| S2 통계 검색 | ClickHouse 롤업 (필요하면 원본) | server |
| S3 장비별 분석 | ClickHouse 카테고리 테이블 + 롤업 + 상태 이력 | server |
| S4 실시간 모니터링 | realtime 상태·실시간 통계 (+ 최근 추이는 ClickHouse 롤업) | realtime → server → web |
| S5 알람 | realtime(실시간 룰), server(주기 룰), clips_event | realtime, server |
| S6 보고서 | ClickHouse 롤업, 상태 이력, clips_event | server |
| S7 로그 전송 | Journal(received, event) | forwarder |
| S8 연동 REST API | ClickHouse, clips_event, 장비 API | server |
| S9 AI Assistant | server API | worker |

### 6.2 S1 로그 검색

| 기능 | 내용 |
|---|---|
| 통합 검색 | 하나의 검색창으로 모든 장비 로그를 공통 필드 기준으로 검색. 결과는 시간순으로 합쳐 보여주고, 장비와 카테고리로 좁힐 수 있다 |
| 장비별 검색 | 장비·로그 종류를 고르면 고유 필드까지 조건으로 쓸 수 있다 |
| 검색 편의 | 필드 클릭 필터, 코드값 라벨, 필드 설명 툴팁(스키마), 자동완성, 시나리오 검색 템플릿, 저장 검색, 자주 쓰는 Lucene 문법 호환 |
| 피벗·추적 | IP, 사용자, 세션 기준으로 장비를 가로지르는 타임라인 |
| 내보내기 | CSV, Excel (스트리밍, 권한·감사로그 적용) |

### 6.3 S2 통계 검색

- 기간, 조건, 기준 필드를 고르는 집계 화면: Top-N, 시간 추이, 다차원 교차 통계, 고유값 개수, 기간 비교
- 결과에서 검색 화면으로 드릴다운
- 자주 쓰는 통계는 저장해 대시보드 위젯이나 보고서 항목으로 재사용

### 6.4 S3 장비별 분석

장비 유형마다 분석 화면 묶음(분석 팩)을 둔다. 분석 팩은 콘텐츠로 관리하므로 엔진을 바꾸지 않고 추가·수정할 수 있다.

| 장비 | 분석 항목 (예) |
|---|---|
| XTG / TG | 정책별 허용·차단, 트래픽(앱·사용자·국가), VPN·ZTNA 사용 현황과 이상 접속, 웹·DNS·C&C 필터, 안티바이러스·DLP |
| AIPS / IPS | 공격 유형·시그니처·출발지 분석, 차단 효과, 자산 인지 |
| DPX | DDoS 공격 이력(시작·종료·규모·대상), 방어 필터별 차단, 국가 기반 차단 |
| TMS | 탐지 이벤트, 통계 탐지 |
| MDS | 악성파일 분석 결과, 격리, 분석 요청·응답 |
| 외부 장비 | 공통 모델 기준 범용 분석 |

### 6.5 S4 실시간 모니터링

| 화면 | 내용 |
|---|---|
| 장비 기본 모니터링 | 전 장비 공통: 연결·로그 수신 상태, CPU·메모리·디스크, HA, 회선, 마지막 수신 시각, 로그 누락 감지 |
| 장비 유형별 서비스 모니터링 | XTG: 트래픽, **VPN 연결 상태(접속 사용자·터널·전송량)**, 정책 처리량<br>DPX: 진행 중인 DDoS 공격과 방어 상태<br>AIPS: 실시간 공격 현황, 급증 감지<br>공통: Live Tail |
| **통합 모니터링** | 전체 장비 상태, 주요 서비스 지표, 진행 중 알람을 한 화면에. 이상이 있는 장비·서비스에서 상세 화면으로 이동. 화면 구성(위젯)은 사용자가 편집 가능 |

- 데이터는 realtime의 상태 모델(§4.5)과 실시간 통계에서 오며, server가 WebSocket으로 web에 보낸다.
- 최근 수 시간의 추이 그래프는 ClickHouse 1분 롤업을 쓴다.

> **MVP 현재.** realtime 상태 모델·WebSocket은 없다. 장비 상태는 **로그로만 판단**하고(MG-D6), 화면은 server가 ClickHouse·PostgreSQL을 질의한 값을 주기마다 폴링한다(관제 10초, DDoS 5초). 진행 중인 공격은 ClickHouse 상태 표에서 온다(§4.8).

### 6.6 S5 알람

| 항목 | 내용 |
|---|---|
| 탐지 방식 | 실시간 룰(realtime), 주기 쿼리 룰(server), 임계치, 장비 상태(다운, 로그 누락, 리소스) |
| 룰 관리 | 기본 룰 팩 + 사용자 룰. 과거 데이터로 시뮬레이션해 오탐을 미리 확인 |
| 억제 | 중복 묶음, 억제 시간, 예외 조건 |
| 알림 채널 | 메일, SMS, 메신저(카카오 알림톡 등), Webhook |
| 이력·처리 | 알람 이력, 확인·처리 상태, 인시던트로 묶기 |
| 출력 | 모든 알람은 clips_event로 저장되고 전송(S7)·연동 API(S8)로 제공(**MVP 현재:** PostgreSQL에 저장하고 메일·Webhook으로 통지한다. 전송·연동 API로의 제공은 MVP 다음, §4.8) |

### 6.7 S6 보고서

- 템플릿 갤러리(일간 보안 현황, 월간 보고, 장비별 보고, DDoS 대응 보고, 점검용 보고), 대시보드 → 보고서 변환
- 정기(스케줄)·수시 생성, 메일 발송
- PDF(headless Chromium을 필요할 때만 실행), Excel(Apache POI), HWP/HWPX(hwplib·hwpxlib)

> **MVP 현재.** server 안에서 만든다: PDF는 **PDFBox 3.0.8**(Noto Sans KR 부분 내장), Excel은 **fastexcel 0.20.4**. headless Chromium·Apache POI·**HWP는 쓰지 않는다**(MG-D3). 예약은 `platform-scheduler`, 생성은 작업 `report.generate`·`report.deliver`다(report.md).

### 6.8 S7 로그 전송

- 원본 스트림 선택: 수신 로그, 자체 분석 로그, 또는 둘 다 (§4.6, §4.7)
- 화면: 대상 템플릿, 변환 전후 미리보기, 예상 전송량, 테스트 전송, 대상별 상태

### 6.9 S8 연동 REST API (EDR / XDR / SOAR)

연동은 **clips가 REST API를 제공하고 외부 시스템이 호출하는 방식**으로 한다.

| API 그룹 | 예 | 용도 |
|---|---|---|
| 로그 조회 | `POST /api/v1/logs/search` | 조건 검색(공통 모델 기준, 페이징·커서) |
| 통계 조회 | `POST /api/v1/stats/query` | Top-N, 추이 |
| 알람 조회·처리 | `GET /api/v1/alerts?since=`, `PATCH /api/v1/alerts/{id}` | 신규 알람 폴링(커서 기반), 처리 상태 갱신 |
| 엔티티 이력 | `GET /api/v1/entities/ip/{ip}/history`, `.../user/{id}`, `.../hash/{sha256}` | "이 IP/사용자/해시의 최근 N일 네트워크 이력" |
| 사용자·IP 매핑 | `GET /api/v1/identity?ip=&time=` | VPN/ZTNA 로그로 만든 IP ↔ 사용자 ↔ 디바이스 매핑 (EDR host와 네트워크 로그 연결) |
| 대응 요청 | `POST /api/v1/actions/block-ip` | XTG/DPX 차단 정책 반영 요청(승인 정책, 감사로그) |
| 장비 정보 | `GET /api/v1/devices` | 장비 목록, 상태 |

- 응답 포맷은 공통 모델(OCSF 호환) JSON
- 인증: API 클라이언트 등록, OAuth2 client credentials 또는 API 키, 범위(scope) 제한, rate limit, 감사로그
- 명세는 OpenAPI로 공개하고 버전(`/v1`)을 관리
- 필요하면 알람 Webhook 발송(S5)과 로그 전송(S7)을 함께 써서 push 방식도 지원

### 6.10 S9 AI Assistant (개요, 상세 설계는 별도)

- **여러 LLM과 연동**하는 AI Assistant를 clips-worker가 제공한다(LLM 선택과 라우팅은 상세 설계에서 정함).
- AI는 clips-server API를 **사용자 권한 위임**으로 호출한다. 별도 데이터 접근 경로를 두지 않는다.
- server에 AI용 데이터 REST API(검색, 통계, 스키마 설명, 타임라인, 화면 맥락 등)를 추가한다.
- 기본 원칙: 외부 LLM 전송 전 개인정보 마스킹, 로그 내용은 데이터로만 처리(프롬프트 인젝션 방지), 쓰기 작업은 사용자 확인 후 실행, 대화와 도구 호출 감사로그.

### 6.11 공통 관리 기능

| 영역 | 기능 |
|---|---|
| 수집 관리 | 장비 자동 발견과 한 번에 등록, 장비 API로 로그 전송 설정 자동 적용, 수집 상태(EPS·지연·유실·누락), 파싱 실패율 |
| 관리 | RBAC, SSO(SAML/OIDC), LDAP, MFA, 감사로그, 마스킹 정책, 보관 정책, 라이선스 |

---

## 7. 환경별 기능 차이

### 7.1 3단계 기능 결정 모델

```
최종 사용 가능 = Platform Capability ∧ License/Plan ∧ RBAC
```

| 단계 | 결정 주체 |
|---|---|
| Platform Capability | 배포 프로파일(패키지에 포함, 서명, 고객이 바꿀 수 없음) |
| License / Plan | 서명된 라이선스(온프레미스) 또는 테넌트 요금제(SaaS) |
| RBAC | 역할과 권한 |

- 코드에서 `if (env == SAAS)`처럼 환경을 묻지 않는다. `capabilities.has("platform.network.manage")`처럼 가능한 기능을 묻는다.

### 7.2 Platform Adapter

| 인터페이스 | Appliance | VM | SaaS |
|---|---|---|---|
| `NetworkManager` | IP, 라우팅, 본딩, VLAN, DNS | 일부 | 없음 |
| `BackupProvider` | 로컬, NAS, S3, USB | NAS, S3 | 운영사 관리. 고객에게는 내보내기만 |
| `TimeSync` | NTP | NTP | 플랫폼 관리 |
| `CertificateStore` | 웹·수신 인증서 | 동일 | 테넌트 수신 인증서만 |
| `UpgradeManager` | 화면에서 업데이트, 오프라인 번들 | 동일 | 운영사 롤링 배포 |
| `HardwareMonitor` | RAID, SMART, 팬, 전원 | 디스크 용량 | 없음 |
| `DeviceConnector` | DirectLan | DirectLan | ViaEdge, CloudEnroll |
| `SecretStore` | 로컬 암호화 파일 | 동일 | Vault/KMS |

- 권한이 필요한 구현은 clips-sysagent를 통해 실행한다.

### 7.3 설정 레지스트리

```yaml
- key: system.network.interfaces
  scope: system            # system | tenant | user
  requires: [platform.network.manage]
  permission: system.admin
  ui: { menu: "시스템 > 네트워크", form: network-interfaces }

- key: data.retention.days
  scope: tenant
  limits: { max: "license.retention.max_days" }
```

- web은 `/api/capabilities`에 따라 메뉴와 설정 항목을 그린다.
- server도 같은 정의로 API를 막는다(capability가 없으면 404, 권한이 없으면 403).
- `system` 범위 설정은 SaaS에서 운영사 콘솔에서만 다룬다.

### 7.4 기능 매트릭스 (예시)

| 기능 | Appliance | VM | Edge | SaaS |
|---|---|---|---|---|
| 네트워크 설정 | ○ | △ | ○ | ✕ |
| 백업·복원 | ○ | ○ | ✕ | ✕(운영사) / 내보내기 ○ |
| NTP | ○ | ○ | ○ | ✕ |
| 하드웨어 상태 | ○ | ✕ | △ | ✕ |
| 화면에서 업그레이드 | ○ | ○ | 원격(Fleet) | ✕ |
| UDP 수신 | ○ | ○ | ○ | ✕(TLS만) |
| 로컬 계정·LDAP | ○ | ○ | 최소 | ✕(통합 IdP) |
| 테넌트 관리 | ✕(MSSP 에디션만 ○) | ✕ | ✕ | ○ |

프로파일 예:

```yaml
# profiles/appliance.yaml
platform:
  network.manage: true
  backup.local: true
  hardware.monitor: true
  upgrade.local: true
ingest:
  connectors: [direct_lan]
  protocols: [udp, tcp, tls]
tenancy: single
```

---

## 8. 확장성과 멀티테넌시

### 8.1 온프레미스 수평 확장

```
                  장비들
                    │  분배: a) L4 VIP(keepalived + IPVS DR, 출발지 IP 보존)
                    │        b) clips가 장비 API로 수신 노드 자동 배정
      ┌─────────────┼─────────────┐
 [Ingest 노드]  [Ingest 노드]  [Ingest 노드]   ingest + realtime + forwarder + Journal
      └─────────────┼─────────────┘
 [Data 노드]     ClickHouse shard×replica + Keeper×3
 [Service 노드]  server, web, worker, PostgreSQL(Primary/Standby)
```

- 장비 하나는 항상 같은 Ingest 노드로 보낸다.
- TLS는 LB가 아니라 ingest에서 종료한다(장비 인증서 식별).
- 소규모 클러스터에서는 한 노드에 여러 역할을 함께 둘 수 있다.

### 8.2 SaaS 멀티테넌시

| 항목 | 공유형 | 전용형 |
|---|---|---|
| 격리 | `tenant_id`를 ORDER BY 선두에 두고 Query Service 강제 + ClickHouse Row Policy | 클러스터 분리 |
| 보관 기간 | 요금제별 테이블 분리(`*_30d`, `*_90d`, `*_365d`) | 자유 설정 |
| 자원 보호 | 테넌트별 수집 rate limit, ClickHouse quota·settings profile, 동시 쿼리 제한 | – |
| 암호화 | 클러스터 단위 | 테넌트별 키 |

- 테넌트는 LB에서 고정된 ingest로 라우팅한다. 그러면 테넌트별 실시간 탐지를 로컬 Journal로 처리할 수 있다.
- 규모가 커지면 같은 구성을 Cell 단위로 복제한다. 처음에는 Cell 1개로 시작한다.
- 테넌트 관리와 사용량 집계는 server의 SaaS 모드 모듈로 구현한다.

---

## 9. 안정성

| 장치 | 내용 |
|---|---|
| Journal | 수신 직후 기록. 소비자 장애 후 offset부터 재개 |
| 프로세스 격리 | 수신, 실시간, 전송, 서비스를 분리 |
| 자원 우선순위 | systemd/cgroup 가중치: 수신 > 저장 > 실시간 > 전송 > 검색 > 보고서 > AI |
| 쿼리 보호 | ClickHouse quota, 쿼리당 메모리·스레드 제한, 동시 쿼리 제한, 롤업 우선 |
| 자가 감시 | 모든 프로세스가 `/health`, `/ready`, `/metrics`(Prometheus) 제공. 내장 상태 화면과 알림 |
| 자동 복구 | systemd watchdog, 재시작 정책, 시작 시 Journal 무결성 검사 |
| 고가용성 | Cluster: ClickHouse 복제 + PostgreSQL Standby + Ingest N대. 단일 장비: 정기 백업 |
| 성능 저하 모드 | RAID Rebuild를 감지하면 검색 동시성과 보고서 생성을 줄임 |

### 9.1 장애 시나리오

| 상황 | 결과 |
|---|---|
| realtime 메모리 폭증·종료 | 수집과 저장은 계속된다. 재시작 후 offset부터 따라잡는다 |
| 전송 대상 장애 | 해당 대상만 멈춘다. 보관 범위 안에서 재전송한다 |
| ClickHouse 정지 | ingest는 Journal에 계속 기록하고, 복구 후 채워 넣는다 |
| server 장애 | 화면만 영향. 수집, 실시간, 전송은 계속된다(**MVP 현재: 알람 판정·저장·통지가 server와 PostgreSQL에 있어 둘이 멈추면 알람도 멎는다.** 수집·저장은 계속되고, 알람 화면이 "엔진 마지막 판정 시각" 경고 띠를 보인다. 밖으로 알리는 감시는 MVP 다음) |
| ingest 비정상 종료 | Journal(tmpfs)은 유지된다. UDP는 재시작하는 수 초 동안 유실될 수 있다 |

### 9.2 S 프로파일 (4c/16G) 자원 배분 (초안)

| 구성요소 | CPU | 메모리 |
|---|---|---|
| clips-ingest | 0.5~1 core | 1~1.5G (Java면 2G) |
| clips-realtime | 0.5 core | 1.5~2G |
| clips-forwarder | 0.3 core | 0.5~0.7G |
| clips-server | 0.3 core | 1G (`-Xmx768m`) |
| clips-worker | 0.1 core | 0.3G |
| ClickHouse | 나머지 | 7~8G |
| PostgreSQL | – | 0.5G |
| Journal tmpfs | – | 1G |

- 동시 쿼리 3~4개, 기본 검색 범위 1시간, 통계는 롤업만 사용, 로컬 LLM 사용 불가.

> **MVP 현재(추정).** 설치 기본값(operations.md §3.3, S 프로파일): ClickHouse 7 GiB, ingest 1.5 G, realtime 2 G, forwarder 0.7 G, server 1 G(`-Xmx768m`), PostgreSQL 0.5 G, Journal tmpfs 1 GiB — 합 약 13.7 GiB라 OS와 ClickHouse 페이지 캐시에 남는 것은 2 GiB 남짓이다. server 한 프로세스가 보고서·내보내기·알람 평가·감사 전달·7일 미리보기를 함께 맡는다. **모든 프로세스가 동시에 돌 때의 검색 p95는 아직 재지 않았다**(final §4 M1·M3·M4). 측정 결과에 따라 메모리 배분이나 보고서 생성을 server 밖으로 빼는 일(새 ADR 후보)을 다시 정한다.

---

## 10. 보안

| 영역 | 내용 |
|---|---|
| 전송 구간 | Syslog TLS(RFC 5425, TLS 1.2/1.3), Edge·Cloud Link·노드 간 mTLS, 단일 노드 내부는 Unix socket |
| 수신 보호 | 등록 장비 allowlist(미등록은 격리 큐), 출발지별 rate limit, 최대 메시지 크기, 장비 인증서(선택), 파서 퍼징 |
| 인증·인가 | SSO, LDAP, MFA, RBAC(사이트·장비·기능 단위), 범위 제한 API 토큰, worker는 사용자 권한 위임 토큰만 사용(**MVP 현재:** 로컬 계정 3종(최상위·일반·읽기 관리자)의 굵은 권한 4개 — access.md. SSO·LDAP·2단계 인증·세밀한 권한·**콘솔 HTTPS(맨 마지막)**는 MVP 다음) |
| 테넌트 격리 | Query Service 강제 + ClickHouse Row Policy, 테넌트별 rate limit와 quota |
| 데이터 보호 | 저장 시 암호화(어플라이언스 LUKS, SaaS KMS), 개인정보 필드 마스킹, 필드 단위 접근 제어, 아카이브 해시체인 |
| 감사 | 로그인, 검색, 내보내기, 설정 변경, AI 대화와 도구 호출(**MVP 현재:** 설정 변경 + **로그인 성공·실패 + 내보내기 요청**. 검색·원본 조회는 MVP 다음, §4.8) |
| 프로세스 | 비권한 계정, systemd hardening(`NoNewPrivileges`, `ProtectSystem`, 514 포트용 `CAP_NET_BIND_SERVICE`만), 권한 작업은 sysagent 허용 목록으로만 |
| 비밀정보 | 0600 파일(온프레미스), Vault/KMS(SaaS) |
| 암호모듈 | 공공 납품 시 검증필 암호모듈(KCMVP) 요구에 대비 |
| 공급망 | 서명된 패키지·업데이트·이미지, SBOM, 의존성 취약점 검사, SAST |
| AI | 외부 LLM 전송 전 마스킹, 로그 내용은 데이터로만 처리, 쓰기 작업은 사용자 확인 |

---

## 11. 빌드, 배포, 테스트

### 11.1 빌드와 패키징

```
소스 ─① 빌드 1회─▶ Go 바이너리 · Java jar + jlink 런타임 · web 정적 파일
   ─② 포장─┬▶ RPM/DEB (systemd 유닛 포함) ─┬▶ 어플라이언스 OS 이미지
           │                                └▶ VM 이미지 (OVA, qcow2, VHDX, 클라우드 이미지)
           ├▶ 컨테이너 이미지 (같은 바이너리를 COPY) ─▶ Helm chart / docker compose
           └▶ 오프라인 업데이트 번들
   ─③ 서명 + SBOM
```

| 규칙 | 내용 |
|---|---|
| 환경 분기 금지 | 차이는 설정과 capability로만 표현 |
| 설정 | YAML 스키마 하나. 파일 → 환경변수 순으로 덮어씀. 경로도 설정값 |
| 로그 출력 | 파일 + 로테이션(온프레미스) 또는 stdout(컨테이너) |
| 자원 제한 | systemd(`MemoryMax`, `CPUWeight`) 또는 K8s(requests/limits) |
| 3rd-party 버전 | ClickHouse, PostgreSQL 버전을 모든 배포 형태에서 같게 고정 |
| 업그레이드 (온프레미스) | `/opt/clips/releases/<버전>` + `current` 심볼릭 링크로 교체하고, 실패 시 롤백 |

| 환경별 차이 | 온프레미스·VM | SaaS (K8s) |
|---|---|---|
| Journal tmpfs | `/dev/shm` 또는 전용 tmpfs | `emptyDir`(Memory) + spill용 PVC |
| 수신 | 호스트 포트, IPVS | LoadBalancer(UDP), `externalTrafficPolicy: Local` |
| ClickHouse | 패키지 설치 | ClickHouse Operator |
| PostgreSQL | 패키지 설치 | Managed |

**clips-deploy 구성:**

```
clips-deploy/
  packaging/   nfpm (RPM, DEB)
  systemd/     유닛 + hardening
  profiles/    S · M · L · edge · cluster · saas
  os-image/    어플라이언스 OS 구성
  packer/      VM 이미지
  docker/      Dockerfile (바이너리 COPY만)
  helm/        chart
  compose/     테스트·개발 환경
  offline/     오프라인 번들 생성기
  ci/          릴리스 파이프라인
```

### 11.2 테스트

| 단계 | 방법 |
|---|---|
| 단위 | 언어별 단위 테스트 |
| 파서 골든 테스트 | 스키마의 `example` 값으로 모듈별 샘플을 생성하고 기댓값과 비교 (159개 모듈) |
| 통합 | docker compose / Testcontainers |
| E2E | Playwright (검색, 대시보드, 보고서, 설정) |
| 프로파일별 E2E | appliance, vm, saas 프로파일별로 메뉴와 API 노출 검증. 어댑터는 Fake 구현 사용 |
| 장애 | kill -9, ClickHouse 중단, 네트워크 지연·단절(toxiproxy/tc), 디스크 가득 참, Journal 꼬리 잘림 |
| 성능·장기 | 프로파일별 부하 테스트와 24~72시간 장기 실행. **최종 인증은 실제 어플라이언스 하드웨어에서**(RAID Rebuild 상태 포함) |
| 패키지 설치 | RPM/DEB를 깨끗한 VM에 설치하고 systemd로 기동 |
| 업그레이드 | N-1 → N 업그레이드와 롤백 |
| 보안 | 파서 퍼징, TLS 점검, 권한 우회, 테넌트 격리, 의존성 스캔 |

### 11.3 clips-tools

| 도구 | 기능 |
|---|---|
| loggen | 스키마 기반 로그 생성. 장비·모듈별 실제 포맷, EPS 지정, 버스트, 실제와 비슷한 분포(IP 고유값 수, Zipf), 과거 시간으로 대량 채우기, UDP/TCP/TLS/HTTP 전송 |
| scenario | 공격 시나리오(DDoS 시작·종료, VPN 무차별 대입, C&C) |
| logsink | forwarder 출력 수신·검증. 느리거나 실패하는 대상 흉내 |
| replay | 실제 로그 파일(비식별 처리)을 원래 시간 간격으로 재생 |
| journal-cli | Journal 세그먼트 조회, 덤프, 무결성 검증, offset 확인·조정 |
| bench | 부하, 지연, 유실, 자원 측정과 리포트 자동 생성 |
| diag | 현장 진단 번들 수집(민감정보 제거) |

---

## 12. 미결정 사항

| # | 항목 | 결정 방법 |
|---|---|---|
| ~~D1~~ | ~~clips-ingest 언어 (Go / Java)~~ | **결정됨 (2026-12-18): Go — [ADR-0013](adr/0013-ingest-language.md).** 처리량은 저장소에 막혀 비슷하고 코어당 eps 1.7~2.0배·RSS 1/5.8로 갈렸다. 문서에 있던 "Java로 통일" 기준은 낡았다(realtime이 이미 Java 고정이라 통일이 불가능하고, ADR-0012로 Lucene 근거가 사라졌다). 어플라이언스 확인 조건 4개는 ADR §결정 4 |
| ~~D2~~ | ~~clips-forwarder 언어~~ | **결정됨 (2026-12-18): Go** — D1과 같다(ADR-0013 §결정 2) |
| ~~D3~~ | ~~저장소 (ClickHouse / Lucene)~~ | **결정됨 (2026-12-12): ClickHouse — [ADR-0012](adr/0012-primary-log-store.md).** Lucene은 선택 저장소로 남긴다. 어플라이언스 측정으로 확인할 조건 4개는 ADR §결정 4 |
| D4 | ClickHouse 테이블 상세 (ORDER BY, 인덱스, 롤업, TTL) | 별도 설계 문서 |
| D5 | 어플라이언스 디스크 구성 | 현재 RAID 컨트롤러(캐시 유무), 디스크 수·용량, stripe 크기 확인 |
| D6 | 기존 검색·통계 기능 목록과 현재 실측치 | 기존 제품에서 정리 |
| D7 | 공통 모델 상세(공통·카테고리 필드 목록, 159개 모듈 매핑, 타입 컬럼으로 승격할 고유 필드) | clips-schema 작업 |
| D8 | 장비별 분석 팩과 서비스 모니터링 항목 상세 | 장비별 요구사항 정리 |
| D9 | AI Assistant 상세 (LLM 연동·라우팅, 도구, 보안) | 별도 설계 |

### 12.1 Go / Java 비교 요약

| 항목 | Go | Java (21 이상) |
|---|---|---|
| CPU | 기준 | 약 1.2~1.5배 |
| 메모리 | 기준 | 약 2~3배 |
| 배포물 | 단일 정적 바이너리, 교차 컴파일 | jar + jlink 런타임 |
| server와 코드 공유 | IR과 코드 생성으로 공유 | 직접 공유 |
| Lucene | 불가 | 가능 |
| 학습 비용 (Java 개발자) | 기본 2~4주, 고성능 코드 2~3개월 | 없음 (고성능 기법은 별도 학습) |

Java로 구현할 때의 규칙: Netty와 pooled ByteBuf, 링버퍼(Disruptor), 이벤트 객체 재사용, 정규식 미사용 byte 파싱, RowBinary 직접 작성, 고정 힙(`-Xms` = `-Xmx`), 대용량 버퍼는 off-heap.

---

## 13. PoC 계획 (우선 구현·검증 범위)

우선 검증 대상은 **로그 저장, 검색, 통계**다.

| 단계 | 내용 |
|---|---|
| P1 | clips-schema 일부 정리: 대상 로그(XTG 2101/2102/2201, DPX 3020/3170/3171, TG 1020/1021/1100, AIPS event), 공통 필드, OCSF·카테고리 매핑 |
| P2 | clips-tools: loggen, bench |
| P3 | **ingest 언어 스파이크**: 수신 → CSV·LEEF 파싱 → Journal → ClickHouse insert를 Go와 Java로 구현해 측정 |
| P4 | **저장소 비교**: store-clickhouse / store-lucene, ClickHouseEngine / LuceneEngine |
| P5 | server 검색·통계 (DSL 일부: 필터, 정렬, 페이징, Top-N, 시계열, 건수, 부분 일치) |
| P6 | 측정과 비교 리포트 → D1~D3 결정 |

### 13.1 쿼리 세트 (초안, 기존 기능 기준으로 확정)

| ID | 유형 | 예 |
|---|---|---|
| Q1 | 최근 로그 목록 | 최근 1시간, 최신순 100건, 페이지 이동 |
| Q2 | 필드 일치 | 24시간, action=차단 AND dport=445 |
| Q3 | 특정 IP 장기 이력 | 출발지 또는 목적지 IP = x, 30일 |
| Q4 | 부분 일치 | URL에 "login" 포함, 7일 |
| Q5 | 복합 조건 | 장비 + 정책 + 국가 + 시간 |
| Q6 | 대량 내보내기 | 1일 조건 결과 10만 건 CSV |
| Q7 | Top-N | 1일 출발지 IP Top 10, 공격명 Top 10 |
| Q8 | 시계열 | 30일 일별 차단 건수, 1일 5분 단위 추이 |
| Q9 | 다차원 통계 | 국가 × 공격 유형 × 장비 (7일) |
| Q10 | 고유값 개수 | 1일 고유 출발지 IP 수 |
| Q11 | 대시보드 동시 부하 | 위젯 10개 × 사용자 5명 |
| Q12 | 세션 추적 | session_id로 여러 장비 로그 결합 |

### 13.2 측정 지표

| 분류 | 지표 |
|---|---|
| 수신·저장 | 최대 지속 eps, CPU·메모리, 수신 후 검색 가능해질 때까지 지연 |
| 디스크 | 이벤트당 바이트, 일 사용량, 쓰기 MB/s·IOPS |
| 검색·통계 | Q1~Q12의 p50/p95. 수신 부하가 걸린 상태에서 1일·30일·90일 데이터로 측정 |
| 안정성 | 병합 중 응답 변동, 재시작 복구 시간, 보관 삭제 영향, RAID Rebuild 중 성능 |
| 언어 스파이크 | 코어당 eps, RSS, GC 멈춤 p99, 처리 지연 p99, 유실률, 구현 시간·코드량 |

### 13.3 환경

- 현재 어플라이언스 (SATA HDD, RAID 5)
- S 프로파일 VM (4c/16G)
- 비교 대상끼리 메모리 상한을 같게 맞춘다

### 13.4 저장소 판정 기준 (가중치 예시)

| 항목 | 가중치 |
|---|---|
| 검색 응답 (Q1~Q6) | 25% |
| 통계 응답 (Q7~Q11) | 25% |
| 수신 성능과 동시 부하 시 안정성 | 20% |
| 디스크 효율 | 15% |
| 확장성, 멀티테넌시, 개발 비용 | 15% |

---

## 부록 A. 저장소 구성 (안)

```
clips/
  services/    배포되는 프로세스
    ingest/  realtime/  forwarder/  server/  worker/  sysagent/  store-lucene/
  journal/     라이브러리 (ingest·realtime·forwarder·store-*가 링크)
  web/         정적 파일 (clips-web)
  spec/        Journal 포맷, IR, 내부 API 명세
  schema/      (clips-schema) log-schema.json, 매핑, 코드 생성기
  tools/       (clips-tools)
  deploy/      (clips-deploy)
  docs/
```

## 부록 B. log-schema.json 참고 사항

- 위치: `schema/log-schema.json`
- 타입 표기가 섞여 있다(`숫자/long/int`, `문자열/string`, `ip/ip 타입`). 스키마 레지스트리에서 표준화해야 한다.
- `searchIndex`가 비어 있는 필드가 585개다.
- status·통계성 로그(XTG 2501~2514, DPX 3300~3392 등)가 상당수다. 이들은 metrics 테이블로 분리하고 짧은 TTL을 적용한다.
