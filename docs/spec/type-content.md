# 장비 유형별 콘텐츠 목록 — 방화벽·IPS·DDoS × Dashboard·Monitor·Analysis·Report (type-content)

- 상태: **확정(위임) v1** (2026-12-25, lead — 사용자 위임). 모든 절 확정, TC-D1~Q4 → TC-D1~D4 추천안대로
- 판: 초안 v0 (2026-12-25, A26 작업자) → **v1 (2026-12-25)**: TC-D1~D4, 계약 변경 CC1 = MVP 필수(A27 spec PR), CC2 = A27에서 가능하면
- 관련: [ui/type-tabs.md](../ui/type-tabs.md) **확정 v1** T1~T7, [security-content.md](security-content.md) v1.2, [security-content-v2.md](security-content-v2.md) v2(제안 ID BL·NW·EN·RK·CO·BH·DL·DH·PE·VA), [mvp-goals.md](mvp-goals.md) MG-D5·AN-G1·AN-K3, [alerting.md](alerting.md) 기본 알람(A24), [report.md](report.md) RP-R1, 작업 [A26](../plan/tasks/A26.md) → 후행 [J39](../plan/tasks/J39.md)(탭 구조)·A27(콘텐츠 구현)
- 근거: `schema/model/mappings/*.json`(47개 모듈, `registry.json` `poc_modules`), `schema/model/field-index.json`(장비 고유 필드), `schema/log-schema.json` 원천 칸·example, `schema/ddl/clickhouse/create.sql`(롤업 차원·보관 기간), `schema/content/widgets|boards|alerts`

> **쉬운 요약.** 보안 담당자·관제 요원이 장비 유형마다 실제로 묻는 질문을 **방화벽 31개, IPS 20개, DDoS 22개** 모았다. 질문마다
> 어느 메뉴(Dashboard·Monitor·Analysis·Report)에 어떤 모양으로 둘지, **우리 로그의 어느 필드로 답하는지**, 그 필드가 실제로 매핑돼 있는지 적었다.
> 필드가 없으면 "필드 없음"으로 적고 채우지 않았다. MVP 필수(P1)는 §4.6에 모았고, 위젯 계약으로 못 그리는 것은 §4.7 계약 변경 제안으로 따로 뺐다.

---

## 1. 목적과 범위

> 쉬운 요약: "유형 탭에 무엇을 넣을까"의 목록이다. 화면 배치·문구는 다루지 않는다.

| 다룬다 | 다루지 않는다 (넘기는 곳) |
|---|---|
| 방화벽(NGFW)·IPS·DDoS 3종 × 메뉴 4개의 유형 탭 질문 목록, 근거 필드 확인, 위젯 형태, 재사용 위젯, 우선순위 | 탭 줄·보드 파일 나누기 구조 → [J39](../plan/tasks/J39.md), [type-tabs.md](../ui/type-tabs.md) |
| 통합 탭에 남길 공통 위젯(T2) | 위젯 JSON 작성·골든 → A27 |
| 위젯 계약(spec/content)·IR·저장·매핑으로 막히는 것의 **제안** | 계약 자체의 변경 → spec PR(S 흐름), 매핑 추가 → A 흐름 작업 |
| | 그 밖의 장비 유형(ATP 악성코드 등) — 공통 분석(MG-D5) |

---

## 2. 사용자 시나리오

> 쉬운 요약: 같은 사람이 하루에 네 번 다른 질문을 한다. 상황마다 맞는 메뉴가 다르다.

| 상황 | 사람 | 하는 일 | 주로 쓰는 메뉴 |
|---|---|---|---|
| **일상** | 관제 요원 | 아침에 유형 탭을 돌며 "평소와 같은가, 새로 생긴 것은?"을 본다 | Dashboard(24h) |
| **장애** | 보안 담당자 | 사용자가 "인터넷이 안 된다"고 한다. 방화벽 자원·세션·HA, DDoS 포트·Bypass, VPN 터널을 본다 | Monitor(1h) |
| **침해 대응** | 관제 요원 → 담당자 | 고위험 탐지·C&C 일치·DDoS 시작 알람을 받고, 출발지·표적·조치(막혔나)를 확인해 차단을 요청한다. 외부 기관이 알려 준 공인 IP:포트를 NAT로 내부 단말까지 거슬러 찾는다 | Monitor → Analysis |
| **정기 보고** | 담당자 | 주·월 보고서에 유형별 요약(차단·공격·VPN·설정 변경·가용성)을 넣는다 | Report |

---

## 3. 요구사항 (SRS)

> 쉬운 요약: 유형 탭은 질문으로 시작하고, 질문마다 근거 필드가 실제로 있어야 한다.

| ID | 요구사항 |
|---|---|
| **TC-R1** | 유형 탭의 모든 위젯은 §4의 질문 하나에 대응한다(SC-R11 "화면 질문 한 줄" — 위젯의 `question` 칸) |
| **TC-R2** | 근거 필드가 "필드 없음"인 질문은 위젯을 만들지 않는다. 장비 고유 필드로만 있는 질문은 원본(Analysis·Report) 위젯으로만 만들고 `basis: raw`로 표시한다(SC-N1) |
| **TC-R3** | 한 정보는 한 곳에(T4). 통합 탭 위젯(§4.5)은 유형 탭에 다시 두지 않는다. 유형 탭에서 통합 정보가 필요하면 링크만 |
| **TC-R4** | 새 장비 유형은 이 문서에 같은 틀의 표를 더하고 콘텐츠 파일만 추가한다(AN-K3, ADR-0009) |
| **TC-N1** | Dashboard·Monitor 위젯은 롤업 차원 안에서 답한다. 롤업에 없는 차원(IP·포트·정책·방화벽 존)은 원본 질의이므로 기간·`limit`을 짧게 둔다(지금 `fw.top_policies` 등이 이미 그렇다) |
| **TC-N2** | 장비가 보낸 문자열(정책명·공격명·설명·URL·페이로드)은 글자로만 그린다(SC-N5) |

---

## 4. 설계 — 질문 목록

### 4.0 표 읽는 법

