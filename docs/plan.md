# clips 개발 계획

> 상태: 초안 — **2026-12-26 §1·§5를 MVP 결정에 맞춰 갱신했다.** 승인은 사용자 확인 대기
> **범위는 [spec/mvp-goals.md](spec/mvp-goals.md)가 우선한다.** 단계 0~1은 끝났고 지금은 단계 2(MVP)다. 작업 상태는 [plan/tasks/](plan/tasks/README.md)와 [spec/mvp-gap/final-2026-12.md](spec/mvp-gap/final-2026-12.md)에 있다.
> 기준 문서: [target-architecture.md](target-architecture.md), [architecture.md](architecture.md), [ADR](adr/README.md)
> 병렬 진행 방식: Paseo 워크스페이스(git worktree)마다 작업 흐름 하나, 에이전트 하나

---

## 1. 단계 요약

| 단계 | 목표 | 완료 기준 |
|---|---|---|
| **0. 기반** | 저장소 골격, 공통 계약(spec), 개발 환경, 에이전트 작업 규칙 | 모든 흐름이 서로 기다리지 않고 시작할 수 있음 |
| **1. PoC** | 저장·검색·통계 검증, ingest 언어 결정, 저장소 결정 | 비교 리포트 + 콘솔에서 직접 검증 + ADR(저장소, ingest 언어) 승인 |
| **2. MVP** (현재) | 어플라이언스용 clips 1차: 수집, 저장, 검색, 통계, 장비 유형별 분석(방화벽·IPS·DDoS), 로그로만 하는 모니터링, 알람, 보고서, **로그 전송**, 사용자·권한·감사, 설치·업그레이드·백업(RPM) | mvp-goals의 기준 번호(G·K)를 기준 장비(S 프로파일 4코어/16 GiB, 지속 2만 eps)에서 충족. 지금 코드 판정은 최종 점검(final-2026-12) — 남은 것은 장비 측정과 사람 확인. M·L 프로파일 성능 기준은 mvp-goals에 없다 |
| **3. clips 완성** | MVP에서 뺀 것: 서비스 모니터링 확장(Live Tail·벽걸이), 연동 API, AI, 알람·감사 전송, TLS 수신, 아카이브, 콘솔 HTTPS(맨 마지막) 등 | 기능 요구사항 S1~S9 충족 |
| **4~6** | 정책 관리, SaaS/Edge, SASE 콘솔 | 단계 시작 시 상세 계획 |

---

## 2. 저장소 구조 (단계 0에서 생성)

병렬 작업의 충돌을 줄이려면 **흐름마다 담당 디렉터리가 겹치지 않아야** 한다.

```
clips/
  CLAUDE.md / AGENTS.md   에이전트 공통 작업 규칙
  spec/                   공통 계약: journal(proto), ir(JSON Schema), openapi
  schema/                 clips-schema: log-schema.json, 매핑, generator/(코드 생성기)
  journal/                Journal 구현 — 라이브러리 (go, java reader)
  services/               배포되는 프로세스
    ingest/               데이터 경로 (언어 스파이크: ingest/go, ingest/java)
    realtime/  forwarder/
    server/               Java 멀티모듈 (platform-*, device-*, data-*, app-*)
    worker/               AI (기존)
    store-lucene/         PoC용
  web/                    정적 파일: shell, design-system, apps/*
  tools/                  clips-tools: loggen, bench, journal-cli ...
  deploy/                 compose, packaging, helm, profiles
  docs/
```

---

## 3. 단계 0: 기반 (주로 순차, 약 1주)

| ID | 작업 | 산출물 | 비고 |
|---|---|---|---|
| F1 | 문서·스키마 커밋 | docs, `schema/log-schema.json`을 develop에 커밋 | 완료 |
| F2 | 에이전트 작업 규칙 | `AGENTS.md`(본문) + `CLAUDE.md`(AGENTS.md 참조): 디렉터리 소유, 빌드·테스트 명령, 커밋·PR 규칙, ADR 준수 | 완료 |
| F3 | 저장소 골격 | 위 디렉터리, Gradle 멀티모듈(server, store-lucene, ingest/java, journal/java, schema/generator), Go 모듈(tools, services/ingest/go, journal/go), `mise.toml` | 완료 |
| F4 | 공통 계약 v0 | `spec/journal`(레코드 proto, 세그먼트 형식), `spec/ir`(필터·집계 AST), `spec/openapi`(검색·통계 API 초안), `QueryEngine`·`StoreWriter` 인터페이스 | **이게 있어야 PoC 흐름이 병렬로 돈다** |
| F5 | 개발 인프라 | `deploy/compose`: ClickHouse, PostgreSQL. 흐름별 DB 이름 분리 규칙 | |
| F6 | CI 기본 | 빌드, 단위 테스트, 아키텍처 테스트 자리 | |
| F7 | Paseo 설정 | 프로젝트 등록, `paseo.json` 스크립트(infra, test) | §7 |

F2~F4는 사람이 검토하고 승인한 뒤 단계 1을 시작한다.

