# 목표 아키텍처 (Target Architecture)

> 상태: 초안 — **2026-12-26 MVP 결정에 맞춰 §3.1·§4.1·§5·§6·§7을 갱신했다.** 승인은 사용자 확인 대기
> **범위는 [spec/mvp-goals.md](spec/mvp-goals.md)가 우선한다.** 단계 표(§6)와 이 문서가 어긋나면 mvp-goals와 [mvp-gap/final-2026-12.md](spec/mvp-gap/final-2026-12.md)를 따른다.
> 목적: clips가 앞으로 확장될 범위(정책 관리, SaaS, SASE 관리 콘솔)를 고려해 **계층, 경계, 의존 방향**만 정한다.
> 상세 설계는 각 단계를 시작할 때 한다. 현재 단계의 상세 설계는 [architecture.md](architecture.md)에 있다.
> 되돌리기 어려운 결정은 [ADR](adr/README.md)로 기록한다.

---

## 1. 범위

| 구분 | 내용 | 시기 |
|---|---|---|
| 가시성 (Visibility) | 로그 수집·저장, 검색, 통계, 장비별 분석, 실시간 모니터링, 알람, 보고서, 로그 전송, 연동 API, AI Assistant | 현재 |
| 관리 (Management) | 장비 정책 설정·관리: 정책 객체, 버전, 승인, 배포, 동기화, 로그 기반 정책 최적화 | 추후 |
| 배포 확장 | SaaS, Edge, Fleet | 추후 |
| SASE 관리 콘솔 | SASE 정책, PoP, 에이전트 관리. 이 문서의 공통 계층을 재사용 | 추후 |

이 문서에서 정하지 **않는** 것: 정책 객체 모델 상세, 승인 절차 상세, SASE 기능과 화면, AI 상세.

---

## 2. 계층 구조

```
┌──────────────── ① 제품 앱 (Apps) ─────────────────────────────────────┐
│ visibility : 검색 · 통계 · 장비별 분석 · 모니터링 · 알람 · 보고서 · 전송 설정 │  ← clips (현재)
│ policy     : 정책 설정 · 버전 · 승인 · 배포 · 정책 최적화                  │  ← clips (추후)
│ sase       : SASE 정책 · PoP · 에이전트                                  │  ← 별도 제품 (추후)
├──────────────── ② 보안 데이터 플랫폼 (Data Platform) ────────────────────┤
│ ingest · Journal · realtime(탐지·상태) · forwarder · 저장 · Query/DSL     │
│ 공통 모델(OCSF 기반) · 스키마 레지스트리 · 콘텐츠(파서·매핑·룰·상태 정의)     │
├──────────────── ③ 장비 계층 (Device) ─────────────────────────────────┤
│ 장비 등록·식별 · 장비 커넥터(상태 조회 / 로그 설정 / 정책 배포) · Fleet · PKI │
├──────────────── ④ 플랫폼 공통 (Platform) ──────────────────────────────┤
│ IAM · 조직(테넌트) 계층 · 권한 · 라이선스 · 감사 · 알림 · 작업 실행 · 스케줄러 │
│ 보고서 엔진 · 설정·capability · 외부 API 체계 · UI 기반 · AI 기반            │
└───────────────────────────────────────────────────────────────────────┘
```

### 2.1 계층별 책임

| 계층 | 책임 | 알면 안 되는 것 |
|---|---|---|
| ① 제품 앱 | 사용자 시나리오, 화면, 도메인 규칙. 하위 계층을 조합해 기능을 만든다 | 다른 제품 앱의 내부 |
| ② 데이터 플랫폼 | 어떤 보안 로그든 수집, 정규화, 저장, 실시간 처리, 조회, 전송 | 특정 장비 종류(콘텐츠로만 표현, [ADR-0009](adr/0009-data-engine-device-neutrality.md)), 제품 앱 |
| ③ 장비 계층 | 장비를 등록·식별하고, 장비와 통신하는 방법을 추상화 | 정책의 의미, 화면 |
| ④ 플랫폼 공통 | 모든 제품이 공유하는 기반 기능 | 로그, 장비, 정책 등 도메인 |

### 2.2 의존 규칙