| 칸 | 뜻 |
|---|---|
| 상황 | 일상 / 장애 / 침해 / 보고 (§2) |
| 메뉴 | **D** Dashboard · **M** Monitor · **A** Analysis · **R** Report. 형태는 위젯 계약 `viz.kind` 이름(`stat`·`line`·`top_table`·`matrix`·`bar`·`list`·`gantt`·`layers`·`phase_compare`·`heatmap_week`·`chain`·`event_strip`) |
| 근거 필드 | 공통 모델 이름(`schema/model`). 괄호 = 그 값을 주는 원천 모듈. 롤업 = `rollup_stats_*`·`rollup_threat_*`·`rollup_counter_*`, `ddos_attack_state`, `entity_seen_daily` |
| 확인 | **✅ 있음** = 공통·카테고리 필드로 매핑돼 있다 · **◐ 일부** = 일부 모듈만, 또는 **장비 고유 필드**(매핑하지 않은 원천 칸 — `dev_*`에 저장돼 IR로 질의되지만 원본만, 롤업 없음, spec/ir §4.6), 또는 값의 뜻이 "추정" · **✗ 필드 없음** = 원천 로그에 칸이 없거나 그 모듈을 받지 않는다(`poc_modules` 밖) |
| 위젯 | 재사용할 기존 위젯 id(`schema/content/widgets`) 또는 **새**(A27에서 만든다. 이름은 제안) |
| 순위 | **P1** MVP 필수 · **P2** 있으면 좋음 · **P3** 나중 · **–** 만들지 않음(필드 없음 또는 다른 곳) |

보관 기간(`create.sql` TTL) — traffic 원본 **90일**, metrics(카운터) 원본 **30일**, threat·ddos·auth_vpn·system 원본 180일, 롤업 1h 400일·1d 1830일, `ddos_attack_state` 180일. "기간 내 0건" 같은 질문은 이 보관 기간을 넘지 못한다.

### 4.1 방화벽 (NGFW)

받는 모듈: `traffic_allow`·`traffic_deny`·`traffic_blacklist`(traffic), `security_ips`·`security_cnc`·`security_dns`·`security_siteguard`·`security_webfilter`(threat), `ssl_vpn_authentication`·`ssl_vpn_connection`·`ipsec_vpn_state`·`lw_vpn_state`(auth_vpn), `stat_system`·`stat_monitor`·`stat_interface`·`stat_allow_deny_traffic`·`stat_policy_traffic`·`stat_ha_traffic`(metrics), `system_admin`·`system_info`(system).

#### 정책·트래픽

| ID | 상황 | 질문 | 메뉴·형태 | 근거 필드 | 확인 | 위젯 | 순위 |
|---|---|---|---|---|---|---|---|
| F1 | 일상 | 허용·차단이 평소(같은 요일·시각)와 같은가? | D `stat`+`line` 기준선 / M EPS | `action` (traffic, stats 롤업) | ✅ | `fw.allow_deny_trend`, `fw.allow_eps`, `fw.block_eps`, `fw.block_ratio` | P1 |
| F2 | 침해 | 누가(출발지·국가) 가장 많이 막히나? | M `top_table` | `src_ip`·`src_country` (traffic_deny 원본) | ✅ | `fw.top_blocked_sources` | P1 |
| F3 | 일상 | 어느 목적지 포트·서비스가 많이 막히나? | M `top_table` | `dst_port`·`service` | ✅ | `fw.top_blocked_ports` | P1 |
| F4 | 일상 | 정책별 허용·차단 — 어느 정책이 일하나? | M `top_table` / R | `rule`·`policy` (traffic 원본), `stat_policy`·`policy_hit_count`·`bytes` (stat_policy_traffic) | ✅ | `fw.top_policies` | P1 |
| F5 | 보고 | **안 쓰는 정책** — 기간 내 적중 0인 정책은? | R `top_table` / A | `stat_policy`·`stat_policy_uid`·`policy_hit_count` (stat_policy_traffic) | ◐ 예시가 `hit_count = 0`이라 적중 0인 정책도 주기 보고에 오는 것으로 **추정**(어플라이언스 확인). 정책 목록 자체·마지막 적중 시각 칸은 없다 → `max(event_time)`(적중 > 0)으로 대신. metrics 원본 30일·카운터 롤업에 정책 차원 없음 → **30일까지만** 판단(§4.8 ST2) | 새 `fw.unused_policies` | P2 |
| F6 | 보고 | **과허용 정책** — 넓은 허용 정책이 실제로 쓰는 포트·앱·출발지는 몇 개인가? (정책 좁히기 근거, v2 PE2) | A `top_table` | `rule`, `distinct_count(dst_port)`·`distinct_count(app)`·`distinct_count(src_ip)` (traffic_allow 원본 90일) | ✅ | 새 `fw.policy_breadth` | P2 |
| F7 | 일상 | **새로 열린 포트** — 처음 허용된 목적지 포트는? | D `list` | `entity_seen_daily` dst_port (traffic) | ✅ | `fw.new_allowed_ports` | P1 |
| F8 | 침해 | **처음 허용된 목적지 IP** — 내부 서버가 처음 연결한 바깥 주소는? | A `list` | `dst_ip`·`action` (traffic 원본) | ◐ `entity_seen_daily`에 traffic `dst_ip`가 없다 → 원본 `min(event_time)` 30일로 근사(무겁다, §4.8 ST1) | 새 `fw.new_allowed_destinations` | P2 |
| F9 | 일상 | 처음 본 앱은? | D `list` | `entity_seen_daily` app | ✅ | `fw.new_apps` | P2 |
| F10 | 일상 | 존 간 흐름, 평소 없던 존 흐름이 생겼나? (v2 NW2) | M `matrix` / A `list` | `src_zone`·`dst_zone`·`action` (traffic 원본) | ✅ | `fw.zone_flows`, `fw.new_zone_flows` | P1 |
| F11 | 침해 | 포트 스캔·호스트 훑기 출발지는? (v2 BH1) | M `top_table` | `src_ip`, `distinct_count(dst_port)`·`distinct_count(dst_ip)` (traffic_deny 원본) | ✅ | `fw.scan_sources`, `fw.sweep_sources` | P1 |
| F12 | 침해 | 차단을 거듭하다 **결국 허용된** 출발지는? (뚫림 후보, v2 CO1·BH5) | A `chain` | `src_ip`·`dst_ip`·`action`·`event_time` (traffic) | ✅ | `entity.ip_chain`(IP 한 장 보기) + 새 `fw.denied_then_allowed` 목록 | P1 |
| F13 | 침해 | 내부 단말이 **밖으로 나가다 막힌** 것은? (감염 뒤 외부 연결 시도) | M `top_table` | `action = deny`, `src_zone`(존 이름 — 고객마다 다름) | ◐ 방화벽 로그에 방향 칸이 없다. "내부 존"을 사용자가 지정해야 한다(TC-D2) | 새 `fw.outbound_blocked_hosts` | P2 |
| F22 | 침해 | **NAT 거슬러 찾기** — 외부 기관이 알려 준 공인 IP:포트·시각은 내부 누구였나? | A `list`(검색 원천) | `nat_src_ip`·`nat_src_port`·`nat_dst_ip`·`nat_dst_port`·`nat_type`·`src_ip`·`src_hostname`·`user` (traffic 원본 90일) | ✅ | 새 `fw.nat_lookup` | P1 |
| F23 | 일상 | 대역폭을 가장 많이 쓰는 호스트·앱은? (v2 BH2) | A `top_table` | `bytes`·`tx_bytes`·`rx_bytes`·`app`·`src_ip` (traffic 원본) | ✅ | `fw.app_bytes_p95` + 새 `fw.top_talkers` | P2 |
| F24 | 침해 | 받는 것보다 보내는 것이 많은 내부 호스트(유출 후보)는? (v2 BH3) | A `top_table` | `tx_bytes`·`rx_bytes` | ◐ 어느 쪽이 tx인지 매핑 기준 — **추정** | 새 | P3 |
| F25 | 침해 | 일정 간격으로 같은 목적지에 붙는 호스트(비콘)·이상하게 긴 세션은? (v2 BH4) | A | `duration_s`, 연결 간격 | ◐ 긴 세션은 됨. 간격 규칙성은 IR에 없다(§4.7 CC5) | 새 | P3 |
| F31 | 장애 | 세션이 비정상으로 끝나나(TCP 플래그·종료 상태)? | A `bar` | `session_state`·`tcp_flag_history` | ◐ `tcp_flag_history`는 장비 문자열 그대로 — 값 집합 확인 필요 | 새 | P3 |

