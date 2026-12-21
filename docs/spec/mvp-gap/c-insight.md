# MVP 점검 C — 통계·대시보드·분석·보고서·권한 (mvp-gap/c-insight)

| 항목 | 값 |
|---|---|
| 기준 | [mvp-goals.md](../mvp-goals.md) 확정 v1 (2026-12-21) |
| 범위 | §1 원칙 P1~P5(대표 화면으로), §3.3 대시보드(MG-DB), §3.5 통계(MG-SS), §3.6 분석 AN-G1·AN-K1·AN-K3·AN-G3, §3.9 보고서(MG-RP), §3.10 사용자·권한·감사(MG-AU) |
| 기준 코드 | `origin/develop` `13ec7c3` (2026-12-21) |
| 방법 | 코드·콘텐츠·명세를 읽고 판정했다. 화면은 띄우지 않았고 **새 부하 측정은 하지 않았다.** 성능은 [docs/poc/engine-comparison-final.md](../../poc/engine-comparison-final.md)(I4, 2026-12-11)의 숫자를 쓴다 |
| 판정 | **됨**(기준 충족) / **부족**(일부만) / **없음** / **확인 필요**(수치 없음·조건이 다름). 크기 S(며칠) / M(1~2주) / L(그 이상, 새 구성요소) — 크기는 **추정** |

> **쉬운 요약.**
> - **대시보드·분석 화면은 꽤 와 있다.** 장비를 등록하면 통합 + 방화벽·IPS·DDoS 대시보드가 설정 없이 채워지고, 평소 대비 강조·옆 패널·근거 로그로 가는 길도 있다. DDoS 분석은 깊다.
> - **보고서는 "화면으로 보기와 브라우저 인쇄"까지만** 있다. 정해진 시각에 메일로 오는 예약, PDF·Excel 파일, 생성 이력이 없다.
> - **로그인·역할·감사 화면이 통째로 없다.** 지금은 누구나 모든 것을 본다. 감사 기록은 일부 동작만 파일 로그나 대기열에 남고, 화면에서 찾을 수 없다.
> - **통계 화면은 필드 이름과 조건 문법을 알아야 쓴다.** 기간 비교(지난주 대비)도 통계 화면에는 없다.
> - **새 장비 유형 추가**는 화면(대시보드·분석)은 `schema/` 콘텐츠만으로 되지만, **기본 알람은 담을 형식 자체가 없고**, 새 카테고리·공격 단위 원천·개체 종류는 서버 코드 상수에 묶여 있으며, 콘텐츠는 실행 중이 아니라 **빌드 때** 들어간다.
> - **속도 숫자는 아직 판정할 수 없다.** 지금 측정은 개발 PC(WSL)·하루 약 100만 건이고, MVP 기준은 4코어/16 GiB·하루 17억 건(2만 eps)이다. 경향으로는 통계는 여유가 있고, 대시보드는 캐시가 빈 첫 화면이 3초를 넘었다.

| 판정 | 개수 | 번호 |
|---|---|---|
| 됨 | **4** | DB-G1, DB-K3, SS-K2, AN-G3 |
| 부족 | **15** | P1, P3, P4, P5, DB-K2, DB-K4, SS-G1, SS-G2, AN-G1, AN-K1, AN-K3, RP-G1, RP-G3, RP-G5, AU-G3 |
| 없음 | **9** | DB-G2, SS-G3, RP-G2, RP-K1, RP-G6, AU-G1, AU-G2, AU-K1, AU-G4 |
| 확인 필요 | **3** | P2, DB-K1, SS-K1 |
| 합 | 31 | MVP ● 24개 + ○ 7개. "–"(단계 3 이후: DB-G3, RP-G4, AU-G5)는 판정하지 않았다 |

**가장 큰 차이 3개**

1. **사용자·권한·감사(AU) 전체** — 인증이 없다(`RequestIdentity.development()`). 역할·원본 조회 권한·감사 검색 화면이 없고 감사 본체 저장소도 연결되지 않았다. 제품 출시의 최소 조건(§4 "함께")이다. **L**
2. **보고서 예약·파일(RP-G2·G3·K1·G5)** — 예약 작업·메일 발송(SMTP)·PDF/Excel 생성·생성 이력이 없다. 주 사용자의 정기 업무(MG-D1)다. **L**
3. **AN-K3 — 새 장비 유형을 콘텐츠만으로** — 기본 알람 콘텐츠 형식이 없고(알람 엔진 자체가 단계 2로 잡혀 있다), 콘텐츠 팩이 빌드 산출물이며, 카테고리 단위 특수 원천(`attacks`)·개체 종류 기본값이 Java 상수다. **M**

---

## 1. 제품 전체 원칙 P1~P5 (대표 화면으로)

대표 화면: Dashboard › Overview(`#/dashboard`), Monitor › 보안 관제(`#/monitor/security`), Analysis › Statistics(`#/analysis/stats`), Report › Reports(`#/report`), System › Devices(`#/system/devices`).