1. **위에서 아래로만 의존한다.** ① → ② → ③ → ④ 방향, 그리고 ① → ③, ① → ④, ② → ④처럼 건너뛰는 것은 허용한다.
2. **같은 계층의 제품 앱끼리는 직접 의존하지 않는다.** policy가 visibility의 데이터를 쓸 때는 ② 데이터 플랫폼의 API를 통한다.
3. **아래 계층이 위 계층에 알려야 할 때는 이벤트를 쓴다.** 예: 장비 상태 변화를 자체 분석 로그(event 스트림)로 발행한다.
4. **모듈 간 데이터 접근은 모듈 API로만 한다.** 다른 모듈의 DB 테이블을 직접 조회하지 않는다([ADR-0005](adr/0005-postgresql-schema-separation.md)).

규칙 위반은 빌드 단계에서 검사한다(모듈 의존성 선언, ArchUnit 같은 아키텍처 테스트).

---

## 3. 프로세스와 모듈 배치

계층은 **코드 경계**다. 프로세스는 배포 단위이며 계층과 1:1이 아니다.

| 프로세스 | 포함하는 계층·모듈 |
|---|---|
| clips-ingest, clips-realtime, clips-forwarder | ② 데이터 플랫폼 (+ ④의 설정·capability 클라이언트) |
| clips-server | ④ 플랫폼 공통 모듈 + ③ 장비 계층 + ②의 Query 모듈 + ① 제품 앱 모듈 |
| clips-web | ④ UI 기반(콘솔 틀, 디자인 시스템) + ① 제품 앱 화면 모듈 |
| clips-worker | ④ AI 기반 + 제품별 AI 도구 |
| clips-sysagent | ④ 플랫폼 어댑터(권한 작업) |

### 3.1 clips-server 내부 모듈 (멀티모듈)

```
services/server/                          ← 목표 모양 (아래 "MVP 현재"가 실제)
  platform-iam          platform-org         platform-authz      platform-license
  platform-audit        platform-notify      platform-job        platform-scheduler
  platform-report       platform-settings    platform-api        (platform-ai-api)
  device-registry       device-connector     device-fleet        device-pki
  data-query            data-schema          data-rules          data-forward-config
  app-visibility-*      (search, stats, analysis, monitoring, alarm, report-content, dashboard)
  app-policy-*          (추후)
  bootstrap             ← 모듈 조립, 실행 파일
```

**MVP 현재 (2026-12-26) — 실제 모듈:**

| 계층 | 모듈 | 하는 일 |
|---|---|---|
| platform | `platform-job` · `platform-audit` · `platform-authz` · `platform-iam` · `platform-report` · `platform-scheduler` · `platform-backup` | 작업 실행 · 감사(아웃박스·해시체인) · 굵은 권한 표 · 계정·세션 · PDF·Excel 그리기 · 예약 깨우기 · 설정 백업·복원 |
| device | `device-registry` | 장비 대장 |
| data | `data-ingest-config` · `data-alerting` · `data-forwarding` · `data-query` · `data-store-clickhouse` | 수신 설정·스냅샷 · 알람 저장·처리·통지·상태 평가 · 전송 규칙·스냅샷 · 검색 질의·저장 검색 · ClickHouse 저장·조회 |
| app | `app-visibility-search` · `app-visibility-ops` · `app-visibility-report` | 검색·통계 API · 수신 설정·장비·운영 API · 보고서 예약·이력·생성 |
| 조립 | `bootstrap` (+ 계층 규칙 검사 전용 `architecture-test`) | |

- 목표 목록의 `platform-org`·`platform-license`·`platform-settings`·`platform-notify`·`platform-api`·`device-connector`·`device-fleet`·`device-pki`는 **아직 없다.** 알림 채널(메일·Webhook)은 `data-alerting`이 맡고, 설정은 `platform-backup`(백업·복원)과 각 모듈의 설정 표가 나눠 맡는다. 장비 커넥터는 만들지 않는다(MG-D6).
- 알람(`/api/v1/alerts`)과 전송은 **데이터 플랫폼(②) API**라서 `data-*`에 있다(ADR-0008 표). 그래서 알람 설정·저장 검색의 PostgreSQL 스키마도 `data`다(§5).

- 처음에는 **하나의 프로세스(clips-server)에 모두 넣는다.** 서비스 분리는 하지 않는다.
- SASE 콘솔이 필요해지면 `platform-*`, `device-*`, `data-*`를 **라이브러리로 재사용**하거나, **별도 공통 서비스로 분리**한다. 어느 쪽인지는 그때 결정한다.

### 3.2 clips-web 구조

```
web/
  shell/          콘솔 틀: 레이아웃, 내비게이션, 로그인, capability·권한 기반 메뉴
  design-system/  공통 컴포넌트, 차트, 검색·필터 컴포넌트, 위젯 프레임워크
  apps/visibility/
  apps/policy/    (추후)
```