#### UTM 필터 (장비가 이미 하는 위협 정보 일치)

| ID | 상황 | 질문 | 메뉴·형태 | 근거 필드 | 확인 | 위젯 | 순위 |
|---|---|---|---|---|---|---|---|
| F14 | 침해 | C&C·유해 사이트·DNS·웹 필터·차단 목록 중 무엇이 얼마나 걸렸나? | M `bar` | `threat_intel_type`, `signature`, `url`, `query_hostname` (security_cnc·siteguard·dns·webfilter, traffic_blacklist) | ✅ | 새 `fw.intel_hits_by_kind` (통합 `security.threat_intel_matches`는 장비 전체 목록 — 둘은 묶음 기준이 달라 T4에 걸리지 않는다) | P1 |
| F15 | 침해 | **C&C에 붙으려 한 내부 단말**은? (감염 확정에 가장 가까운 신호) | M `top_table` | `src_ip`·`dst_ip`·`signature`·`action` (security_cnc) | ✅ | 새 `fw.cnc_hosts` | P1 |
| F16 | 침해 | 방화벽의 IPS 기능 탐지(security_ips)는 어디서 보나? | – | `signature`·`signature_id`·`threat_category`·`profile` (security_ips) | ✅ | IPS 탭에 포함(계약 예시 "IPS 보기 = [IPS, NGFW]") — **TC-D1** | – |

#### VPN

| ID | 상황 | 질문 | 메뉴·형태 | 근거 필드 | 확인 | 위젯 | 순위 |
|---|---|---|---|---|---|---|---|
| F17 | 일상 | VPN 로그인 성공·실패가 평소와 같은가? | D `stat` / A `line` | `activity_id`·`status_id` (ssl_vpn_authentication) | ✅ | `audit.vpn_auth_fail_count`, `audit.vpn_login_trend` | P1 |
| F18 | 침해 | VPN 실패 상위 사용자·출발지(무차별 대입)는? | M `top_table` | `user`·`src_ip`·`status_id` | ✅ | `audit.vpn_fail_users`, `audit.vpn_fail_sources` | P1 |
| F19 | 침해 | 해외에서 VPN에 접속했나? | – | 출발 국가 | **✗ 필드 없음** — ssl_vpn 로그에 국가 칸이 없고 수신 때 GeoIP 보강도 없다 | – | – (§4.8 MP7) |
| F20 | 장애 | 지금 VPN에 접속한 사용자는 몇 명, 누구인가? | M `stat`+`list` | `activity_id`(logon·logoff)·`user`·`virtual_ip`·`tunnel_name` (ssl_vpn_connection), 장비 고유 `last_login_logout_time`·`rx_bytes`·`tx_bytes` | ◐ 로그인·로그아웃 짝을 맞춰야 한다 — 상태 표가 없다(§4.8 ST3) | 새 `fw.vpn_active_users` | P2 |
| F21 | 장애 | IPSec·LW VPN 터널 협상이 실패·끊겼나? | M `list` / D `stat` | `status_id`·`dst_ip`(원격 게이트웨이)·`status_detail` (ipsec_vpn_state·lw_vpn_state) | ✅ | `audit.vpn_tunnel_failures` | P1 |

#### 장비 상태·감사

| ID | 상황 | 질문 | 메뉴·형태 | 근거 필드 | 확인 | 위젯 | 순위 |
|---|---|---|---|---|---|---|---|
| F26 | 장애 | 방화벽 CPU·메모리·세션 수가 한계에 가깝나? | M `line` | `cpu_usage`·`memory_usage`·`session_count` (stat_system·stat_monitor, 카운터 롤업) | ✅ | `fw.device_resources` | P1 |
| F27 | 장애 | HA 상태가 바뀌었나, 동기화 트래픽은 정상인가? | M `stat`+`line` | `ha_state` (stat_monitor), `ha_link`·`outcome`·`bytes` (stat_ha_traffic) | ✅ | 새 `fw.ha_status` | P2 |
| F28 | 장애 | 인터페이스별 사용량은? | M `line` | `interface_name`·`outcome`·`bytes`·`proto` (stat_interface) | ✅ | 새 `fw.interface_traffic` | P2 |
| F29 | 보고 | 누가 언제 관리 화면에 들어왔고 무엇을 바꿨나? | A `list` / R | `user`·`src_ip`·`event_message`·`entity_name`·`class_uid` (system_admin·system_info) | ✅ | `audit.admin_logins`, `audit.config_changes`, `audit.admin_activity`, `audit.config_change_count` | P1 |
| F30 | 장애 | 설정 변경 직후 차단·허용이 갑자기 바뀌었나? | A `layers`(변경 시각 + 허용/차단 추이) | `class_uid`·`event_time` (system) + `action` (stats 롤업) | ✅ | 새 `fw.change_impact` | P2 |

#### 정기 보고 (Report › 방화벽)

| ID | 질문 | 근거 | 확인 | 위젯 | 순위 |
|---|---|---|---|---|---|
| FR1 | 기간의 허용·차단 총량과 지난 기간 대비 | `action` (stats 롤업 1d) | ✅ | 새 `report.fw_allow_deny` (`report.blocked_count`는 통합 보고서 숫자) | P1 |
| FR2 | 상위 차단 출발지·국가·목적지 포트 | F2·F3 | ✅ | F2·F3 위젯을 Report 기간으로 | P1 |
| FR3 | 정책 적중 상위 / 적중 0 정책(정리 후보) | F4·F5 | ✅ / ◐ | `fw.top_policies` + F5 | P1 / P2 |
| FR4 | VPN 사용 현황(사용자 수·실패·터널 실패) | F17·F18·F21 | ✅ | audit 위젯 재사용 | P1 |
| FR5 | 설정 변경 목록 | F29 | ✅ | `audit.config_changes` | P1 |
| FR6 | 장비 가용성·자원 최고치 | 수신 끊김(장비 상태) + `cpu_usage`·`session_count` 최댓값 | ✅ | `report.device_daily_logs` + 새 | P1 (RP-R1) |