| 번호 | 기준 요약 | 판정 | 근거 | 차이와 할 일 | 크기 |
|---|---|---|---|---|---|
| P1 | 장비를 등록하면 대시보드·모니터링·기본 알람·기본 보고서가 추가 설정 없이 채워진다 | 부족 | 대시보드·관제·보고서는 콘텐츠 팩(`schema/content/boards/dashboard.overview.json`·`monitor.security.json`·`report.*.json`)이 그리고, 등록된 장비 유형만 보기·탭을 켠다(`web/apps/poc-console/src/content/views.ts:47`, server `ContentBoards.java:217` `enabled`). **기본 알람은 없다** — 전역 벨은 파이프라인 이상 신호만 보인다(`web/apps/poc-console/src/monitor/useAlerts.ts:2`). 보고서는 화면만 있고 자동 발송이 없다(RP-G2) | 기본 알람(AL-G1, 다른 점검 범위)과 보고서 예약(RP-G2)이 붙어야 P1이 닫힌다. 이 문서에서는 연결만 확인한다 | M |
| P2 | 핵심 시나리오마다 클릭·화면 수 상한 | 확인 필요 | 구조는 짧게 짜여 있다: 값 누르기 = 제자리 거르기, 오른쪽 누르기 = 메뉴, 옆 패널(`content/BoardPage.tsx:486`, `ValueMenu.tsx`, `EntityDrawer.tsx`). 그러나 **클릭 수를 잰 기록이 없다** | 대시보드 값 → 옆 패널 → 근거 로그, 통계 → 검색, 보고서 열기 → 인쇄를 실제 화면에서 세어 §3 각 기준(CORE-K1 5번 등)과 비교한다 | S |
| P3 | 빈 화면·오류·0건에 "왜 + 할 수 있는 일" | 부족 | 위젯을 실행할 수 없을 때는 이유를 적는다(`content/WidgetView.tsx:378` `availability.reasons`). 보조 질의 실패는 질의·상태·요청 ID를 보인다(`content/CardFailure.tsx`). Monitor › Devices 빈 상태는 "System › Devices에서 등록"을 안내한다(`pages/MonitorDevicesPage.tsx:138`). **그러나 0건 결과는 "이 기간에 해당 행이 없다"뿐**(`WidgetView.tsx:818`)이고, 장비 미등록·수신 끊김·기간 문제를 가르지 않는다. 통계 빈 결과도 "조건에 맞는 로그가 없다"뿐(`pages/StatsPage.tsx:582`) | 0건일 때 원인 후보(해당 유형 장비 없음 / 그 기간 수신 0 / 조건 때문)를 server가 함께 돌려주거나 화면이 장비 상태로 판단해 적는다 | S |
| P4 | 모든 숫자에 기간·조건·근사 여부, 누르면 근거 로그 | 부족 | 화면 기간·"기준 시각"(`BoardPage.tsx:706` `AsOf`), 근사 표시(`WidgetView.tsx:339` "근사"), 범위 칩(`cb-scope`)이 보인다. 통계·위젯 값에서 검색으로 간다(`StatsPage.tsx:570`, `content/drilldown.ts`). **롤업 여부와 걸린 시간은 ⓘ 도움말 안에만 있고**(`WidgetView.tsx:309-316`) 롤업의 **최대 지연은 어디에도 없다**(MG-PA-5) | 롤업·원본 표시를 카드 머리에 꺼내고, 롤업 최대 지연을 응답 메타에 더한다(PA-5와 함께) | S |
| P5 | 검색·통계·알람 룰을 문법 없이 화면 조작으로 | 부족 | 통계는 **기준 필드를 글자로 입력**하고(`StatsPage.tsx:416-433`) 조건은 **DSL 입력칸**뿐이다(`StatsPage.tsx:256-262`). 알람 룰 화면은 없다. (검색은 필드 패널·값 누르기·칩이 있다 — 다른 점검 범위) | SS-G1 통계 빌더(SS-R8)와 알람 룰 화면(AL-G2)이 붙어야 한다 | M |

## 2. 대시보드 — MG-DB