---

## 4. 주요 흐름

### 4.1 가시성 (읽기 중심)

```
장비 ─▶ ② ingest ─▶ Journal ─▶ 저장(ClickHouse) ◀─ ② data-query ◀─ ① app-visibility ◀─ web
                       └─▶ ② realtime(탐지·상태) ─▶ event 스트림 ─▶ ④ 알림 / ② forwarder
```

> **MVP 현재.** `event` 스트림은 아직 쓰지 않는다. realtime의 탐지 결과는 server 내부 API로 직접 넘어가 PostgreSQL에 저장되고 통지된다. 실제 경로는 [architecture.md](architecture.md) §4.8에 있다.

### 4.2 관리 (쓰기 중심, 추후)

```
web ─▶ ① app-policy ── 변경 요청 ─▶ 승인 ─▶ ④ platform-job ─▶ ③ device-connector ─▶ 장비
          │                                    │
          ├─▶ ④ platform-audit (변경 전후 기록)   └─▶ 장비별 결과·재시도
          └─▶ ② data-query (정책 사용 로그 → 정책 최적화 제안)
```

- 정책 데이터는 `policy` 스키마에 둔다([ADR-0005](adr/0005-postgresql-schema-separation.md)). 유형마다 테이블을 만들지 않고 **공통 축 컬럼 + JSONB 본문 + 참조 역색인**으로 담는다([ADR-0010](adr/0010-metadata-store.md) §3).
- 배포는 작업 실행 프레임워크로 실행한다([ADR-0007](adr/0007-job-execution-framework.md)).
- 장비 통신은 장비 커넥터를 통한다([ADR-0004](adr/0004-device-model-and-connector.md)).

### 4.3 SASE 관리 콘솔 (추후)

```
SASE 장비·PoP·에이전트 로그 ─▶ ② 데이터 플랫폼 (콘텐츠만 추가)
SASE 콘솔 ─▶ ① app-sase ─▶ ② data-query / ③ device-* / ④ platform-*
```

- 로그 수집·분석은 SASE 로그용 콘텐츠(스키마, 파서, 매핑, 상태 정의, 분석 팩)만 추가한다.
- 사용자, 조직, 권한, 감사, 알림, 작업 실행, 장비 등록은 공통 계층을 쓴다.

---

## 5. 데이터 소유

| 데이터 | 소유 계층·모듈 | 저장소 |
|---|---|---|
| 조직, 사용자, 그룹, 역할, 권한 바인딩, API 클라이언트, 라이선스, 설정 | ④ platform | PostgreSQL `platform` |
| 작업, 작업 대상, 스케줄 | ④ platform-job | PostgreSQL `platform` (job 테이블) |
| 장비, 장비 그룹, 연결 정보(비밀정보 참조), 커넥터 상태 | ③ device | PostgreSQL `device` |
| 스키마 버전, 룰 IR, 전송 설정, 콘텐츠 버전, **수신 설정(리스너·로그 유형), 알람 룰·알람·채널, 저장 검색** | ② data | PostgreSQL `data` |
| 로그, 롤업, 상태 이력, 자체 분석 로그, **감사로그** | ② data | ClickHouse |
| **보고서 예약·이력**(MVP 현재 `visibility`에 있는 것) | ① visibility | PostgreSQL `visibility` |
| 대시보드·보드 정의 | MVP는 콘텐츠 파일(`schema/content/boards`). 사용자 대시보드(저장·공유)는 MVP 다음 | – |

> **MVP 현재와 달라진 곳.** 목표 표는 "저장 검색·알람 설정"을 `visibility`에 두었으나, 실제로는 `data-query`(`data.saved_search`)와 `data-alerting`(`data` 스키마)이 갖는다. 이유: `/api/v1/alerts`와 로그 질의는 **데이터 플랫폼 API**이기 때문이다(ADR-0008 표). ADR-0005의 "모듈별 스키마"와는 맞는다. 다음 단계에서 `visibility`로 옮길지는 그때 정한다.
| 정책 객체(**현재 버전**), 변경 요청 | ① policy (추후) | PostgreSQL `policy` ([ADR-0010](adr/0010-metadata-store.md)) |
| 정책 **버전 이력·승인본 스냅샷** | ① policy (추후) | 감사 이벤트는 ClickHouse, 스냅샷은 파일·오브젝트 스토리지 ([ADR-0010](adr/0010-metadata-store.md) §4) |

---

## 6. 단계별 진화

