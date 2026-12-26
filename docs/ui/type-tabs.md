# 장비 유형 탭 구조 — Dashboard · Monitor · Analysis · Report (type-tabs)

- 상태: **확정 v1** (2026-12-25) — 사용자 요청(2026-12-24 "보안 관제 화면처럼 탭 형태로 통일… 공통은 공통 페이지, 장비 특화는 별도 콘텐츠로 구성된 별도 화면")과 lead 검토, 사용자 위임으로 확정
- 관련: [navigation.md](navigation.md), [security-content-v2.md](../spec/security-content-v2.md) SC2-D15·D16·D17(개정), [mvp-goals.md](../spec/mvp-goals.md) AN-K3(새 유형은 콘텐츠만으로), ADR-0009

> **쉬운 요약.** 네 메뉴 모두 같은 탭 줄 **[통합] [방화벽] [IPS] [DDoS] …** 로 화면을 바꾼다. 통합 탭은 장비를 가로지르는 공통 질문만, 유형 탭은 **그 유형 전용 콘텐츠 파일**로 만든 별도 화면이다. 같은 정보는 한 곳에만 둔다.

| # | 규칙 |
|---|---|
| T1 | **같은 탭 줄.** Dashboard·Monitor·Analysis·Report 모두 페이지 머리 왼쪽(제목 아래)에 같은 모양의 탭 줄. 첫 탭은 "통합", 그다음 **등록된 장비 유형만**(콘텐츠 `order` 순), 끝에 "＋ 다른 장비 유형"(SC2-D16). 오른쪽 위 작은 전환 단추는 없앤다 |
| T2 | **통합 탭 = 공통 질문만.** 전체 이벤트 추이, 상위 공격·출발지, 수신 끊긴 장비(전체), 알람 요약처럼 장비를 가로지르는 것. **유형 전용 정보(예: 진행 중 DDoS 표)는 넣지 않는다** — 필요하면 숫자 하나와 그 유형 탭으로 가는 링크만 |
| T3 | **유형 탭 = 별도 콘텐츠 파일.** 메뉴 × 유형마다 보드 하나: `dashboard.<type>`, `monitor.<type>`, `analysis.<type>`, `report.<type>`(통합은 `<menu>.overview`). 한 파일 안의 "보기"로 나누지 않는다. 새 장비 유형 = 콘텐츠 파일 추가(코드 변경 없음, AN-K3) |
| T4 | **한 정보는 한 곳에.** 같은 위젯을 통합과 유형 탭에 함께 두지 않는다 — 공통 위젯(차단·탐지·고위험 건수, 출발지 국가, 위험도 분포, 요일×시간, **수신이 끊긴 장비**)은 통합 탭에만 두고, 유형 탭은 그 유형 고유 위젯으로 채운다(사용자 결정 2026-12-26). 생성기가 같은 구역의 통합·유형 탭에 같은 위젯이 있으면 거절한다(V34). 메뉴 역할: Dashboard = 상태 요약(기본 24h), Monitor = 실시간 감시(기본 1h), Analysis = 깊이 보기, Report = 기간 요약 — 메뉴 사이에는 묻는 기간이 다르면 같은 위젯을 허용하고, 같은 기간·같은 상태를 되풀이하는 것만 줄인다(아래 표) |
| T5 | **공통 도구.** 개체 조사·통계 빌더처럼 유형과 무관한 분석 도구는 Analysis의 통합 탭에서 연다(유형 탭에서는 그 유형 조건이 걸린 채로 연다) |
| T6 | **상태 유지.** 기간·필터는 탭 사이에 이어지고(SC2-D15), 주소에 `?tab=<type>`이 남아 공유·새로고침에도 같은 탭이 열린다 |
| T7 | **유형 탭이 비면.** 그 유형의 장비가 등록돼 있지 않으면 탭을 숨긴다. 등록돼 있지만 로그가 없으면 탭은 보이고 화면이 "로그 없음 — 수신 설정으로" 안내 |