| 번호 | 기준 요약 | 판정 | 근거 | 차이와 할 일 | 크기 |
|---|---|---|---|---|---|
| DB-G1 ● | 통합 + 장비 유형별 대시보드가 설정 없이 채워진다 | 됨 | `#/dashboard` = `schema/content/boards/dashboard.overview.json` 보기 4개(`all` 통합, `firewall`·`ips`·`ddos` 유형별, 줄 24·171·316·431), 위젯 `dashboard.*` 15개 + 유형별 `fw.*`·`ips.*`·`ddos.*`. 등록 안 된 유형은 "＋ 다른 장비 유형"으로 숨긴다(`content/views.ts:6`). 60초 갱신(`refresh_s: 60`) | 그 밖 유형(ATP·SYSTEM 등)은 통합 보기에만 섞인다 — AN-G1의 "공통 분석"과 같은 수준이라 기준 안으로 본다 | – |
| DB-K1 ● | 3초 이내 모든 위젯, 60초 자동 갱신 | 확인 필요 | 갱신 60초는 됨(`dashboard.overview.json` `refresh_s`, `BoardPage.tsx:681`). 시간: I4 §6.1(WSL i7-8700K 12스레드·31 GiB, ClickHouse 메모리 상한 4 GiB, 배경 수신 1,000 eps, 위젯 동시 8) — 대시보드·전체 **1d 데이터 cold 0.82 / warm 0.82초**, **30d 데이터(3,000만 건) cold 6.32 / warm 1.76초**, 방화벽 4.60 / 0.91, IPS 6.78 / 1.21, DDoS 0.23 / 0.17초. 캐시가 빈 첫 화면은 3초를 넘는다 | 조건이 다르다: 기준은 **4코어/16 GiB, 2만 eps 지속 중, 하루 약 17억 건.** 측정은 하루 약 100만 건(약 1,700분의 1)이라 메모리 캐시에 다 들어간다(I4 §7). **재야 할 것:** S 프로파일에서 2만 eps를 걸고 7일·30일치 데이터 위에서 4보기 각각 cold·warm p95(위젯 마지막까지), 롤업 사용 여부 함께. 지금 경향이면 **cold 첫 화면이 기준을 못 맞출 가능성이 크다(추정)** | S(측정) |
| DB-K2 ● | 위젯 값을 누르면 **그 자리에서 상세(옆 패널)**, 거기서 검색으로 | 부족 | 옆 패널은 있다: 개체 값(IP·공격명·장비·존·공격)의 옆 패널 `content/EntityDrawer.tsx`(스택 `MAX_DRAWER_STACK`), 거기서 검색 링크(`EntityDrawer.tsx:129-136` `searchHref`). 하지만 **값을 누르는 기본 동작은 "제자리 거르기"**(SC2-D19, `WidgetView.tsx:308` 도움말 "값을 누르면 이 화면을 그 값으로 거른다")이고 옆 패널은 메뉴·아이콘(ⓘ)으로 연다 | MG 기준(누르면 옆 패널)과 SC2-D19(누르면 거르기)가 어긋난다 → **사용자 결정 필요**. 어느 쪽이든 구현 변경은 작다 | S |
| DB-K3 ● | 평소와 다른 값(급증·처음 본 것) 강조 | 됨 | 기준선 띠(같은 요일·시각 지난 W주 가운데값·MAD, `content/compute/baseline.ts`), 지난주 같은 시각 대비 배지(`WidgetView.tsx:472`), 새 행 강조 `highlight_new`(`WidgetView.tsx:772`), 처음 본 것 위젯(`fw.new_apps`·`fw.new_zone_flows`·`ips.new_signatures`·`security.new_threat_sources`) | NW1·NW2는 **임시 모양**(화면 기간 안의 처음 — 30일 되돌아보기는 후속, security-content-v2.md §4.12 상태) | S |
| DB-K4 ● | 데이터가 없는 위젯이 "왜 없는지" | 부족 | 실행 불가 위젯은 이유를 보인다(`WidgetView.tsx:378`). 0건은 "이 기간에 해당 행이 없다"뿐(`WidgetView.tsx:818`). 장비 미등록 유형은 보기를 숨긴다(`views.ts:47`) | P3과 같다: 0건의 원인(유형 장비 없음·수신 끊김·조건)을 가른다 | S |
| DB-G2 ○ | 위젯 추가·배치·저장, 검색·통계를 위젯으로 고정 | 없음 | 배치는 콘텐츠 파일(`layout.items`)로만 정한다. 화면에 편집·저장 기능이 없고, 사용자 대시보드를 둘 저장소(API)도 없다(`spec/openapi/content.yaml`은 읽기 경로만: `/api/v1/content/boards`·`/entities`) | 사용자 보드 저장 API(PostgreSQL) + 편집 화면 + 위젯 콘텐츠 형식 재사용(SS-R8 "위젯 콘텐츠로 저장") | L |

## 3. 통계 — MG-SS

화면: Analysis › Statistics `#/analysis/stats` = `web/apps/poc-console/src/pages/StatsPage.tsx`.