### 4.2 IPS

받는 모듈: `Aips_Event`·`Aips_Blacklist`(threat), `Aips_Interface`·`Aips_Securityzone`·`Aips_System_Resource`·`Aips_System_Monitor`(metrics). TC-D1에 따라 방화벽 `security_ips`도 이 탭에 들어온다. **받지 않는 모듈**(`mappings-draft`만 있음): `Aips_System_Event`(관리자·정책 변경), `Aips_Signature_Load`(시그니처 부하), `Aips_Awareness_Asset`(자산), `Aips_Service`·`Aips_Qos`·`Aips_Framesize`.

| ID | 상황 | 질문 | 메뉴·형태 | 근거 필드 | 확인 | 위젯 | 순위 |
|---|---|---|---|---|---|---|---|
| I1 | 일상 | 탐지가 평소와 같은가(조치별)? | D `line` 기준선 / M EPS | `action`·`severity` (threat 롤업) | ✅ | `ips.detect_trend_baseline`, `ips.detect_eps`, `ips.detect_trend` | P1 |
| I2 | 침해 | 고위험 탐지가 지금 몇 건, 무엇인가? | M `stat` + `list` | `severity` | ✅ | `ips.high_severity_count`, `ips.high_severity_feed` | P1 |
| I3 | 보고 | 공격 유형(카테고리)·심각도가 어떻게 변해 왔나? | D·R `stacked_bar` | `threat_category`·`severity` (threat 롤업) | ✅ | 새 `ips.category_trend` | P1 |
| I4 | 일상 | 상위 공격명은? 각 행이 늘고 있나? (v2 VA4) | M `top_table`+`row_trend` | `signature` (threat 롤업) | ✅ | `ips.top_signatures` | P1 |
| I5 | 침해 | **탐지만 하고 못 막은 것** — 고위험인데 허용된 탐지는? | D `stat` / M `list` / A | `action`(허용·탐지)·`severity` | ✅ | `ips.block_ratio`, `analysis.block_vs_detect` + 새 `ips.high_sev_allowed` | P1 |
| I6 | 일상 | **오탐 의심** — 한 공격명이 대량인데 출발지는 몇 개뿐이거나, 내부 → 내부인가? | A `top_table` | `signature`, `count`, `distinct_count(src_ip)`, `direction` | ◐ `direction` 값(EI/IE/II → inbound/outbound/…)은 Aips_Event에서 **추정**(`dictionaries/direction.json` aips_pkt_dir) | 새 `ips.fp_candidates` | P1 |
| I7 | 침해 | **표적 자산** — 가장 많이 공격받는 내부 IP와 그 OS·사용자는? | M `top_table` / A | `dst_ip`, `dst_os_name`·`dst_user_full_name`·`dst_user_ou_name` (OS·사용자는 Aips_Event·Aips_Blacklist만) | ✅ | `ips.top_targets` (+ 자산 칸 추가) | P1 |
| I8 | 침해 | 내부에서 **밖으로 나가는** 탐지(감염 의심 단말)는? | M `top_table` | `direction = outbound`, `src_ip`, `src_user_full_name` | ✅ (방향 값은 I6과 같은 추정) | `ips.direction_split` + 새 `ips.outbound_sources` | P1 |
| I9 | 일상 | 처음 나온 공격명은? (v2 NW1) | D `list` | `entity_seen_daily` signature | ✅ | `ips.new_signatures` | P1 |
| I10 | 보고 | 많이 노린 CVE와 그 CVE를 맞은 자산은? | A·R `top_table` | `cve_uid`·`dst_ip` (Aips_Event·Aips_Blacklist 원본 — 롤업 차원 아님) | ✅ | 새 `ips.top_cves` | P2 |
| I11 | 침해 | 킬체인 어느 단계 공격이 많은가? | A `bar` | `finding_kill_chain_phase` (Aips_Event만) | ◐ 값 집합 확인 필요 | 새 | P3 |
| I12 | 침해 | 한 출발지가 여러 표적·여러 공격명을 쓰나(캠페인)? | A | `src_ip`, `distinct_count(dst_ip)`·`distinct_count(signature)` | ✅ | 통합 `analysis.source_risk`(T4 — 유형 탭에 다시 두지 않는다) | – |
| I13 | 장애 | 존별 검사 트래픽 대비 탐지는? (센서가 제자리를 보나) | M `line` | `stat_zone`·`stat_direction`·`outcome`·`bytes` (Aips_Securityzone, 카운터 롤업) | ✅ | `ips.inspect_vs_detect` | P2 |
| I14 | 침해 | 차단 목록(블랙리스트) IP로 막은 것은? | M | `threat_intel_type = blacklist` (Aips_Blacklist) | ✅ | 통합 `security.threat_intel_matches`(T4) | – |
| I15 | 침해 | 시도 횟수가 많은 공격은? | A `top_table` | `threat_try_count` (Aips_*) | ✅ | 새 | P3 |
| I16 | 장애 | 어느 시그니처가 검사 부하를 일으키나(튜닝)? | – | 시그니처 지연·과탐 비율 | **✗ 필드 없음** — `Aips_Signature_Load` 모듈을 받지 않는다 | – | – (§4.8 MP5) |
| I17 | 보고 | IPS 정책·시그니처 설정을 누가 바꿨나? | – | 관리자·변경 내용 | **✗ 필드 없음** — `Aips_System_Event` 모듈을 받지 않는다 | – | – (§4.8 MP4) |
| I18 | 장애 | IPS CPU·메모리·인터페이스가 한계에 가깝나? | M `line` | `cpu_usage`·`memory_usage`·`session_count` (Aips_System_Resource·Aips_System_Monitor), `interface_name`·`outcome` (Aips_Interface) | ✅ | `ips.device_resources` | P1 |
| I19 | 침해 | 탐지된 패킷·요청 내용은? | A 로그 상세 | 장비 고유 `payload` (Aips_Event·security_ips) | ◐ 장비 고유 필드(원본만). 글자로만 보이고(TC-N2) 내려받기는 권한 검토 필요 | 로그 상세 화면(검색) | P3 |
| I20 | 보고 | 공격 출발 국가는? | R `bar` | `src_country` (threat 롤업) | ✅ | 통합 `dashboard.top_src_countries`(유형 범위로 Report에서만) | – |

정기 보고 (Report › IPS): 상위 공격명·카테고리(I3·I4) **P1**, 고위험 추이(I2) **P1**, 차단율·탐지만(I5) **P1**, 상위 표적(I7) **P1**, 신규 공격명(I9) **P1**, CVE 상위(I10) P2.