## 메뉴 사이 반복 — 줄인 것과 남긴 것 (FX8, 2026-12-26)

> 쉬운 요약: 같은 메뉴의 통합·유형 탭 중복은 모두 없앴다(T4, 생성기 V34). 메뉴 사이에서는 **묻는 기간이 다르면**(Dashboard 24h · Monitor 1h · Analysis 장기 · Report 고른 기간) 같은 위젯도 다른 답이라 남기고, 같은 보드 안 중복이나 같은 상태를 되풀이하는 것만 줄였다.

| 위젯 | 있던 곳 | 판단 | 이유 |
|---|---|---|---|
| `dashboard.disconnected_devices`, `dashboard.top_src_countries`, `dashboard.week_heatmap`, `dashboard.blocked_count`, `dashboard.threat_count`, `dashboard.high_severity_count`, `dashboard.severity_dist`, `security.new_threat_sources` | Dashboard 통합 + 유형 탭 | **유형 탭에서 뺌** | 사용자 결정 — 공통은 통합 탭에만. 빈자리는 type-content §4.4 D 칸의 유형 고유 숫자(`audit.vpn_tunnel_fail_count`, `ips.unblocked_high_count`, `ddos.attacked_zones`)와 차단 비율로 채웠다 |
| `fw.block_ratio` | Monitor 방화벽 · Report 방화벽 | **Monitor에서 Dashboard 방화벽으로 옮김** | 비율은 상태 요약 숫자다. 관제는 EPS 둘(허용·차단)로 지금 흐름을 본다(§4.4 M 칸 F1 = EPS) |
| `alerts.open_count` + `alerts.open_list` | Monitor 통합(같은 보드) | **목록 하나로 합침** | 같은 제목 카드가 나란히 보였다. 목록 머리의 "N개 중"이 열린 알람 수 |
| `analysis.ips_block_detect` | Analysis IPS 탭(`analysis.ips`)과 같은 위젯 둘 | **보드를 없앰** | 이름만 다른 복제. 위협 탐지 타일은 `analysis.ips`로 연다 |
| `dashboard.high_severity_count` | Dashboard 통합 · Monitor 통합 | 남김 | 24h 요약과 1h 감시 — 묻는 기간이 다르다 |
| `fw.allow_deny_trend`, `ips.detect_trend_baseline` | Dashboard 유형 탭 · Monitor 유형 탭 | 남김 | 24h 기준선(오늘 평소와 다른가) vs 1h(지금 튀나) |
| `dashboard.ddos_open_band` / `ddos.attack_table` | Dashboard DDoS · Monitor DDoS | 남김 | 띠는 공격이 있을 때만 한 줄로 "지금 맞고 있나"만 답하고(비면 숨음), 관제 표는 존·속도까지 보는 작업 표다 |
| `ddos.attack_starts_trend` | Dashboard DDoS · Analysis DDoS 이력 · Report DDoS | 남김 | 24h / 장기 이력 / 고른 기간 |
| `ddos.attack_types`, `ddos.attacks_by_zone` | Monitor DDoS · Analysis DDoS 이력 | 남김 | 1h 감시 vs 장기 이력 |
| `audit.vpn_fail_users`, `audit.vpn_tunnel_failures`, `audit.vpn_auth_fail_count` | Dashboard·Monitor 방화벽 · Analysis 감사 · Report 방화벽 | 남김 | 실시간 무차별 대입 감시(§4.4 M 칸 F18·F21)와 감사 깊이 보기·정기 보고는 역할이 다르다 |
| `fw.top_*`, `ips.top_*`, `ips.block_ratio`, `ips.category_trend`, `ddos.drop_by_defense`, `dashboard.event_trend`, `dashboard.top_attacks` | Dashboard·Monitor · Report | 남김 | Report는 기간 요약이라 같은 질문을 고른 기간으로 다시 묻는다(T4) |