| 번호 | 기준 요약 | 판정 | 근거 | 차이와 할 일 | 크기 |
|---|---|---|---|---|---|
| SS-G1 ● | Top-N·시간 추이·두 기준 교차표를 **필드 고르기만으로** | 부족 | 집계 종류 고르개: 건수·고유 수·Top N·시계열·다차원 교차(`StatsPage.tsx:66-70`). 결과는 선·막대·표로 그린다. 그러나 **기준 필드·차원을 글자로 친다**(`StatsPage.tsx:416-433` `<input>`), 조건은 DSL 입력칸(`:256-262`), 차트 추천·히트맵 없음. search-stats SS-R8(네 칸 빌더, 필드 고르개는 검색 필드 패널 재사용)이 아직 구현되지 않았다 | 필드 고르개(`/api/v1/logs/fields` 재사용) + 조건 칩(검색과 같은 것) + 차트 추천. DSL은 "고급"으로 접는다 | M |
| SS-K1 ● | 24시간 Top-N·추이 p95 3초, 30일 p95 10초 | 확인 필요 | I4 §4(WSL, ClickHouse H24 뒤, p50/p95 ms): Q7 Top 10 출발지 1d **129 / 140**, Q8.5m 5분 시계열 **155 / 170**, 30d 데이터에서 Q7 **184 / 232**, Q8.1d 30일 일별 시계열 **676 / 732**, Q9 국가×공격×장비 7일 **616 / 656**; 질의 목록 30d "긴 기간(30일 Top N)" ClickHouse **912 ms**(H24 뒤, 변형 가운데 값 — p95 아님, I4 §5 30d 표) | 경향은 기준보다 3~10배 여유. 하지만 데이터가 기준의 약 1,700분의 1이고 메모리에 다 든다. **재야 할 것:** S 프로파일·2만 eps 지속 중, 24h(약 17억 건)·30일 Top-N·시계열 p95, cold 포함. 원본 질의로 맞으면 롤업이 필요 없다(MG-PA-1) | S(측정) |
| SS-G2 ● | 기간 비교(지난주 같은 시간 대비), 증감 강조 | 부족 | **통계 화면에는 없다** — 화면의 "비교"는 엔진 비교(ClickHouse vs Lucene, `StatsPage.tsx:190-226`, `components/CompareResult.tsx`)다. 콘텐츠 위젯에는 이전 기간·지난주 비교가 있다(`content/model.ts` `previousRange`, `WidgetView.tsx:472`) | 통계 결과에 "이전 기간 / 지난주 같은 시간" 고르개 + 증감 칸·색(`delta_polarity` 재사용, SS-R11). 엔진 비교 단추는 개발용으로 숨긴다 | M |
| SS-K2 ● | 통계 값을 누르면 그 값의 로그 검색으로 | 됨 | 결과 표의 행 링크 "근거 로그" — 차원 값을 조건 칩으로, 같은 기간·DSL로 검색을 연다(`StatsPage.tsx:566-578`) | 시계열 차트의 점·막대를 눌러 그 구간 검색으로 가는 것은 없다(추정 — 표에서만 링크). 작게 더한다 | S |
| SS-G3 ○ | 만든 통계를 저장·대시보드에 고정 | 없음 | 저장·고정 기능 없음. 저장 형식은 "위젯 콘텐츠 형식"으로 정해져 있다(search-stats.md §4.3) | DB-G2의 사용자 보드 저장소와 같이 간다 | M |

## 4. 분석 — MG-AN (AN-G1·K1·K3·G3)

| 번호 | 기준 요약 | 판정 | 근거 | 차이와 할 일 | 크기 |
|---|---|---|---|---|---|
| AN-G1 ● | 방화벽(정책·트래픽·VPN)·IPS(공격)·DDoS(공격 진행·수명) 3종을 깊게, 그 밖은 공통 분석 | 부족 | **DDoS는 깊다**: Analysis › DDoS 공격 이력(`analysis.ddos_history`), 공격 상세(`analysis.attack_detail` — 단계 로그·전중후 비교 `compute/phase.ts`), 공격 옆 패널(`entity.attack`), 공격 단위 원천 `attacks`. **IPS는 중간**: 차단 vs 탐지(`analysis.ips_block_detect`, 메뉴 없이 D2 타일에서), 공격명 옆 패널(`entity.signature`), 관제 IPS 탭. **방화벽은 얕다**: 정책·트래픽 위젯(`fw.top_policies`·`fw.zone_flows`·`fw.top_blocked_ports` 등)은 대시보드·관제 보기에만 있고 **방화벽 분석 화면이 없다.** 정책 위생(안 쓰는 정책, R-M3)은 정책 대장 공백(G5). VPN은 `analysis.audit`(VPN·관리자)에 있다. 공통 분석: 조사 `#/analysis/investigate`(IP·존·공격명·공격·장비), `analysis.malware`(ATP) | 방화벽 분석 화면 하나(정책별 차단·허용, 존 간 흐름, 포트·앱, 신규 허용) 콘텐츠 추가. IPS 공격 분석을 메뉴에 올린다. 콘텐츠 작업이라 엔진 수정은 없다(추정) | M |
| AN-K1 ● | 각 화면이 답하는 질문을 **화면 위에** 적는다 | 부족 | 질문 글은 콘텐츠에 있다(보드 `description`, 위젯 `question`). 그러나 **ⓘ 도움말 안에만** 보인다(`BoardPage.tsx:705` `HelpTip`, `WidgetView.tsx:302-303`) — J6/J5 결정("도움말은 ⓘ 뒤")을 따른 것 | 화면 머리에 질문 한 줄을 늘 보이게 한다. 기존 결정(ⓘ 뒤)과 어긋나므로 **사용자 확인** 후 | S |
| AN-K3 ● | 새 유형의 분석·대시보드·기본 알람을 `schema/` 콘텐츠만으로, 엔진·서버 코드 수정 없이 | 부족 | 아래 §4.1 추적. 요약: 기존 카테고리에 들어맞는 유형의 **화면은 콘텐츠만으로 된다.** ① 기본 알람 콘텐츠 형식 없음(`spec/content/`에 board·widget·constants만) ② 콘텐츠 팩은 빌드 산출물(`schema/gen/json/content-pack.json`을 classpath에서 읽음, `data-query/.../content/ContentPack.java:74`) — 재빌드·재배포 필요 ③ 새 카테고리가 공격 단위 원천·개체 종류를 쓰려면 Java 상수 수정(`AttackSource.java:24` `RECORD_CATEGORY = "ddos"`, `EntitySource.java:86-92` `DEFAULT_KINDS`) | §4.1의 "할 일" | M |
| AN-G3 ○ | 평소 대비 이상, 처음 본 것, 위험 점수, 상관 분석(SC2) | 됨 | 기준선 BL1·BL2(`compute/baseline.ts`), 처음 본 것 NW1·NW2(`*.new_*` 위젯), 위험 점수 RK1(`analysis.source_risk`, `compute/score.ts` — 상수 `constants.json scores`), 단계 잇기 CO1(`compute/chain.ts`, IP 옆 패널·조사 화면), 행위 BH1(`fw.scan_sources`·`fw.sweep_sources`) | ○ 항목이라 됨으로 둔다. NW 30일 되돌아보기는 임시, 상관은 "순서 후보"만(실시간 경보 아님, `chain.ts:2`) | – |