### 4.3 DDoS

받는 모듈: `Attack_Start`·`Attack_End`(ddos), `dpxIps`(threat), `bridgePort`·`physicalPort`·`dpxStatus`·`NMS_Performance_Data`·`NMS_Alarm`과 방어 기능 상태 11개(`Threshold-based_Protection_*_Status` 5종, `GeoIP_Filter_Status`, `TCP_Session_Limit`, `Anti-Spoofing_*_Status` 3종, `Signature-based_Protection_Status`)(metrics). **받지 않는 모듈:** `dpxEvent`(관리자 감사).

주의: 공격 로그(`Attack_Start`·`End`)에는 **표적 IP·공격 유형·속도 칸이 없다**(원천 칸: attack_id, zone_name, duration 등 14개). 표적·유형·속도는 탐지 로그 `dpxIps`의 `dst_ip`·`signature`·`threat_rate`를 `threat_attack_id`로 이어서 얻는다(`ddos_attack_state.linked_max_rate`가 이미 그렇게 한다).

| ID | 상황 | 질문 | 메뉴·형태 | 근거 필드 | 확인 | 위젯 | 순위 |
|---|---|---|---|---|---|---|---|
| DD1 | 침해 | **지금 공격받고 있나?** 언제 시작, 어느 존, 최고 속도는? | D `stat`+`list` / M `list` | `ddos_attack_state`(attack_id·max_zone·max_rate·phase_bits·linked_max_rate) | ✅ | `dashboard.ddos_open_band`, `ddos.attack_table`, `dashboard.ddos_open_count` | P1 |
| DD2 | 침해 | 공격 수명 — 시작·끝·지속 시간은? 오래 끄는 공격은? | M `gantt` / A / R | `attack_phase`·`attack_duration_ms`·`event_time` | ✅ | `ddos.attack_timeline`, `ddos.attack_phase_log`, `ddos.attack_duration_p95` | P1 |
| DD3 | 침해 | 어느 존이 피해를 받나(공격 수·트래픽)? | M `bar` / R | `zone` (attack), `threat_zone` (dpxIps), `stat_zone`·`bytes` (bridgePort) | ✅ (공격 존 이름과 카운터 존 이름이 같다는 것은 **추정**, v2 DL1) | `ddos.attacks_by_zone`, `ddos.zone_traffic`, `ddos.zone_detections`, `report.ddos_zone_stats` | P1 |
| DD4 | 침해 | 존 안의 **어느 서버(IP)** 가 표적인가? | M `top_table` / A | `dst_ip`·`threat_attack_id` (dpxIps) | ◐ 공격 로그엔 표적이 없다 — 탐지 로그로만. 시그니처형 탐지는 `attack_id`가 빌 수 있다(예시 값 없음, **추정**) | 새 `ddos.top_targets` | P1 |
| DD5 | 침해 | 어떤 유형·프로토콜의 공격인가? | M `bar` | `signature`·`proto` (dpxIps), `proto`·`outcome` (bridgePort 프로토콜 펼침) | ✅ | `ddos.attack_types`, `ddos.traffic_inout` | P1 |
| DD6 | 침해 | **방어가 효과를 내나** — 통과 vs 차단, 차단 비율은? | M `mirror_area`·`stat` | `outcome`(rx·tx·drop)·`bytes`·`pkts` (bridgePort, 카운터 롤업) | ✅ (tx를 "통과"로 읽는 것은 **추정**, X-Q3) | `ddos.pass_vs_drop`, `ddos.drop_ratio` | P1 |
| DD7 | 침해 | **어느 방어 기능이 얼마나 막았나?** (임계·GeoIP·연결 제한·Anti-Spoofing·시그니처) (v2 DL5) | M `stacked_bar` / R | `module_id`·`outcome = drop`·`bytes`·`pkts`·`stat_zone`·`filter_status` (방어 기능 상태 11개, 카운터 롤업에 `module_id` 차원 있음) | ✅ — v2에서는 "없음"이었으나 A18 PR 2가 11개 모듈을 매핑해 **지금은 있다** | 새 `ddos.drop_by_defense` | P1 |
| DD8 | 침해 | 공격 전·중·후 트래픽·차단은 어떻게 달랐나? (v2 DL1) | A `phase_compare` | `bytes`·`pkts`·`outcome` (bridgePort) + 공격 시작·끝 | ✅ | `ddos.attack_phase_compare` | P1 |
| DD9 | 일상 | 들어오는 트래픽이 평소 대비 큰가? (공격 알람 전 조짐) | D·M `line` 기준선(v2 BL2) | `bytes`·`outcome = rx` (bridgePort, 카운터 롤업 1h) | ✅ | 새 `ddos.inbound_baseline` | P1 |
| DD10 | 침해 | 최고 속도가 탐지 임계값의 몇 배였나? (v2 DL2) | A `top_table` | `threat_rate` (dpxIps), 장비 고유 `threshold_packets`·`threshold_bytes` (dpxIps) | ◐ 임계값은 장비 고유 필드(원본만) | 새 `ddos.rate_vs_threshold` | P2 |
| DD11 | 장애 | 회선이 포화됐나(포트 링크 속도 대비 사용률)? | M `line` | `bytes`·`interval_ms`·`link_speed_mbps`·`interface_name` (physicalPort) | ◐ 필드는 있다. 사용률 = `bytes×8×1000 / interval_ms / (link_speed_mbps×10⁶)`는 행마다 곱·나눗셈이라 지금 `derive`(합의 비율)로 못 그린다(§4.7 CC2). `link_speed_mbps`는 카운터 롤업에 없다 | 새 `ddos.link_utilization` | P2 |
| DD12 | 침해 | 공격 출발지·국가·목적지 포트는? (출발지 위조 가능성 표시) | A `top_table` | `src_ip`·`src_country`·`dst_port` (dpxIps) | ✅ | `ddos.attack_top_sources`, `ddos.attack_top_countries`, `ddos.attack_top_ports` | P1 |
| DD13 | 보고 | 공격 시작부터 차단이 효과를 내기까지 얼마나 걸렸나? (v2 DL3) | A `stat` | 공격 시작 시각 + 첫 `drop > 0` 버킷 | ✅ | 새 `ddos.time_to_mitigate` | P2 |
| DD14 | 침해 | 공격 중 정상 트래픽은 살아남았나? (v2 DL4) | A | tx(통과) 공격 전 대비 | ✅ (DD6과 같은 추정) | DD8 `ddos.attack_phase_compare` 안에서 | – |
| DD15 | 보고 | 같은 존이 반복 표적인가, 공격이 커지는 추세인가? (v2 DL6) | R `line` | `zone`·`max_rate`·월별 공격 수 | ✅ | `ddos.attack_starts_trend` + 새 `ddos.zone_repeat` | P2 |
| DD16 | 장애 | 장비 자원 급증이 트래픽·공격과 함께 움직였나? (v2 DH1) | M `layers` | `cpu_usage`·`session_count` (dpxStatus), `bytes` (bridgePort), 공격 구간 | ✅ | `ddos.health_layers`, `ddos.device_resources` | P1 |
| DD17 | 장애 | 팬·전원·CPU 온도가 정상인가? | M `stat` | 장비 고유 `fan_*`·`cpu_temperature`·`power_status`·`psu_*` (dpxStatus) | ◐ 장비 고유 필드(원본 30일). HA 칸 `ha`는 원천 설명이 "현재 미사용" → HA는 **✗ 필드 없음** | 새 `ddos.hardware_status` | P2 |
| DD18 | 장애 | **포트 링크가 내려갔나, Bypass로 바뀌었나?** (DDoS 장비가 스스로 빠진 상태) | M `list`·`stat` | 장비 고유 `nif_status`·`bypass`·`rx_error_pkts`·`rx_drop_pkts` (physicalPort) | ◐ 장비 고유 필드(원본만). 포트 수가 적어 원본으로 충분하다(추정) | 새 `ddos.port_status` | P1 |
| DD19 | 장애 | 장비가 낸 NMS 알람은? | M `list` | `alarm_uid`·`alarm_message` (NMS_Alarm) | ✅ | 새 `ddos.nms_alarms` | P2 |
| DD20 | 보고 | 존 정책(QoS·DDoS 허용량)을 누가 바꿨나? | – | 관리자·변경 내용 | **✗ 필드 없음** — `dpxEvent` 모듈을 받지 않는다 | – | – (§4.8 MP3) |
| DD21 | 침해 | HTTP Flood가 노린 호스트·경로는? | A `top_table` | `url`(= 원천 path), 장비 고유 `host`·`user_agent` (dpxIps) | ◐ | 새 | P3 |
| DD22 | 침해 | GeoIP 차단이 얼마나 막았나? | M | `outcome = drop` (GeoIP_Filter_Status) | ✅ — 국가별 숫자는 **✗ 필드 없음**(이 상태 로그에 국가 칸이 없다) | DD7 안에서 | – |