---

## 4. 단계 1: PoC 작업 흐름 (병렬)

| 흐름 | 작업 | 담당 디렉터리 | 선행 | 재사용 |
|---|---|---|---|---|
| **A. schema** | 스키마 정제(타입 표준화), PoC 대상 모듈의 공통 모델·카테고리 매핑, 파서 정의, Go·Java 코드 생성, 골든 샘플 | `schema/` | F4 | danbi-schema(Registry, DdlGenerator) |
| **B. tools** | loggen(포맷별 생성, EPS, 분포, 과거 시간 대량 채우기, UDP/TCP/TLS), bench 골격 | `tools/` | F4 (A의 출력은 나중에 연결) | danbi-tools/loadgen |
| **C. journal** | Journal 구현(tmpfs + spill, offset, 복구), Java reader, journal-cli, 장애 테스트 | `journal/`, `tools/journal-cli` | F4 | – |
| **D. ingest-go** | 수신 → CSV·LEEF 파싱 → Journal → ClickHouse insert | `services/ingest/go/` | A(v0), C(v0) | – |
| **E. ingest-java** | 같은 범위를 Java로 | `services/ingest/java/` | A(v0), C(v0) | danbi-ingest(XtgFormat, RowEncoder, ClickHouseWriter) |
| **F. store-ch** | ClickHouse DDL(카테고리 테이블, 롤업 MV), `ClickHouseEngine`(DSL → SQL) | `services/server/data-*`, `schema/ddl` | A(v0), F4 | danbi-api |
| **G. store-lucene** | `StoreWriter`(Journal → Lucene), `LuceneEngine`, 조회 API | `services/store-lucene/` | C(v0), F4 | 기존 Lucene 제품 코드 |
| **H. server-query** | 검색 DSL 파서(일부), 검색·통계 API, `QueryEngine` 선택 | `services/server/data-query`, `services/server/app-visibility-search` | F4 | – |
| **I. bench** | 쿼리 세트 Q1~Q12, 측정 자동화, 비교 리포트 | `tools/bench`, `docs/poc/` | B, D/E, F, G, H | – |
| **J. poc-console** | PoC 콘솔: 모니터링(수신·속도·메모리·IO·처리 흐름), 로그 검색, 통계, 수신 설정·부하 제어 화면 | `web/` | F4 (명세 기반 목 서버로 선행 개발) | – |

```
F1~F7 ──▶ A ─┬─▶ D ─┐
         C ─┼─▶ E ─┤
         B ─┤      ├─▶ I ──▶ ADR: 저장소 · ingest 언어
            ├─▶ F ─┤          ▲
            ├─▶ G ─┤          │
            ├─▶ H ─┘          │
            └─▶ J ────────────┘   (콘솔: 사람이 직접 돌려보는 검증)
```

**동시 진행 권장 수:** 처음에는 A, B, C, H 4개로 시작한다. A·C의 v0가 나오면 D, E, F, G를 추가한다. 사람이 검토할 수 있는 양을 넘기지 않는 것이 중요하다(동시에 4~5개 정도).

J(콘솔)는 `spec/openapi/`의 명세만 있으면 목 서버로 개발할 수 있으므로 **F4 직후 아무 때나 끼워 넣는다.** 다른 흐름을 기다리지 않는다.

### 4.1 판정 근거가 둘인 이유

| 근거 | 흐름 | 역할 |
|---|---|---|
| **측정 리포트** | I (bench) | D1·D3 결정의 **주 근거**. 재현 가능한 숫자 |
| **콘솔에서 직접 사용** | J (poc-console) | 체감 응답성, 부하 중 안정성, 어느 단계에서 막히는지 관찰. **보조 근거** |

콘솔에서 잰 시간은 브라우저 렌더링이 섞이므로 판정 숫자로 쓰지 않는다. 대신 콘솔은 bench가 못 보여주는 것을 보여준다 — 부하를 걸어 둔 채 검색을 눌러 보고, 처리 흐름 도식에서 적체가 어디서 생기는지 보는 일이다.

---

## 5. 단계 2: MVP 작업 흐름 (병렬)

| 흐름 | 작업 | 담당 디렉터리 |
|---|---|---|
| platform | iam, authz, audit(+아웃박스), job, scheduler, report, backup. **org·settings·notify는 만들지 않았다**(§ target-architecture 3.1) | `services/server/platform-*` |
| device | registry(장비 대장). **connector·드라이버는 만들지 않는다**(MG-D6, 상태는 로그로만) | `services/server/device-*` |
| ingest | Go(ADR-0013): UDP·TCP·HTTP 수신, 역압, 장비 식별. **TLS 수신·아카이브는 MVP ○/–** | `services/ingest/` |
| realtime | 실시간 룰 IR 실행(알람). **상태 모델·실시간 통계·Live Tail은 MVP 밖**(MO-G3 ○, 상태는 로그 질의로 본다) | `services/realtime/` |
| forwarder | 로그 전송(대상·범위·형식, 끊김 뒤 이어 보내기) — MG-D10으로 MVP에 포함 | `services/forwarder/` |
| visibility | 검색, 통계, 장비 모니터링, 보고서 API. 알람·전송은 `data-alerting`·`data-forwarding`(데이터 플랫폼 API, ADR-0008) | `services/server/app-visibility-*`, `data-*` |
| web | shell, design-system, 검색·통계·모니터링 화면 | `web/` |
| deploy | systemd, RPM/DEB, 컨테이너 이미지, compose, 프로파일 | `deploy/` |
| qa | 프로파일별 E2E, 장애 테스트, 성능 회귀 | `tools/`, `tests/` |