### 4.1 AN-K3 추적 — 새 장비 유형 하나를 붙이려면 무엇을 고치나

예: 새 유형 "WAF"(가정). 경우를 둘로 나눈다. **A** = 로그가 기존 카테고리(`traffic`·`threat`·`auth_vpn`·`system`·`file_malware`·`metrics`)에 들어맞는다. **B** = 새 카테고리가 필요하다(예: `web_attack`).

| 단계 | 고칠 곳 | A | B | 코드 수정? | 근거 |
|---|---|---|---|---|---|
| 1. 유형 코드 | `schema/dictionaries/device-type.json`에 줄 추가. 또는 실행 중 API로 사용자 정의 유형(코드 1000~) | ● | ● | 아니오 | `device-type.json` 머리 주석, `spec/openapi/device-registry.yaml:489` `/api/v1/device-types`, `app-visibility-ops/.../DeviceTypeEndpoints.java:91` |
| 2. 파서·형식 | `schema/parsers/<id>.json`(CSV·LEEF·CEF·key=value·JSON은 일반 스캐너가 읽는다). **그 밖 형식(XML·여러 줄 등)이면 ingest Go 코드** | ● | ● | 보통 아니오 | `services/ingest/go/internal/parse/scan/body.go:3` 지원 형식 |
| 3. 매핑 | `schema/model/mappings/<log>.json` + 골든 `schema/golden/<log>/`. 화면(System › Log types)에서 만들 수도 있다(A7 자동 제안) | ● | ● | 아니오 | `schema/model/mappings/`, `MappingSuggester.java` |
| 4. 카테고리·필드 | `schema/log-schema.json`·`schema/model/categories.json`에 카테고리·필드 추가 | – | ● | 아니오(생성기) | |
| 5. 저장 테이블 | `schema/ddl/clickhouse/storage.properties` `table.categories`(줄 27)에 추가 → 생성기가 `create.sql`의 `log_<cat>` 표·롤업 MV를 만든다 | – | ● | 아니오(생성기). **운영 DB 스키마 변경(마이그레이션) 필요** | `StorageLayout.java:301`, `create.sql` `mv_stats_1m_<cat>` |
| 6. 생성물 | `./gradlew :schema:generator:generate` → `schema/gen/go`·`gen/java`·`gen/json` 다시 만들어 커밋 | ● | ● | 생성 코드가 바뀐다 → **ingest·server 재빌드·재배포** | `schema/content/README.md` "원천을 고치면 … 함께 커밋" |
| 7. 위젯·화면 | `schema/content/widgets/<type>.*.json` + `dashboard.overview.json`·`monitor.security.json`에 보기(`views[]` `device_types`) 추가, 필요하면 `analysis.<type>.json` 보드 | ● | ● | 아니오. 단 팩이 빌드 산출물이라 **server 재빌드** | `ContentPack.java:74` `load()` classpath |
| 8. 기본 알람 | **넣을 곳이 없다** — 알람 규칙 콘텐츠 형식·평가기 없음(alerting.md AL-R1은 "규칙은 `schema/` 콘텐츠"로 정했으나 상태는 "데이터 모델뿐, 구현 단계 2") | ✕ | ✕ | 형식·엔진을 먼저 만들어야 한다 | `spec/content/`(board·widget·constants 스키마만), `docs/spec/alerting.md:5` |
| 9. 개체 종류(옆 패널·처음 본 것) | `storage.properties` `entity.kinds`(줄 148)에 추가 **+ Java 기준 구현 상수** `EntitySource.DEFAULT_KINDS`도 같게 | 필요할 때 | 필요할 때 | **예(server Java)** — 상수가 설정과 같아야 한다고 코드 주석이 요구 | `data-query/.../source/EntitySource.java:24,86-92` |
| 10. 공격 단위 원천(`from: attacks`) | 이 원천은 카테고리 `ddos`에 고정(`attack_id`·`attack_phase`). 다른 유형이 "공격 단위 수명"을 쓰려면 | – | 필요할 때 | **예(server Java + `spec/ir/sources.json`)** | `data-query/.../source/AttackSource.java:24-26`, `data-store-clickhouse/.../query/AttackRows.java` |
| 11. 기본 범위 제외 | `metrics` 카테고리는 기본 검색에서 빠진다. 새 카운터성 카테고리도 빼려면 | – | 필요할 때 | **예** | `data-query/.../engine/DefaultScope.java:28`, `ingest/go/internal/mapcompile/expand.go:22` |
| 12. 웹 | 메뉴·보기·탭·유형 이름은 콘텐츠·API에서 온다(`content/menu.ts`, `views.ts`, `devices/model.ts:45`). 카테고리 색은 모르는 값이면 "기타" 색(`content/colors.ts:23`). 빈 상태 문구 몇 곳에 "방화벽·IPS·DDoS"가 박혀 있다(`MonitorDevicesPage.tsx:138`, `PlaceholderPage.tsx:50`) | ● | ● | 아니오(문구만 어색) | |