정기 보고 (Report › DDoS): 공격 수·총 지속·최고 속도(DD1·DD2) **P1**, 존별 통계(DD3) **P1**, 공격 목록(`ddos.attack_history`) **P1**, 방어 기능별 차단량(DD7) **P1**, 반복 표적·추세(DD15) P2, 방어까지 시간(DD13) P2.

### 4.4 유형 3개 × 메뉴 4개 (완료 기준 표)

> 쉬운 요약: 위 질문을 보드 파일(T3 `<menu>.<type>`)에 나눠 담은 모습이다. 굵은 것이 P1.

| 유형 | `dashboard.<type>` (24h, 상태 요약) | `monitor.<type>` (1h, 실시간 감시) | `analysis.<type>` (깊이 보기) | `report.<type>` (기간 요약) |
|---|---|---|---|---|
| **방화벽** `firewall` | **F1** 허용/차단 기준선, **F7** 새로 열린 포트, F9 처음 본 앱, **F17** VPN 실패 수, **F21** 터널 실패 수 | **F1** EPS, **F2** 차단 출발지, **F3** 차단 포트, **F4** 정책, **F10** 존 흐름, **F11** 스캔·훑기, **F14** 필터 일치, **F15** C&C 단말, **F18** VPN 실패 상위, **F21** 터널, **F26** 자원, F13, F20, F27, F28 | **F12** 차단 뒤 허용, **F22** NAT 거슬러 찾기, **F29** 관리자·설정 변경(지금 `analysis.audit`), F5, F6, F8, F10 새 존 흐름, F23, F30, F24·F25·F31(P3) | **FR1·FR2·FR4·FR5·FR6**, FR3 |
| **IPS** `ips` | **I1** 탐지 기준선, **I3** 카테고리·심각도, **I5** 차단율, **I9** 신규 공격명 | **I2** 고위험, **I4** 상위 공격명, **I5** 고위험 허용, **I7** 표적, **I8** 밖으로 나가는 탐지, **I18** 자원, I13 | **I6** 오탐 의심, **I5** 차단 vs 탐지만(지금 `analysis.ips_block_detect`), I10 CVE, I11·I15·I19(P3) | **I2·I3·I4·I5·I7·I9**, I10 |
| **DDoS** `ddos` | **DD1** 진행 중 공격(통합에서 옮김), **DD9** 인바운드 기준선, DD2 공격 수·지속 | **DD1**, **DD2** 타임라인, **DD3** 존, **DD4** 표적, **DD5** 유형, **DD6** 통과·차단, **DD7** 방어 기능별, **DD16** 자원·공격 겹침, **DD18** 포트·Bypass, DD11, DD17, DD19 | **DD8** 전·중·후(지금 `analysis.attack_detail`), **DD12** 출발지, **DD2** 이력(지금 `analysis.ddos_history`), DD10, DD13, DD21 | **DD1·DD2·DD3·DD7** + `ddos.attack_history`, DD13, DD15 |

메모:
- 지금 `dashboard.overview`의 `firewall`·`ips`·`ddos` 보기와 `monitor.security`의 유형 보기는 위 표의 **D·M 칸으로 그대로 옮긴다**(J39). 새 위젯은 A27이 채운다.
- `analysis.audit`(VPN·관리자 감사)는 근거 모듈이 모두 방화벽(`ssl_vpn_*`·`ipsec_vpn_state`·`system_admin`)이라 **방화벽 Analysis 탭**으로 간다. IPS·DDoS 관리자 감사는 모듈을 받지 않아 비어 있다(I17·DD20).
- 개체 조사(`analysis.target`, 개체 보드 `entity.*`)와 통계 빌더는 통합 탭(T5). 유형 탭에서는 그 유형 조건을 건 채로 연다.

### 4.5 통합 탭에 남길 공통 위젯 (T2)

> 쉬운 요약: 장비를 가로지르는 것만 남기고, 유형 전용은 숫자 하나 + 링크로 줄인다.

