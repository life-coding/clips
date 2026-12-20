# 작업 문서

에이전트에게 주는 작업 단위 문서다. 파일명: `<ID>.md` (예: `F4.md`, `A1.md`, `C1.md`).
ID 접두어는 docs/plan.md의 흐름 기호를 따른다.

## 상태

> **상태의 기준은 GitHub 이슈다**(2026-12-18 결정). 아래 표와 각 작업 문서의 `- 상태:` 줄은
> **역사 기록**이고, 지금 무엇이 열려 있는지는 이슈를 본다.
>
> 왜 바꿨나: 이 표는 사람이 손으로 갱신해 왔고 **2026-12-09(#151)에서 멈췄다.** 2026-12-18에
> 세어 보니 작업 문서 138개 중 표에는 70개만 있었고, **79개는 병합이 끝났는데도 "검토 대기"·"검토 중"**
> 으로 남아 있었다. 이슈는 PR이 `Closes #n`으로 **자동으로 닫으므로** 같은 일이 생기지 않는다.
>
> 작업 문서는 계속 쓴다 — **설계·결정·근거·완료 기준**이 여기 있고 코드와 함께 버전 관리된다.
> 이슈는 **상태·담당·순서만** 갖고 본문에 설계를 복사하지 않는다(docs/spec/README.md의 역할 분담과 같다).

### 지금 열려 있는 작업 (2026-12-21, `origin/develop` 기준으로 확인)

처음 적은 것은 2026-12-18이다. 그 뒤 S19·P1·P2·H27·내보내기(#240~#251)가 병합됐고, 새 PC 인계([handoff-2026-12-21](../handoff-2026-12-21.md))에서 H28·H29가 생겼다.

| ID | 제목 | 입력(명세·판) | 막고 있는 것 |
|---|---|---|---|
| [H28](H28.md) | 내보내기가 100건에서 조용히 멈춘다 — 커서 페이징 + `/download` 스트리밍 | SS-R17·SS-D16·SS-N8 (확정 v1) | 없음 — 진행 중 |
| [H29](H29.md) | 내보내기 사전 크기 어림·보관 기간 조회 | SS-D15·SS-D16 (확정 v1) | 없음 — 진행 중 |
| [H26](H26.md) | 첫 기동 부트스트랩 — 기본 리스너 + 씨앗 장비 식별 | ingest-config.md 확정 v1 | 없음 — 구현 커밋이 아직 없다 |
| [A7](A7.md) | 159개 모듈 매핑 초안 자동 생성 도구 | ADR-0011 승인(2026-12-06) §4·§5·§8 | 없음 — **바로 시작할 수 있다**(선행 A6 #112 병합) |
| [I2](I2.md) | OCSF 매핑 확대 전후 수집 성능 비교 | ADR-0011 승인 §7·미결정 2 | A7 뒤 매핑 확대 PR 한 묶음 |
| [I1](I1.md) | Q1~Q12 측정, 비교 리포트 | – | **어플라이언스 측정(사람)**. WSL·macOS 측정은 끝 |

그 밖에 작업 문서가 아직 없는 열린 일:

| 일 | 어디에 |
|---|---|
| 결정 D4(ClickHouse 테이블 상세) 설계 문서 | [architecture.md](../../architecture.md) §12. [ADR-0012](../../adr/0012-primary-log-store.md) 후속 1 |
| [ADR-0012](../../adr/0012-primary-log-store.md) §결정 4의 어플라이언스 확인 4건, ADR-0013 조건 C1~C4 | 각 ADR. **사람(어플라이언스)** |
| 결정 D5·D6·D8, 감사 보관 기간의 규제(ISMS-P) 확인 | [인계 메모](../handoff-2026-12-21.md) §3. **사람** |
| 콘솔 UX 1순위 11개 | [console-ux.md](../../spec/console-ux.md) §6. 받는 명세(SS·MO·AL·LO)가 **확정 v1**이 되어 구현 작업을 열 수 있다 |

### 옛 상태 표 (2026-12-09까지, 역사 기록)


| ID | 제목 | 흐름 | 상태 | 병합 |
|---|---|---|---|---|
| F1 | 문서·스키마 커밋 | 기반 | 완료 | – |
| F2 | 에이전트 작업 규칙 | 기반 | 완료 | – |
| F3 | 저장소 골격 | 기반 | 완료 | – |
| [F4](F4.md) | 공통 계약 v0 | 기반 | 완료 | #8 |
| [F5](F5.md) | 개발 인프라 (compose + paseo.json) | 기반 | 완료 | #6 |
| [F6](F6.md) | CI 기본 | 기반 | 완료 | #7 |
| F7 | Paseo 설정 | 기반 | 완료 | `paseo.json`은 F5에 포함 |
| [F8](F8.md) | 정적 분석과 비밀정보 스캔 (CI) | 기반 | 완료 | #17 |
| [A1](A1.md) | 스키마 레지스트리 v0 | A. schema | 완료 | #19 |
| [B1](B1.md) | loggen과 bench 골격 | B. tools | 완료 | #20 |
| [C1](C1.md) | Journal v0 | C. journal | 완료 | #25 |
| [H1](H1.md) | 검색 DSL과 검색·통계 API v0 | H. server-query | 완료 | #22 |
| [J1](J1.md) | PoC 콘솔 | J. poc-console | 완료 | #18 |
| [A2](A2.md) | `schema:model` 분리, 원천 example 정리 | A. schema | 완료 | #32 |
| [C2](C2.md) | proto 필드 번호 대조 테스트 (Java·Go) | C. journal | 완료 | #33 |
| [C3](C3.md) | Journal 소비자 런너와 `StoreWriter` 경계 (Go·Java) | C. journal | 완료 | #41 |
| [D1](D1.md) | ingest-go 스파이크 | D. ingest-go | 완료 | #57 |
| [E1](E1.md) | ingest-java 스파이크 | E. ingest-java | 완료 | #66 |
| [C6](C6.md) | 런너 배치 메모리(Java·Go), Windows `head` 교체 | C. journal | 완료 | #73 #74 #77 |
| [F9](F9.md) | ClickHouse DDL + store-clickhouse + `ClickHouseEngine` | F. store-ch | 완료 (collation·`dev.*`는 #71, 문자열 순서·집계는 F10) | #50 #56 #59 #71 #85 |
| [S2](S2.md) | spec: 저장소 프로세스의 내부 조회 API (원격 `QueryEngine`) | 기반(spec) | 완료 | #45 |
| [C4](C4.md) | Journal Java writer, `FieldCursor` 목록 접근자 | C. journal | 완료 | #52 |
| [A4](A4.md) | 생성물에 정규화 매핑 표와 `SourceLogID` (Go·Java) | A. schema | 완료 | #49 |
| [G1](G1.md) | store-lucene + 원격 `LuceneEngine` | G. store-lucene | 완료 | #54 #58 #70 #87 |
| [A5](A5.md) | 장비 고유 칸 이름이 공통·카테고리·헤더와 겹치는 문제 정리 (+ collation) | A. schema | 완료 | #60 |
| [H5](H5.md) | collation·`dev.*` 이름을 server(기준 엔진)·Lucene에 반영 | H. server-query | 완료 | #63 |
| [C5](C5.md) | Journal 후속: Go writer 잠금, Windows 빌드, README | C. journal | 완료 | #65 |
| [S3](S3.md) | spec 보완: event_time 대체, HTTP 수집 200, 원격 스트림 타입 재선언, 필드별 미지원 신고 | 기반(spec) | 완료 | #62 |
| [S4](S4.md) | spec 보완: 413, 끊긴 스트림 지표, 순서·집계 collation, ingest 리스너 API, 지표 프로세스 구분 | 기반(spec) | 완료 | #78 |
| [S4F](S4F.md) | S4 계약 구현 반영: H7·F10·G2·D2·E2 | 여러 흐름 | 완료 | #81 #83 #85 #86 #87 |
| [H4](H4.md) | server 프로세스 조립(bootstrap): 엔진 등록, HTTP 기동 | H. server-query | 완료 | #64 |
| [H6](H6.md) | 운영 API(`/api/v1/ops/*`): 파이프라인 스냅샷·리스너·loadgen | H. server-query | 완료 | #75 |
| [I1](I1.md) | Q1~Q12 측정, 비교 리포트 | I. bench | WSL 1차 측정 완료([wsl-2026-12-03](../../poc/wsl-2026-12-03.md)), 어플라이언스 측정 대기 | #91 |
| [S1](S1.md) | spec: 사전 조회 API, 검색 프리셋, HTTP 수집 본문 | 기반(spec) | 완료 | #36 |
| [H2](H2.md) | 필드 레지스트리를 스키마에 연결 (`logs/fields` 필터, `schema_version`) | H. server-query | 완료 | #43 |
| [A3](A3.md) | 검색 프리셋 콘텐츠, 표시용 사전, 필드 설명·`label_dictionary` | A. schema | 완료 | #40 |
| [H3](H3.md) | 사전 조회·검색 프리셋 API 구현 | H. server-query | 완료 | #69 |
| [B2](B2.md) | loggen·logsink를 HTTP 수집 계약(S1)에 맞추기 | B. tools | 완료 | #39 |
| [J2](J2.md) | 검색 화면 개편 (PoC 범위, [설계](../../ui/search.md) §5) | J. poc-console | 완료 | #82 |
| [J3](J3.md) | PoC 콘솔을 실제 server에 연결, 목 모니터링 데이터 갱신 | J. poc-console | 완료 | #96 |
| [J4](J4.md) | PoC 콘솔 화면 개선 (관제형 밀도·다크 기본, 배치·드릴다운·화면 간 컨텍스트) | J. poc-console | 검토 중 | #107 |
| [A6](A6.md) | OCSF 분류 필드, 나머지 카테고리, OCSF 사전 검사 ([ADR-0011](../../adr/0011-ocsf-conformance.md)) | A. schema | 검토 중 (F DDL·C 측정 테스트 갱신과 함께 병합) | – |
| [A7](A7.md) | 159개 모듈 매핑 초안 자동 생성 도구 + 검토 보고서 (선행 A6) | A. schema | 대기 | – |
| [I2](I2.md) | OCSF 매핑 확대 전후 수집 성능 비교 (선행 A6·A7 후속 매핑) | I. bench | 대기 | – |
| [J5](J5.md) | 로그 유형 등록 화면 (미등록 로그 → OCSF 매핑 제안·편집·미리보기·적용), API 초안 | J. poc-console | 검토 중 | #109 #111 |
| [J6](J6.md) | PoC 콘솔 셸 개편 (전역 바·2단계 좌측 메뉴·아이콘·도움말 아이콘으로 설명 줄이기) | J. poc-console | 검토 중 | – |
| [J8](J8.md) | PoC 콘솔 전체를 Discover 배치로 (페이지 틀·레이아웃 규칙, J4/J6 다크 테마 유지, 필드 목록·질의 막대·필터 알약·히스토그램·문서 표·플라이아웃, 검색 탭) | J. poc-console | 검토 중 | #115 |
| [D3](D3.md) | ingest 실행 중 매핑 컴파일러: 등록 매핑 → 정수 표, 배치 경계 교체 (ADR-0011 §9, 선행 A6·J5·ADR-0010) | D. ingest-go (E 후속) | 대기 | – |
| [A8](A8.md) | 장비 유형 한 단계로 정리(NGFW·IPS·DDOS·ATP·EPP·SYSTEM), TG·NGFW C·옛 IPS 삭제(코드 2·3·6 폐기), 장비 유형 일 단위 요약 DDL + 조회 API 명세 | A. schema (+spec) | 검토 중 | #116 #117 |
| [B3](B3.md) | loggen 단독 도구화: 웹 화면(원격·토큰·허용 대상), 단계 부하, 템플릿 편집·새 로그 유형, 시나리오(CLI 공용), 저장 건수 대조 | B. tools | 검토 중 (문서 #119·spec #118·구현) | #118 #119 |
| [A9](A9.md) | 제조사 표기 Clips로 변경, OCSF `action` 대응표·확장 이름(`secdev`) 확정, 사용자 정의 장비 유형 ID 규칙 확정 | A. schema (+spec) | 검토 중 | #123 #124 |
| [A10](A10.md) | 파서 정의에 표준 로그 형식 전부: syslog 봉투(RFC 3164·5424) + CSV(RFC 4180)·LEEF 1.0/2.0·CEF·key=value·JSON 본문, Go·Java 같은 결과(ADR-0011 미결정 10) | A. schema (+D·E 파서, spec) | 검토 중 | #122 #125 |
| [H8](H8.md) | `GET /api/v1/logs/device-types` 구현: 일 단위 요약·장비 유형 사전으로 로그가 있는 유형만, ClickHouse 롤업 선택 동률 규칙 | H. server-query | 검토 중 | – |
| [J10](J10.md) | PoC 콘솔 메뉴 구조 개편: 대메뉴 6개(Dashboard·Search·Analysis·Monitor·Report·System), 파이프라인 전 구간 = System › Ingestion › Status, 어플라이언스 상태 = Monitor › System, Monitor › Devices, System › Devices(장비 등록 목 화면), loadgen 패널 제거 → 리스너 테스트 로그·Log generator 바로가기, 옛 경로 리다이렉트 ([메뉴 설계](../../ui/navigation.md)) | J. poc-console | 완료 | #129 |
| [S5](S5.md) | spec: 수신 설정 API(장비·리스너·장비 유형·설정 스냅샷·격리분), ops 지표 보완, 테스트 로그 API, HTTP 수집 토큰 ([수신 설정 명세 v1](../../spec/ingest-config.md)) | 기반(spec) | 대기 | – |
| [H9](H9.md) | server: 장비 대장(PostgreSQL `device`), 수신 설정 저장·리비전·변경 알림·스냅샷 제공, 미등록·후보 합산, 격리분 중계 (선행 S5) | H. server | 대기 | – |
| [D4](D4.md) | ingest-go: 설정 스냅샷 가져가기·기동 복원, 장비 식별(호스트 이름·IP·토큰), 실행 중 반영(D3 연결), 미등록 저장, 처음 보는 로그 원본 7일 격리·재처리 (선행 S5, H9와 병렬) | D. ingest-go | 대기 | – |
| [F10](F10.md) | 원문 테이블 `log_raw`: 카테고리 없는 레코드(미등록 장비·로그 유형 없는 장비, `module_id` 0) 저장, 검색·건수·히스토그램·장비 유형 일 요약에 포함 (결정: lead 2026-12-07) | F. store-ch (+H) | 검토 대기 (D4 #136보다 먼저 병합) | – |
| [B4](B4.md) | 수신 설정 실제 연결 확인(H9 server ↔ D4 ingest, 반영 지연 재측정) + loggen HTTP 장비 토큰·bench 씨앗 장비 | B. tools (+H·D 확인) | 검토 대기 | – |
| [B5](B5.md) | loggen 카운터·상태 로그 생성(DDoS·NGFW·IPS 12모듈, 칸 일관성, 공격 구간 동조). CLI `loggen counters` — 웹·시나리오 연동은 후속 | B. tools | 완료 | #149 |
| [C7](C7.md) | 새 Journal + 기존 저장소에서 새 로그가 조용히 빠지는 문제: 멱등 키에 Journal 세대 ID (결정: lead 2026-12-07) | C. journal (+F·G·D) | C7a 병합, C7b 검토 대기 | #141 #145 |
| [J11](J11.md) | web: System › Devices·Listeners·Log types(격리분)·Status·Monitor › Devices를 실제 API에 연결 (선행 J10 충족(#129 병합)·S5, 실제 연결은 H9·D4 뒤) | J. poc-console | 대기 | – |
| [H10](H10.md) | server: loadgen API를 제품 빌드에서 빼기(개발 빌드 전용) | H. server | 대기 | – |
| [H11](H11.md) | server: 로그 유형 등록 API(초안·버전·미리보기·제안·적용)와 매핑 문서 → D3 묶음 변환, 스냅샷 `log_types[]`, 적용 뒤 격리분 재처리 전달 (H9 남은 문제 1, 선행 H9) | H. server | 검토 대기 | – |
| [H12](H12.md) | 로그 등록 흐름 끝까지 확인(실제 server + ingest-go): 후보 → 로그 유형 적용 → 장비 지정 → 저장 → 재처리, 사용자 모듈 저장 고침 (H11 남은 문제 4·5, 선행 H11·B4) | H. server (+D) | 검토 대기 | – |
| [H13](H13.md) | 로그 등록 후속: 재처리 뒤 `log_raw` 지우기, 사용자 장비 필드 검색, 실시간 원본 SSE, 후보 형식·서명·송신지·격리 줄 리스너 (spec #144) | H. server (+D) | 검토 대기 | – |
| [J9](J9.md) | 검색 화면 장비 유형 필터: 기간 안에 로그가 있는 유형만 건수와 함께(H8 `GET /api/v1/logs/device-types`), 폐기 코드·미분류 표시, 실패 시 사전으로 | J. poc-console | 완료 | #131 |
| [J12](J12.md) | 콘솔 색감 교체(참고 화면의 색만: 메인 파랑 #4673d2, 바탕·면 회색, 링크·구분선, 차트 계열 dataviz 검증), 'T' 표지(BrandMark)·파비콘 | J. poc-console | 완료 | #133 |
| [J13](J13.md) | 콘솔 UI 다듬기: 검색 실행 단추가 취소로 바뀌던 버그, 반쪽 외톨이 패널, 표·타일 대문자 변환 제거, 단계 칸 줄바꿈, 타일 도움말 자리, 알림 배지 대비, 제목 "Clips PoC 콘솔" | J. poc-console | 검토 중 | #135 |
| [S7](S7.md) | spec: IR 지표 `min`·`max`·`avg`, 카운터 펼치기(`expand`) 매핑 규칙과 Journal 한 줄 → 여러 레코드 계약, `metrics` 카테고리 필드 ([보안 콘텐츠 명세 v1](../../spec/security-content.md) G1·G3, SC-D2, SC-Q10 lead 잠정) | 기반(spec) (+schema/model) | 검토 대기 | – |
| [S19](S19.md) | spec: 검색·통계 API 권한 표기(ADR-0003), `site_id` 검증 명확화, 작업·감사 계약 초안(ADR-0007·0006) | 기반(spec) | 완료 | #240 |
| [P1](P1.md) | `platform-job` — 작업 실행 프레임워크(ADR-0007) + 내보내기 첫 적용. **platform 계층의 첫 모듈** | platform (단계 2) | 완료 | #247 |
| [P2](P2.md) | `platform-audit` — 감사로그 모델과 트랜잭션 아웃박스(ADR-0006) | platform (단계 2) | 완료 | #249 |
| [H27](H27.md) | `site_id` 검증 — 온프레미스에서 `0`만 허용 (계약이 없는 검증을 약속하고 있었다) | H. server-query | 완료 | #246 |
| [H28](H28.md) | 내보내기가 100건에서 조용히 멈춘다 — 커서로 끝까지 읽기 + `/download` 스트리밍 (2026-12-21 라이브 확인 중 발견) | H. server-query | 미착수 | – |
| [H29](H29.md) | 내보내기 사전 크기 어림(`422 too-large`)과 보관 기간 조회(범위 자르기) | H. server-query | 미착수 | – |

기반(F1~F8), 단계 1의 1차(A·B·C·H·J), 저장·수신 경로(D1·E1·F9·G1·H4~H6·C6·J2)와 S4 후속(H7·F10·G2·D2·E2), J3(#96)이 `origin/develop`에 들어갔다. I1은 WSL 1차 측정을 마쳤고([wsl-2026-12-03](../../poc/wsl-2026-12-03.md)) 어플라이언스 측정이 남았다.

## 지금 검증된 것과 아직 아닌 것

| 경로 | 상태 |
|---|---|
| 로그 생성(B) → 정규화(A) → Journal 쓰기·읽기(C) | **실측까지 끝남** |
| 수신(D1 Go·E1 Java) → Journal → 저장(F9 ClickHouse·G1 Lucene) → 조회(H, server 조립 H4) | **구현·왕복 테스트 완료.** 성능 비교는 아직 |
| 운영 API·리스너 관리(H6·D2·E2), 화면(J2 검색 개편) | 구현됨 |
| 문자열 collation | InMemory·Lucene(H7·G2), ClickHouse(F10) 반영 |
| **저장소 선택(D3)·ingest 언어(D1) 근거** | **WSL 1차(경향용) 있음** ([wsl-2026-12-03](../../poc/wsl-2026-12-03.md) 8절). 판정용 어플라이언스 측정 대기 |

PoC의 핵심 질문인 **D3(저장소 선택)과 D1(ingest 언어)은 I1로 측정해야 답이 나온다.**

## 이어서 할 일

### 0. 다음 할 일

1. I1 리포트 확인 필요 처리 ([wsl-2026-12-03](../../poc/wsl-2026-12-03.md) 8절): ① ClickHouse Q6(10만 행 내보내기) 메모리 상한(422) 실패 — F ② ClickHouse 적재 2,263건 모자람인데 "다 들어갔나: 예" 표시 — D/F·I ③ ClickHouse "저장 프로세스" RSS·CPU가 다른 프로세스를 잰 것으로 보임 — I(bench watch 대상)
2. I1 어플라이언스 측정(사람, 판정용) → ADR: 저장소(D3)·ingest 언어(D1)
3. 사람 확인 #2(example의 실제 IP·도메인 정리)

### 1. 사람 확인이 필요한 것

| # | 내용 | 왜 급한가 |
|---|---|---|
| 1 | ~~`dpxIps`·`tgIps`의 `severity` 코드표~~ **확인됨(2026-12-02): 둘 다 숫자, 1=very_high … 5=very_low. A1 가정(`sev_desc5`)과 같다.** 사전 주석 정리는 A2에 넣었다. 원래 내용: — A1이 `security_ips`와 같다(1=최고)고 **가정**해 매핑했다. 원천에 코드표가 없다 | **틀리면 위험도가 뒤집힌다.** 심각한 공격이 낮은 등급으로 보인다. 장비 문서로 확인해야 한다 |
| 2 | **[미해결]** `schema/log-schema.json`의 `example`에 **실제 공인 IP와 도메인**이 섞여 있다 (B1 보고) | 실제 고객 환경 정보일 수 있다 (AGENTS.md §8). loggen이 생성 시점에 걷어내고 있지만 원천을 고치는 쪽이 맞다 |
| 3 | ~~`device_type` 코드 사전, `Aips_Event`의 숫자 `module_id`~~ | **A1이 이미 정했다**(`schema/dictionaries/device-type.json` 9개, `Aips_Event` = 1000004). 남은 일은 연결뿐이다: H1 `logs/fields` 필터(H2), loggen 제어 API(B 후속) |
| 5 | **[결정됨 2026-12-02: 원격 조회 (a)] → S2·G1.** G1: server가 Lucene을 어떻게 조회하나. `query-engine.md`는 두 엔진이 Java 프로세스 안에 있다고만 적었다. store-lucene은 별도 프로세스라 (a) store-lucene이 IR을 받는 내부 조회 API를 열고 server에 원격 어댑터를 두거나 (b) server가 같은 장비의 Lucene 색인을 읽기 전용으로 직접 연다. (a)는 spec 추가가 필요하다 | G1 작업 문서를 쓸 수 없다 |
| 6 | **[결정됨 2026-12-02: (a) Java writer 추가] → C4.** E1: Java에 Journal writer가 없다. C1은 Go writer + Java reader다. ingest 언어 비교(D1)를 "수신 → Journal"까지 같은 조건으로 하려면 (a) `journal/java`에 writer를 더하거나(C4), (b) 비교 범위를 "수신 → 파싱 → 정규화 → 배치"로 줄인다 | E1의 Journal·저장 부분. 수신·파싱은 먼저 진행 가능 |
| 4 | ~~HTTP 수집 API 본문 계약~~ **S1(#36)에서 정했다**: `POST /api/v1/ingest/raw`. loggen 맞추기는 B2. 원래 내용: HTTP 수집 API 본문 계약이 `spec/openapi`에 없다. loggen이 `{"raw":...}` NDJSON을 임시로 쓴다 | D·E가 수신을 구현할 때 필요하다 |

### 2. 작업 순서

```
C3(런너) ─┐
A2 ─┬─▶ D1(ingest-go) ─┐
    ├─▶ E1(ingest-java)─┤
    └─▶ F9(store-ch) ───┼─▶ I1(측정·비교) ─▶ ADR: 저장소 · ingest 언어
        G1(store-lucene)─┘
```

**A2가 먼저다.** 생성된 Java가 `schema:generator` 안에 있어서 F·H가 의존하면 생성기 의존성(Jackson)까지 끌고 온다. `schema:model` 모듈로 분리해야 한다(`settings.gradle.kts` 변경 + 생성기 출력 경로 변경). 원천 example 정리(1절 2번)도 A2에 넣었다.

- **proto 필드 번호 대조 테스트는 C2로 분리했다.** 대상 코드가 `journal/`(C 담당)에 있기 때문이다. A2와 디렉터리가 겹치지 않아 **동시에 돌릴 수 있다.**
- 1절 1번(severity 코드표)은 확인되어 A2에 반영 중이다.
- **C3(소비자 런너)가 D·E·F·G 저장 경로의 선행이다.** `store-writer.md`가 런너를 C의 일로 정했는데 C1에 없었다. 저장소마다 런너를 따로 만들면 offset·재시도 규칙이 달라져 비교가 공정하지 않다.
- 공유 인프라(ClickHouse·PostgreSQL)는 lead가 `docker compose`로 띄워 둔다. `paseo.json`의 `infra` 스크립트는 bash라 Windows에서 돌지 않는다(남은 문제).
- **D1 중 결정(2026-12-02)**: ① HTTP 수집 200은 요청의 줄이 `Commit()`까지 성공한 범위만 accepted(그 밖은 `unprocessed_from_line`/503). ② event_time을 알 수 없으면 ingest가 recv_time으로 채우고 기존 플래그로 구분(새 플래그 없음). E1도 같은 규칙. 문구는 S3.
- **CI 남은 일(C5)**: 교차 언어 writer 잠금 테스트는 CI Java 잡에 Go가 없어 건너뛴다. `.github/` 작업으로 Go를 더해야 돈다.
- **I1 데이터셋 주의(D1)**: ClickHouse 보관 TTL(원본 90/180일)이 넣자마자 오래된 행을 지운다. 골든 샘플의 옛 날짜(2019~2025)를 그대로 쓰지 말고 보관 기간 안 날짜로 만든다.
- F9는 **DDL PR을 먼저** 올린다. D1·E1의 ClickHouse 저장 부분이 그것을 기다린다.
- `.gitattributes`로 줄바꿈을 LF로 고정했다(#34). Windows에서 생성물 최신성 테스트가 CRLF로 깨지던 문제.
- store-lucene 소비자 스레드 정지를 운영 지표·헬스에 드러내기: spec(`ops-metrics.yaml`) 변경이 필요하다. **측정 뒤로 미룸(사람 결정 2026-12-03).**
- 서버가 ClickHouse 엔진의 `store_took_ms`를 null로 낸다: H 확인 필요.
- `go.work`에 `./schema/gen/go`는 이미 들어가 있다(A1 남은 문제 1 해결됨).

### 2.0 수신 설정 (명세 확정 v1, 2026-12-06)

[docs/spec/ingest-config.md](../../spec/ingest-config.md) §8. 계약을 먼저 정하고 server·ingest를 나란히, 화면은 마지막.

```
S5(spec) ──┬─▶ H9(server) ──┐
           └─▶ D4(ingest) ──┴─▶ J11(web; J10은 #129로 병합됨)
H10(loadgen 제품 빌드 제외) — 선행 없음
```

### 2.1 화면 (2026-12-01 결정)

- 검색 화면은 [docs/ui/search.md](../../ui/search.md)의 설계로 진행한다. Elastic Discover 배치를 clips의 3계층 스키마에 맞게 바꾼 것이다.
- 모니터링·분석은 **내용만 합의했고 화면 배치는 추후 결정한다** ([docs/ui/monitoring-analysis.md](../../ui/monitoring-analysis.md)). 모니터링은 "한 화면에서 구성 관계와 상세를 함께 보고, 장애가 나면 그 자리에서 분석"이 요구사항이다.
- 검색 화면 개편(J2)의 선행: S1(spec: 사전 API·검색 프리셋), H2(필드 필터 연결). PoC에 넣을 범위는 설계 문서 §5

### 3. D·E·F·G·I 작업 문서를 쓸 때 빠뜨리지 말 것

- **D·E(ingest), F·G(store)는 `GET /internal/metrics`로 지표를 노출한다.** 형식은 `spec/openapi/ops-metrics.yaml`. 없으면 콘솔(J)의 모니터링 화면이 빈 화면이다
- **F·G는 `QueryEngine` 구현을 이름(`clickhouse`, `lucene`)으로 등록한다.** H가 요청의 `engine`으로 고르고 `took_ms`·`scanned_rows`를 채운다
- I(bench)와 J(콘솔)는 **같은 API**를 쓴다. 측정 경로를 두 벌 만들지 않는다
- **C1이 D·E·G에 남긴 주의사항**은 `docs/plan/tasks/C1.md`의 결과 절에 있다 (`Append` 성공 ≠ 저장됨, `Close` 오류 확인 필수, `Record()` 포인터는 다음 `Next`에서 덮어쓰임, `ErrNoSpace`를 재시도로 감싸면 메모리가 터진다 등)
- **H1이 F·G에 남긴 주의사항**은 `docs/plan/tasks/H1.md`의 결과 절에 있다 (`ExecutionContext`의 테넌트 필터를 실제로 걸어야 한다, 스캔 상한 초과는 거절, 모르는 측정값은 `empty`)

### 4. 측정 환경

**결정(2026-12-02, 사람):** 1차 측정은 lead PC의 **Hyper-V VM 4c/16G + SATA HDD 단일 디스크**(S 프로파일 VM으로 인정), 판정용은 **어플라이언스**에서 사람이 같은 측정 패키지로 돌린다. **변경(2026-12-03, 사람):** Hyper-V VM이 없어 1차 측정은 **WSL(Ubuntu-24.04, 12c/31G, 기본 디스크)**에서 하루치(`D3_SPANS="1"`)만 재고 최종 결과로 쓴다. 절대값은 경향용, 판정용은 어플라이언스. 자세한 것은 [I1](I1.md).


현재 측정값은 전부 **macOS / Apple M5 / APFS SSD** 기준이다. 운영 대상은 **SATA HDD RAID 5 어플라이언스**다.

- C1의 처리량(디스크 682k건/s)과 MB/s는 **다시 재야 한다.** 압축률 4.99배와 건/s는 저장 장치와 무관하다
- macOS에 `/dev/shm`이 없어 tmpfs가 아니라 RAM 디스크로 쟀다. **리눅스에서 다시 잰다**
- **D1·D3 판정용 숫자는 어플라이언스 또는 S 프로파일 VM(4c/16G)에서만 뽑는다** (docs/architecture.md §13.3)

## 담당 디렉터리가 겹치는 지점

| 지점 | 흐름 | 처리 |
|---|---|---|
| `tools/go.mod` | B(loggen·logsink·bench), C(journal-cli) | 서로 다른 하위 디렉터리만 만든다. `origin/develop`에 자주 rebase |
| `settings.gradle.kts` | F6(architecture-test), H(등록된 모듈 사용) | F6만 모듈을 추가한다 |
| `schema/ddl` | A(스키마), F(ClickHouse DDL) | F가 추가한다. A는 만들지 않는다 |
| `spec/` | 전부 | **F4만** 수정한다. 다른 흐름은 변경이 필요하면 멈추고 별도 PR을 제안한다 |
| `web/` | J만 | 단계 2의 web 흐름이 이어받는다 |

## 템플릿

```markdown
# <ID>: <제목>

- 흐름: <A~I 또는 기반>
- 브랜치: feat/<흐름>-<작업>
- 상태: 대기 | 진행 중 | 검토 중 | 완료
- 선행: <ID 목록>

## 목표
무엇을 왜 하는가.

## 담당 디렉터리
이 목록 밖은 수정하지 않는다.
- `...`

## 입력
- 참조 문서: ADR-NNNN, docs/architecture.md §x.y
- 참조 계약: spec/...

## 산출물
- ...

## 완료 기준
실행해서 통과해야 하는 명령과 확인 항목.
- [ ] `./gradlew :<module>:test`
- [ ] ...

## 범위 밖
- ...

## 결과 (작업자가 작성)
- 측정치, 남은 문제, 결정 필요 사항
```