**판정 근거 정리:** 경우 A에서 **대시보드·관제·분석 화면은 콘텐츠만으로 붙는다**(엔진·서버·웹 코드에 장비 유형 분기가 없음을 grep으로 확인 — `web/apps/poc-console/src`·`web/shell/src`에 유형 이름 분기 없음, server의 카테고리 상수는 위 9~11번뿐). 그러나 ① 기본 알람이 빠지고 ② 콘텐츠가 실행 중 설치가 아니라 **제품 재빌드로만** 들어가며 ③ 경우 B에서 고급 원천(개체·공격 단위)은 Java를 고친다.

**할 일(제안):** (1) 알람 규칙 콘텐츠 형식을 `spec/content/`에 정하고 평가기와 함께 만든다(AL 점검과 함께). (2) 콘텐츠 팩을 실행 중에 읽거나 교체할 수 있게 할지 **결정**한다(MVP에서 "재배포로 추가"를 허용하면 ②는 문제가 아니다 — 사용자 결정 필요). (3) `EntitySource.DEFAULT_KINDS`를 설정에서 읽게 바꾸고, `attacks` 원천의 카테고리·필드를 `spec/ir/sources.json`에서 읽게 일반화한다(필요가 생길 때).

## 5. 보고서 — MG-RP

화면: Report › Reports `#/report` → 구역 `report` 콘텐츠 화면 `report.daily`·`report.weekly`·`report.monthly`(`web/apps/poc-console/src/content/report.ts`, `BoardPage.tsx`).

| 번호 | 기준 요약 | 판정 | 근거 | 차이와 할 일 | 크기 |
|---|---|---|---|---|---|
| RP-G1 ● | 일·주·월 보안 요약(건수 추이, 상위 공격·출발지, DDoS 목록, 장비 가용성, 지난 기간 대비) | 부족 | 세 보드가 있다: 일간 — 차단·위협·고위험·DDoS 수, 추이, 상위 공격·공격자·국가, DDoS 공격 이력. 주간 — 위 + 상위 표적, 장비별 일 로그 수(`report.device_daily_logs`), 끊긴 장비. 월간 — 위 + 석 달 추이, DDoS 존별 통계. 지난 기간 대비는 비교 기간(`report.ts` `comparisonRange`). **장비 가용성은 "일별 수신 건수"로 대신**하고 끊긴 시간은 없다(security-content.md R-W4 공백 G7). 월간에는 장비 가용성 항목이 없다 | 가용성 = 장비별 끊김 시간(수신 상태 이력)을 한 위젯으로 더하고 월간에도 넣는다 | S |
| RP-G2 ● | 템플릿 + 주기 + 받는 사람 → 정해진 시각에 메일 | 없음 | 예약·메일 발송 코드가 없다(server 전체에서 SMTP·메일 의존성 없음). 작업 실행기 `platform-job`(`JobExecutor.java`)은 있으나 내보내기 작업만 쓴다(`bootstrap/JobAssembly.java`) | 보고서 생성 작업(platform-job 재사용) + 예약(cron) + SMTP 채널(알람 메일 AL-G4와 같은 채널 모듈) + 예약 관리 화면 | L |
| RP-K1 ● | 한 달치 생성 1분 이내, 실패 시 이유와 알림 | 없음 | 생성 작업이 없다. 참고치(화면 불러오기, 파일 생성 아님): I4 §6.1 월간 보고서 30d 데이터 **cold 7.09 / warm 5.65초**(WSL, 3,000만 건) | 생성 작업이 생긴 뒤, S 프로파일·한 달치(약 510억 건 규모) 데이터로 PDF·Excel 생성 시간을 잰다. 지금 위젯은 1h·1d 롤업을 써서 규모에 덜 민감할 것(추정) | M |
| RP-G3 ● | PDF, Excel | 부족 | **브라우저 인쇄 → PDF로 저장**만 있다(`BoardPage.tsx:713` "인쇄", 인쇄 CSS·라이트 색 전환 `:309-328`). 서버 PDF·Excel 생성 없음 | 서버 쪽 PDF(머리 없는 브라우저 렌더 또는 라이브러리 — 라이선스 검토)와 Excel(위젯 결과 표 → 시트) 생성. 예약 메일 첨부의 전제 | M |
| RP-G5 ● | 화면에서 기간 골라 바로 보기, 생성 이력·재다운로드 | 부족 | 수시 보기는 된다: 달력 프리셋(어제·지난주·지난달, `report.ts:13-60`), 주소에 절대 기간이 남아 공유 가능, 비교 기간. **생성 이력·재다운로드는 없다** | 생성 작업(RP-G2)의 결과 파일을 작업 이력으로 보관·내려받기(내보내기 작업 `/api/v1/jobs` 구조 재사용) | M |
| RP-G6 ○ | 템플릿 편집(항목 추가·삭제, 로고·문구) | 없음 | 보고서는 콘텐츠 파일로만 정의된다. 화면 편집 없음 | DB-G2 사용자 보드 저장과 같은 기반 | M |