| 보드 | 남길 위젯 | 빼서 유형 탭으로 |
|---|---|---|
| `dashboard.overview` | `dashboard.blocked_count`, `dashboard.threat_count`, `dashboard.high_severity_count`, `dashboard.ddos_open_count`(**숫자 + DDoS 탭 링크만**), `dashboard.disconnected_devices`, `dashboard.event_trend`, `dashboard.top_attacks`, `dashboard.top_attack_sources`, `dashboard.top_src_countries`, `dashboard.severity_dist`, `dashboard.device_type_activity`, `dashboard.week_heatmap`, `analysis.source_risk`, `security.new_threat_sources`, **알람 요약(새 — §4.7 CC1)** | `dashboard.ddos_open_band` → `dashboard.ddos`, `ips.new_signatures` → `dashboard.ips` |
| `monitor.overview` (지금 `monitor.security`의 통합 보기) | `dashboard.disconnected_count`, `dashboard.high_severity_count`, `dashboard.ddos_open_count`(숫자 + 링크), `security.device_health`, `security.multi_device_sources`, `security.threat_intel_matches`, `dashboard.top_attack_sources`, **장비 전체 고위험 흐름(새 `security.high_severity_feed`)**, 알람 요약(CC1) | `dashboard.ddos_open_band` → `monitor.ddos`, `ips.high_severity_feed` → `monitor.ips`(통합에는 장비 전체 흐름을 따로 둔다 — 범위가 달라 T4에 걸리지 않는다) |
| `analysis.overview` | 개체 조사(`analysis.target`), 통계 빌더, 다른 유형의 공통 분석(`analysis.malware` — ATP) | `analysis.attack_detail`·`analysis.ddos_history` → `analysis.ddos`, `analysis.ips_block_detect` → `analysis.ips`, `analysis.audit` → `analysis.firewall` |
| `report.overview` (지금 `report.summary`) | `report.blocked_count`, `report.threat_count`, `report.high_severity_count`, `dashboard.ddos_attack_count`(숫자), `dashboard.event_trend`, `dashboard.top_attacks`, `report.top_attackers`, `report.top_countries`, `report.top_targets`, `report.device_daily_logs` | `ddos.attack_history`·`ddos.attack_starts_trend`·`report.ddos_zone_stats` → `report.ddos` |

### 4.6 MVP 필수 (P1) 목록

> 쉬운 요약: 필드가 실제로 있고(✅ 또는 원본으로 충분한 ◐) 질문 가치가 큰 것. **방화벽 21(보고 5 포함) · IPS 10 · DDoS 12** + 통합 1. 이 가운데 **새로 만들 위젯은 13개**(+ 계약 변경 뒤 알람 요약), 나머지는 재사용·이동. IPS·DDoS 보고서 항목은 같은 질문을 Report 기간으로 다시 쓴다.

| 유형 | P1 질문 | 새로 만들 위젯 |
|---|---|---|
| 방화벽 | F1, F2, F3, F4, F7, F10, F11, F12, F14, F15, F17, F18, F21, F22, F26, F29, FR1, FR2, FR4, FR5, FR6 (FR3의 정책 적중 상위 포함) | `fw.denied_then_allowed`, `fw.nat_lookup`, `fw.intel_hits_by_kind`, `fw.cnc_hosts`, `report.fw_allow_deny` |
| IPS | I1, I2, I3, I4, I5, I6, I7, I8, I9, I18 + 보고 I2·I3·I4·I5·I7·I9 | `ips.category_trend`, `ips.high_sev_allowed`, `ips.fp_candidates`, `ips.outbound_sources` |
| DDoS | DD1, DD2, DD3, DD4, DD5, DD6, DD7, DD8, DD9, DD12, DD16, DD18 + 보고 DD1·DD2·DD3·DD7 | `ddos.top_targets`, `ddos.drop_by_defense`, `ddos.inbound_baseline`, `ddos.port_status` |
| 통합 | 알람 요약 | CC1이 정해진 뒤(계약 변경 필요) |

### 4.7 위젯 계약으로 표현되지 않는 것 — 계약 변경 제안

> 쉬운 요약: 지금 `spec/content/widget.schema.json`·`spec/ir`로 못 그리는 것. 계약 우선(AGENTS.md §5.4)이라 구현 전에 spec PR이 먼저다.

| ID | 무엇이 안 되나 | 쓰는 질문 | 제안 | 담당 | 순위 |
|---|---|---|---|---|---|
| **CC1** | 위젯 원천(`source.kind`)이 `stats`·`search`·`device_status`뿐이라 **알람·인시던트를 위젯으로 못 그린다**. T2가 통합 탭에 "알람 요약"을 적었고, 유형 탭에도 "이 유형 알람(`fw.mass_block_same_src`·`ips.high_severity_attack`·`ddos.attack_start`)"이 필요하다 | 통합 알람 요약, 유형 탭 알람 띠 | `source.kind: alerts` — 상태(열림·확인·해소)·심각도·규칙·`applies_to` 장비 유형으로 거르는 목록·건수. 서버 API는 alerting.md의 알람 목록 API를 읽기만 | S(spec/content) + H + J | P1 |
| **CC2** | `derive`는 `ratio`(합 ÷ 합)만 있다. **행마다 곱·나눗셈**(회선 사용률 = bytes×8×1000/interval_ms/(link_speed_mbps×10⁶))을 못 한다 | DD11 | `derive.op: expr`(행 단위 사칙연산, 칸 이름과 상수만) 또는 `op: utilization`(값·간격·용량 세 칸) | S + H | P2 |
| CC3 | 보드 = 메뉴 × 유형 **파일**(T3)인데, 지금 보드 계약은 한 파일 안의 `views`로 탭을 만든다. 여러 파일을 한 탭 줄로 묶는 칸(메뉴·탭 순서·그룹)이 필요할 수 있다 | 전부 | **J39가 판단**(J39 작업 문서: 계약 변경이 필요하면 멈추고 보고). A26은 이 구조를 전제로만 적었다 | J39 → S | (J39) |
| CC4 | 두 카테고리를 **세션으로 잇는** 질의(허용 정책을 지난 세션에서 IPS 탐지 — v2 PE1)가 IR에 없다 | (v2 PE1 — 이 문서에서는 넣지 않음) | IR `join`(같은 `session_id`) — 두 로그의 `session_id`가 같은 세션인지부터 **추정**(어플라이언스 확인) | S12 | P3 |
| CC5 | 연결 **간격의 규칙성**(비콘) 지표가 IR에 없다 | F25 | IR 지표 `stddev`(간격) 또는 화면 계산 | S12 | P3 |

### 4.8 계약은 그대로, 저장·매핑으로 닫히는 것 (참고 — 다른 흐름의 작업 후보)