| 단계 | 범위 | 이 문서와의 관계 |
|---|---|---|
| 0. 기반 정리 | 이 문서, ADR 0001~0010 | – |
| 1. PoC (완료) | 저장·검색·통계 검증, ingest 언어(Go, ADR-0013)·저장소(ClickHouse, ADR-0012) 결정 | ② 데이터 플랫폼 일부 |
| 2. clips MVP (**현재**, 범위는 [mvp-goals.md](spec/mvp-goals.md)) | 수집(UDP·TCP·HTTP), Journal, 저장, 검색, 통계, **장비 유형별 분석(방화벽·IPS·DDoS 3종을 깊게)**, 대시보드, **로그로만 하는 모니터링**, 알람(메일·Webhook), 보고서(PDF·Excel), **로그 전송(forwarder)**, 사용자·권한·감사, 설치·업그레이드·백업(RPM) | ④는 **필요한 모듈만** 구현(iam, authz, audit, job, scheduler, report, backup — org·notify·settings는 만들지 않았다, §3.1) |
| 3. clips 완성 | 서비스 모니터링 확장(Live Tail·벽걸이), 연동 API, AI, 알람·감사 전송(FW-G3), TLS 수신, 아카이브, 콘솔 HTTPS(맨 마지막) 등 MVP에서 뺀 것 | ① visibility 완성 |
| 4. 정책 관리 | 정책 모델, 버전, 승인, 배포, 동기화, 정책 최적화 | ① policy 추가, ③ 커넥터에 정책 배포 기능 추가 |
| 5. SaaS / Edge | 멀티테넌트, Edge, Fleet | ④ org 계층과 ③ fleet 확장 |
| 6. SASE 콘솔 | SASE 제품 앱 | ①에 sase 추가, ②~④ 재사용 |

4~6단계의 순서는 사업 우선순위에 따라 바꿀 수 있다.

**각 단계를 시작할 때:**
1. 해당 단계의 상세 설계를 작성한다.
2. 이 문서와 ADR에 어긋나는지 확인한다.
3. 결정을 바꿔야 하면 새 ADR을 작성한다. 기존 ADR은 "대체됨"으로 표시한다.

---

## 7. ADR 목록

| ADR | 제목 | 상태 |
|---|---|---|
| [0001](adr/0001-layered-architecture-and-module-boundaries.md) | 계층 구조와 모듈 경계 | 승인 |
| [0002](adr/0002-organization-tenant-hierarchy.md) | 조직(테넌트) 계층 모델 | 승인 |
| [0003](adr/0003-permission-model.md) | 권한 모델 | 승인 |
| [0004](adr/0004-device-model-and-connector.md) | 장비 모델과 장비 커넥터 | 승인 (MVP는 커넥터를 만들지 않는다, MG-D6) |
| [0005](adr/0005-postgresql-schema-separation.md) | PostgreSQL 스키마 분리 | 승인 |
| [0006](adr/0006-audit-log-model.md) | 감사로그 모델 | 승인 (MVP는 범위를 좁힌다 — access.md AC-D4·D18) |
| [0007](adr/0007-job-execution-framework.md) | 작업 실행 프레임워크 | 승인 |
| [0008](adr/0008-api-and-naming-conventions.md) | API 경로·버전과 이름 규칙 | 승인 |
| [0009](adr/0009-data-engine-device-neutrality.md) | 데이터 엔진의 장비 중립성 | 승인 |
| [0010](adr/0010-metadata-store.md) | 메타데이터 저장소 선택과 최소 유지 원칙 | 승인 (세션 줄은 0014가 대체) |
| [0011](adr/0011-ocsf-conformance.md) | OCSF 준수 방식 | 승인 |
| [0012](adr/0012-primary-log-store.md) | 기본 로그 저장소 선택 (ClickHouse) | 승인 |
| [0013](adr/0013-ingest-language.md) | clips-ingest·clips-forwarder 구현 언어 (Go) | 승인 |
| [0014](adr/0014-server-side-session.md) | 세션은 서버 세션(PostgreSQL)으로 둔다 | 승인 |

---

## 8. 미결정 사항

| 항목 | 결정 시점 |
|---|---|
| 플랫폼 공통 모듈을 SASE와 공유하는 방식 (라이브러리 / 공통 서비스) | SASE 콘솔 착수 시 |
| 정책 관리 상세(객체 모델, 승인 절차, 장비별 정책 차이 처리) | 4단계 착수 시 |
| web 분리 배포(마이크로 프론트엔드 등) 필요 여부 | SASE 콘솔 착수 시 |
| AI 상세 | 별도 설계 |