## 6. 사용자·권한·감사 — MG-AU

| 번호 | 기준 요약 | 판정 | 근거 | 차이와 할 일 | 크기 |
|---|---|---|---|---|---|
| AU-G1 ● | 로그인(비밀번호 정책·잠금·세션 만료), 사용자 추가·삭제 | 없음 | 인증이 없다 — 모든 요청이 개발 주체(`tenant_id = 0`)다: `app-visibility-search/.../RequestIdentity.java:27-35` `development()`, 주석 "v0에는 인증이 없다(spec/openapi/common.yaml §5는 스킴만 선언)". 콘솔에 로그인 화면·System › Users 메뉴가 없다(`web/shell/src/nav.ts:144-153`) | 사용자 저장소(PostgreSQL platform 스키마), 비밀번호 해시·정책·잠금, 세션(쿠키) + 콘솔 로그인·사용자 관리 화면. `RequestIdentity` 자리에 꽂는다 | L |
| AU-G2 ● | 역할 3개(관리자·운영자·조회자), 원본 보기·내보내기는 권한 필요 | 없음 | 역할·권한 검사 코드 없음. 원본 보기·내보내기(`ExportEndpoints.java`)도 검사 없이 열린다. 감사 아웃박스의 `action`은 권한 문자열 형식(`x:y:z`)으로 맞춰 두었다(`V2__audit_outbox.sql` 주석, ADR-0003) | 권한 문자열 목록 + 역할 3개 고정 매핑 + API 경로별 검사(필터 한 곳). 화면은 권한 없는 단추를 숨긴다 | M |
| AU-G3 ● | 로그인·설정 변경(전후)·원본 조회·내보내기 기록, 화면에서 검색 | 부족 | 있는 것: 설정 변경(장비·토큰·리스너·장비 유형·격리분 조회)은 전후 값과 함께 **전용 로거 "audit"에 한 줄 JSON**(`app-visibility-ops/.../AuditLog.java:33-46`, 주석 "감사 저장소가 아직 없다", `OpsApi.java:103`). 내보내기 작업은 `platform-audit` 아웃박스(해시체인)에 남는다(`bootstrap/JobAssembly.java:67`, `JobAuditBridge.java`). **없는 것:** 로그인 기록(인증 없음), 검색·원본 조회 기록(`app-visibility-search`에 감사 호출 없음), 감사 조회 API 구현(`spec/openapi/audit.yaml:53` `/api/v1/audit-events`는 명세만), 감사 화면 | ops의 로거 감사를 `platform-audit` 아웃박스로 옮기고(코드 주석 TODO(H9-후속)), 검색·원본 조회에 감사를 붙이고, `/api/v1/audit-events` 구현 + System › Audit 화면 | M |
| AU-K1 ● | 사용자가 지울 수 없고 보관 기간(기본 1년) 지킨다 | 없음 | 아웃박스는 "전달 대기열이고 전달 후 삭제"(`V2__audit_outbox.sql` 머리). 본체는 ClickHouse로 정했으나(ADR-0006 §결정 4) **본체 표가 `create.sql`에 없고 전달기 `AuditDeliverer`가 bootstrap에 연결되지 않았다**(grep 결과 없음). 로거 감사는 일반 로그 파일이라 보관·삭제 보장이 없다 | ClickHouse 감사 본체 표(TTL 1년, 지우기 API 없음) + 전달기 연결 + 해시체인 검증 화면/도구 | M |
| AU-G4 ○ | LDAP·SSO, 2단계 인증 | 없음 | 인증 자체가 없다 | AU-G1 뒤 | L |