| ID | 무엇 | 쓰는 질문 | 담당 | 순위 |
|---|---|---|---|---|
| ST1 | `entity_seen_daily`에 traffic `dst_ip`(허용) 추가 — 처음 허용된 목적지 IP | F8 | F(저장) | P2 |
| ST2 | 카운터 롤업에 `stat_policy` 차원(또는 정책 적중 1d 롤업) — 30일 넘게 "안 쓰는 정책" 판단 | F5 | F | P2 |
| ST3 | VPN 접속 상태 표(사용자별 마지막 logon·logoff, `ddos_attack_state`와 같은 방식) | F20 | F | P2 |
| MP1 | `physicalPort` `nif_status`·`bypass`·`rx/tx_error_pkts`·`rx/tx_drop_pkts`를 카테고리 필드로 올리고 카운터 롤업에 넣기 — 지금은 장비 고유 필드라 원본만 | DD18, DD11 | A(schema) | P2 (P1 질문은 원본으로 먼저 만든다) |
| MP2 | `dpxIps` `threshold_packets`·`threshold_bytes`를 카테고리 필드로(`threshold_bytes`는 이미 ddos 카테고리 필드로 정의돼 있지만 dpxIps(threat)에서는 장비 고유) | DD10 | A | P2 |
| MP3 | `dpxEvent` 모듈 매핑(관리자 로그인·존 정책 변경) — `mappings-draft`에 초안 있음 | DD20 | A | P2 |
| MP4 | `Aips_System_Event` 모듈 매핑(관리자·정책 변경) — 초안 있음 | I17 | A | P2 |
| MP5 | `Aips_Signature_Load` 모듈 매핑(시그니처 지연·과탐) — 초안 있음 | I16 | A | P3 |
| MP6 | `dpxStatus` `fan_*`·`cpu_temperature`·`power_status`를 카테고리 필드로 | DD17 | A | P3 |
| MP7 | VPN 출발지 국가 — 원천에 칸이 없다. 수신 때 GeoIP 보강을 할지는 새 결정(단계 2 후보) | F19 | lead | P3 |

---

## 5. 현재 구현과의 차이

| 현재 | 문제 | 바꿀 것 | 작업 후보 |
|---|---|---|---|
| `dashboard.overview` 한 파일에 보기 4개(all·firewall·ips·ddos), 통합 보기 맨 위에 `dashboard.ddos_open_band` | T2·T3 위반 | §4.5대로 나누고 옮김 | J39 |
| `monitor.security` 한 파일에 유형 보기 | T3 | `monitor.<type>`로 | J39 |
| 유형 전용 Analysis 보드(`analysis.attack_detail`·`ddos_history`·`ips_block_detect`·`audit`)가 메뉴 항목 | T5 — 유형 탭으로 | §4.4 Analysis 칸 | J39 |
| `report.summary`에 DDoS 전용 항목 3개 | T2 | `report.ddos`로 | J39(옮김)·A27(채움) |
| 유형 탭에 P1 새 위젯 13개가 없다 | MG-D5 "3종을 최대한 잘" | §4.6 | A27 |
| 알람을 위젯으로 못 그린다 | T2 알람 요약 | CC1 | S → H·J |
| v2 DL5 "방어 기능별 차단 = 없음" | A18 이후 사실과 다름 | DD7로 P1 | A27 (v2 문서 표는 lead가 갱신) |

---

## 6. 결정 기록

| 날짜 | 결정 | 출처 |
|---|---|---|
| 2026-12-24 | 네 메뉴 모두 유형별 특화 콘텐츠를 찾는다 | 사용자 원문 (A26 입력) |
| 2026-12-25 | 탭 구조 T1~T7 | [type-tabs.md](../ui/type-tabs.md) 확정 v1 |
| 2026-12-21 | 3종(방화벽·IPS·DDoS)을 최대한 잘 | MG-D5 |
| 2026-12-25 | **TC-D1** 방화벽의 IPS 기능 로그(`security_ips`)는 IPS 탭에 둔다(보기 `device_types = ["IPS","NGFW"]`, 장비 유형 칩으로 구분) | lead — 사용자 위임 (TC-Q1 추천안) |
| 2026-12-25 | **TC-D2** 방화벽의 내부/외부 방향(F13·F24)은 사설 IP 대역(RFC 1918, IR `cidr` 리터럴)으로 근사하고 근사라고 표시한다. 존마다 내부/외부 지정은 나중 | lead — 사용자 위임 (TC-Q2 추천안) |
| 2026-12-25 | **TC-D3** 포트 링크·Bypass 상태(DD18)는 Monitor에서 장비 고유 필드 원본 조회를 허용한다(TC-N1 예외). MP1 매핑·롤업은 뒤따라 | lead — 사용자 위임 (TC-Q3 추천안) |
| 2026-12-25 | **TC-D4** 알람 위젯(CC1) 전까지 통합 탭의 알람 자리는 Alerts 화면 링크만 둔다 | lead — 사용자 위임 (TC-Q4 추천안) |
| 2026-12-25 | 계약 변경 **CC1**(위젯 원천에 알람 종류)은 MVP 필수 — A27에서 spec PR로 먼저. **CC2**(행 단위 파생 값)는 A27에서 가능하면. CC3은 J39 판단, CC4·CC5는 나중 | lead — 사용자 위임 |
| 2026-12-25 | 이 문서의 판정 기준: 매핑된 필드 = 있음, 장비 고유 필드 = 일부(원본만), 받지 않는 모듈·없는 칸 = 필드 없음 | A26 (이 초안) |

---

## 7. 미결정

> 남은 미결정 없음 — TC-Q1~Q4는 2026-12-25에 추천안대로 결정됐다(§6 TC-D1~D4). 아래는 결정 전 선택지 기록이다.

| ID | 질문 | 선택지 | 추천안 |
|---|---|---|---|
| **TC-D1** (결정 2026-12-25, 추천안) | 방화벽의 IPS 기능 로그(`security_ips`)를 어느 탭에 두나? | (a) IPS 탭(계약 예시 `["IPS","NGFW"]`, v1 monitor.ips와 같음) (b) 방화벽 탭 (c) 둘 다 | **(a)** — 운영자는 "공격"을 IPS 탭에서 찾는다. 방화벽 탭은 정책·트래픽·VPN에 집중. IPS 탭에 장비 유형 칩으로 구분 |
| **TC-D2** (결정 2026-12-25, 추천안) | 방화벽에는 방향 칸이 없다. "내부 → 외부"(F13·F24)를 어떻게 가르나? | (a) 사용자가 수신 설정에서 존마다 내부/외부를 표시 (b) 사설 IP 대역(RFC 1918)으로 근사 (c) 만들지 않음 | **(b) 먼저, 나중에 (a)** — 설정 없이 첫날부터 보인다(P1 설정 없이). IR에 대역 리터럴 `cidr`가 이미 있어(spec/ir §3.8, S28) 콘텐츠만으로 된다. 근사라는 표시를 단다 |
| **TC-D3** (결정 2026-12-25, 추천안) | 장비 고유 필드만 근거인 P1(DD18 포트·Bypass)을 원본 질의로 Monitor에 둬도 되나? (TC-N1) | (a) 원본으로 먼저(포트 수가 적다) (b) MP1 매핑·롤업 뒤에 | **(a)** — 장애 판단에 꼭 필요하고 행 수가 작다. MP1은 뒤따라 |
| **TC-D4** (결정 2026-12-25, 추천안) | 알람 요약(CC1) 전까지 통합 탭의 알람 자리는? | (a) 비워 둔다 (b) Alerts 화면 링크만 | **(b)** |