MVP 착수 시 흐름별 상세 작업을 `docs/plan/` 아래 작업 문서로 쪼갠다.

---

## 6. 작업 규칙

### 6.1 브랜치와 PR

| 항목 | 규칙 |
|---|---|
| 기본 브랜치 | `main`(릴리스), `develop`(통합) |
| 작업 브랜치 | `feat/<흐름>-<작업>` 예: `feat/schema-registry`, `feat/journal-core`. **origin/develop에서 분기** |
| 병합 | PR → develop. 리뷰(사람 또는 code-review) + CI 통과 후 병합 |
| 범위 | PR 하나는 흐름 하나의 담당 디렉터리만 고친다. `spec/` 변경은 별도 PR로 먼저 병합한다 |
| 동기화 | 작업 브랜치는 develop에 자주 rebase한다(하루 1회 이상) |

### 6.2 계약 우선

- 흐름 사이의 경계(Journal 포맷, IR, OpenAPI, 인터페이스)는 `spec/`에 먼저 정의하고 병합한 뒤 구현한다.
- 구현 중 계약을 바꿔야 하면 구현을 멈추고 `spec/` 변경 PR을 먼저 올린다.

### 6.3 작업 문서

각 작업은 `docs/plan/tasks/<ID>.md`에 다음을 적고 에이전트에게 준다.
- 목표
- 담당 디렉터리(이 밖은 수정 금지)
- 입력(참조할 ADR, spec)
- 산출물
- 완료 기준(실행할 테스트·명령)
- 범위 밖

---

## 7. Paseo 운영

### 7.1 구성

```
Paseo 프로젝트: clips
 ├ 워크스페이스 "lead"  (local, develop)        ← 조율 에이전트: 작업 분배, 리뷰, 병합 판단
 ├ 워크스페이스 "A schema"  (worktree, feat/schema-registry)    ← 에이전트 1
 ├ 워크스페이스 "B tools"   (worktree, feat/tools-loggen)       ← 에이전트 1
 ├ 워크스페이스 "C journal" (worktree, feat/journal-core)       ← 에이전트 1
 ├ 워크스페이스 "H query"   (worktree, feat/server-query-dsl)   ← 에이전트 1
 └ 워크스페이스 "J console" (worktree, feat/web-poc-console)    ← 에이전트 1
```

- 워크스페이스는 **git worktree 격리**로 만든다. 흐름마다 작업 디렉터리와 브랜치가 분리되어 서로의 파일을 건드리지 않는다.
- 조율 에이전트(또는 사람)는 develop 워크스페이스에서 작업 문서를 만들고, 흐름별 에이전트를 띄우고, 완료 알림을 받아 리뷰한다.

### 7.2 명령 예

```bash
# 1회: 프로젝트 등록
paseo project create /Users/momo/Developer/projects/clips

# 흐름별 워크스페이스 (origin/develop에서 분기)
paseo workspace create --isolation worktree --mode branch-off \
  --new-branch feat/schema-registry --base origin/develop --title "A schema"

# 에이전트 실행 (작업 문서를 기준으로)
paseo run --provider claude/opus --workspace <workspace-id> \
  "docs/plan/tasks/A1.md를 읽고 수행해. 담당 디렉터리 밖은 수정하지 마. 완료 기준의 명령을 모두 통과시킨 뒤 커밋하고 PR을 올려."

# 진행 확인, 후속 지시
paseo ls
paseo logs <agent-id>
paseo send <agent-id> "<후속 지시>"
```

### 7.3 공유 인프라와 포트

- 워크스페이스마다 ClickHouse를 띄우면 포트와 메모리가 충돌한다. **개발용 ClickHouse·PostgreSQL은 하나만** 띄운다(lead 워크스페이스의 `paseo.json` 스크립트).
- 흐름마다 **DB 이름을 분리**한다(예: `clips_a`, `clips_f`). 이름은 브랜치명에서 만들 수 있게 규칙을 정한다.
- 성능 측정(I)은 다른 작업과 겹치지 않는 시간이나 별도 장비에서 한다.

### 7.4 검토 흐름

1. 에이전트가 PR을 올리면 완료 알림을 받는다.
2. code-review로 1차 검토하고, 사람이 계약·설계 위반 여부를 확인한다.
3. develop에 병합한 뒤, 다른 흐름 에이전트에게 rebase를 지시한다.
4. 완료된 워크스페이스는 보관(archive)한다.