---

## 7. 기존 영역 명세와의 관계

MVP 기준(§3)을 넘는 부분은 **"MVP 밖" 표시 후보**, 기준과 다르게 정한 부분은 **어긋남**으로 적는다. 정리(명세 수정)는 재설계 단계(mvp-goals.md §5-4)에서 한다.

### 7.1 MVP 밖으로 표시할 후보

| 명세 | 절·번호 | 왜 MVP 밖 후보인가 |
|---|---|---|
| security-content-v2 | §4.5 CO 단계 잇기(CO2·CO3), §4.6 BH2 대역폭 상위, §4.9 PE 정책 효과, §4.10 VA 모양(히트맵·스파크라인), §4.11 WF 조사 흐름, §4.7 DL5·DL6 방어 효과 | AN-G3·MO-G5는 ○다. 기준선(BL)·처음 본 것(NW)만 DB-K3 ●에 쓰인다. 이미 만든 것은 두되 더 넓히지 않는다 |
| security-content-v2 | §4.4 RK 위험 점수 확장(RK2 이후) | AN-G3 ○ |
| security-content | §4.5 R-M3 월간 정책 위생 | 정책 대장이 필요한데(공백 G5) 장비에서 받는 길이 로그뿐이다(MG-D6). AN-G1 방화벽 "정책"은 차단·허용 적중 기준으로 답하고 정책 대장은 뒤로 |
| search-stats | SS-R9 키보드 조작 전체, SS-R10 조사 경로 빵가루, SS-R5 질의 설명 | MG에 대응 기준이 없다(P2의 클릭 수와는 별개) |
| search-stats | SS-R6 "이 검색으로" 메뉴의 대시보드·보고서·알람 | SR-G6·SS-G3이 ○다 |
| 통계 화면 | 엔진 비교(ClickHouse vs Lucene) 단추 | 측정·개발용. 제품 화면(MVP)에서는 숨긴다 |
| alerting | §4 인시던트(여러 알람 묶음) | AL-G6 ○ |

### 7.2 어긋나는 부분

| 명세 | 그 명세의 결정 | MVP 기준 | 정리 방향 |
|---|---|---|---|
| security-content-v2 SC2-D19 | 값을 누르면 **제자리 거르기**, 옆 패널은 메뉴·아이콘 | DB-K2: 누르면 **그 자리에서 상세(옆 패널)** | **사용자 결정 필요.** 중심 시나리오(CORE 2단계 "한 번 눌러 옆 패널")를 따르면 MG 쪽 |
| security-content §4.5 | 보고서 "1차는 화면, **예약·PDF는 단계 2**" | RP-G2·G3 ●(MVP) | MG가 우선. SC §4.5 갱신 |
| alerting §상태 | "범위는 **데이터 모델뿐**, 구현은 단계 2(CX-D5)" | AL 전체 ●, P1 기본 알람, AN-K3 기본 알람 콘텐츠 | MG가 우선. alerting을 구현 명세로 넓히고, AL-R1(규칙 = `schema/` 콘텐츠)의 콘텐츠 형식을 `spec/content/`에 정한다 |
| J5·J6 결정(도움말은 ⓘ 뒤) | 설명·질문 글을 ⓘ에 숨긴다 | AN-K1: 질문을 **화면 위에** 적는다 | 화면 머리 한 줄만 늘 보이게, 긴 설명은 ⓘ에 남긴다 — 사용자 확인 |
| search-stats SS-R11 | 기간 비교는 "**2순위**" | SS-G2 ●(MVP) | 1순위로 올린다 |
| search-stats SS-R8 | 통계 빌더 1순위 — 구현 안 됨(§5 "현재 구현과의 차이"는 확인 필요) | SS-G1 ●, P5 | 순위는 같다. 구현이 남았다 |
| security-content §4.5 / 콘텐츠 | 보고서·대시보드는 **1h·1d 롤업만** | MG-PA-1: 원본 질의로 기준을 맞추면 롤업을 만들지 않는다 | 롤업 필요성은 PA 점검에서 위젯별로 다시 본다(이 문서 범위 밖) |
| ADR-0006 감사 본체 ClickHouse | 정해졌으나 구현 없음 | AU-K1 ● 1년 보관 | 구현 순서를 AU와 함께 앞당긴다 |

## 8. 남은 질문(사용자 결정 필요)

| # | 질문 | 관련 |
|---|---|---|
| C-Q1 | 위젯 값을 누르면 **옆 패널**(MG DB-K2)인가 **제자리 거르기**(SC2-D19)인가 | DB-K2 |
| C-Q2 | 각 화면의 "답하는 질문"을 화면 위에 늘 보이게 해도 되나(지금은 ⓘ 뒤) | AN-K1 |
| C-Q3 | 새 장비 유형 콘텐츠를 **제품 재배포로 추가**해도 AN-K3를 만족한 것으로 보나, 아니면 **실행 중 콘텐츠 팩 설치**가 필요한가 | AN-K3 |
