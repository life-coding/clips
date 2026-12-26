# schema/content — 보안 콘텐츠 팩 (위젯·화면·상수)

장비별 화면 지식(Dashboard·Monitor·Analysis 위젯과 화면 배치)을 **코드가 아니라 이 디렉터리의 파일**로 둔다
(docs/spec/security-content.md SC-D1, ADR-0009). 엔진·server·화면에는 장비 유형 분기가 없다.

| 파일 | 형식 | 누가 |
|---|---|---|
| `constants.json` | [spec/content/constants.schema.json](../../spec/content/constants.schema.json) | A13 |
| `widgets/<id>.json` | [spec/content/widget.schema.json](../../spec/content/widget.schema.json) | A13 |
| `boards/<id>.json` | [spec/content/board.schema.json](../../spec/content/board.schema.json) | A13 |

- 형식·뜻·조립 규칙·검사 규칙(V0~V11)은 [spec/content/README.md](../../spec/content/README.md)가 원본이다. 예제는 `spec/content/examples/`.
- 검사: 모양은 `go test ./spec/verify/...`(`TestContentFilesValidate`), 뜻은 생성기 `ContentPack`(`./gradlew :schema:generator:generate`·`build`).
- 이 디렉터리가 있으면 생성기가 검사를 돌리고 묶음 생성물 `gen/json/content-pack.json`(spec/content/README.md §7)을 만든다.
  원천을 고치면 `./gradlew :schema:generator:generate`로 묶음을 다시 만들어 함께 커밋한다(최신성 검사).
  `pack_version` = 원천 전체(`{"boards", "constants", "widgets"}` 객체)의 RFC 8785 정규화 바이트의 SHA-256.

## 지금 화면 구조 — 탭 보드 (J39, type-tabs T1~T7)

네 메뉴 모두 같은 탭 줄 **[통합] [방화벽] [IPS] [DDoS] …**이고 탭 하나 = 보드 파일 하나다(`menu.tab`, spec/content/README.md §4.34).
통합 탭에는 장비를 가로지르는 공통 질문만 둔다(T2). 장비가 등록되지 않은 유형의 탭은 숨는다(T7). 아래 "1차 콘텐츠" 표는 처음 만든 때의 기록이다.

| 메뉴 | 통합 (`overview`) | 방화벽 (`firewall`, NGFW) | IPS (`ips`, IPS·NGFW) | DDoS (`ddos`, DDOS) | 그 밖 |
|---|---|---|---|---|---|
| Dashboard (24h) | `dashboard.overview` | `dashboard.firewall` | `dashboard.ips` | `dashboard.ddos` (머리 숫자: 진행 중 공격) | – |
| Monitor › 보안 관제 (1h) | `monitor.overview` (머리 숫자: 끊긴 장비) | `monitor.firewall` ("!" 기준선) | `monitor.ips` (15분 고위험) | `monitor.ddos` (진행 중 공격) | – |
| Analysis | 내장 조사 화면(T5 — 통합 탭 보드 없음) | `analysis.audit` (VPN·관리자 감사) | – | `analysis.ddos_history` | `atp`: `analysis.malware` |
| Report | `report.summary` | – | – | `report.ddos` | – |

옛 보드에서 옮긴 것: `dashboard.overview`의 보기 4개 → 보드 4개, `monitor.security`의 보기 4개 → `monitor.*` 4개(파일 삭제), `report.summary`의
DDoS 구역(공격 목록·시작 추이·존별 통계) → `report.ddos`. 통합 보기 맨 위의 진행 중 DDoS 띠(`dashboard.ddos_open_band`)는 DDoS 탭에만 남는다.

## 1차 콘텐츠 (A13)

| 화면 (메뉴) | 위젯 (명세 번호) |
|---|---|
| `dashboard.overview` (Dashboard 10) | D12 진행 중 DDoS 띠(A14), D1 차단, D2 위협 탐지, D3 고위험, D4 DDoS 공격 "진행 중 N / 기간 내 M"(A14, 타일 둘), D5 이벤트 추이, D7 상위 공격, D8 상위 출발지 국가(표); 2차(A15): D6 위험도 분포, D9 상위 공격 출발지 IP(원본), D10 장비 유형별 활동, D11 수신이 끊긴 장비 |
| `monitor.firewall` (Monitor 20, NGFW) | M-FW1 허용/차단 추이, M-FW3 상위 차단 출발지, M-FW6 존 간 흐름; 2차(A15): M-FW2 타일 3, M-FW4 차단 목적지 포트, M-FW5 상위 정책, M-FW8 장비 자원 |
| `monitor.ips` (Monitor 30, IPS·NGFW) | M-IPS1 탐지 추이, M-IPS3 상위 공격명, M-IPS6 고위험 탐지 흐름; 2차(A15): M-IPS2 타일 3, M-IPS4 상위 공격자, M-IPS5 상위 표적, M-IPS7 방향별 탐지, M-IPS8 검사 트래픽 대비 탐지 + 장비 자원 |
| `monitor.ddos` (Monitor 40, DDOS) | M-DD1 공격 타임라인·M-DD2 진행 중 공격(공격 단위 행 `from: attacks`, `attack_state = open` — A14), M-DD3 공격 유형, M-DD4 존별 공격(공격 행 `zone`)·탐지(`threat_zone`), M-DD5·DD6 카운터(모듈 `bridgePort`, A14; `requires: store.category.metrics`); 2차(A15): M-DD7 통과 vs 차단, M-DD8 존별 공격 속도, M-DD9 장비 자원 |
| `analysis.target` (Analysis 10) | A-T1 대상 조사: 장비별 시간축, 장비·카테고리·조치, 공격명, 목적지 포트 |
| `analysis.ddos_history` (Analysis 20, DDOS) | A-DD3 공격 이력: 공격 목록·존별 공격 수(공격 단위 행, A14), 공격 유형 |
| `analysis.attack_detail` (메뉴 없음, DDOS) | A-DD1 공격 상세(A14): 요약 카드, 공격 속도 추이(dpxIps `attack_rate`), 단계 로그, 상위 출발지·국가·포트, 공격 유형, 장비 전체 트래픽(`ignore_params`). 인자 `attack` = `attack_id`·`threat_attack_id` |
| `analysis.ips_block_detect` (메뉴 없음) | A-IPS1 차단 vs 탐지만(A15): 탐지 추이, 공격명 × 조치 × 위험도. D2 타일에서 연다 |

빠진 것과 이유는 [docs/plan/tasks/A13.md](../../docs/plan/tasks/A13.md)·[A13b.md](../../docs/plan/tasks/A13b.md)·[A14.md](../../docs/plan/tasks/A14.md)·[A15.md](../../docs/plan/tasks/A15.md)에 있다.

원천 `from: attacks`(공격 단위 행)의 필드 목록은 [spec/ir/sources.json](../../spec/ir/sources.json)이 소유한다. 생성기는 스키마 디렉터리 옆의
`spec/ir/sources.json`을 읽어 그 위젯을 검사한다(A14).

## 기본 알람 룰 (A24)

| 파일 | 형식 | 검사 |
|---|---|---|
| `alerts/<id>.json` | [spec/content/alert-rule.schema.json](../../spec/content/alert-rule.schema.json) (spec/content/README.md §4.33) | 모양: Go `TestContentFilesValidate`. 뜻(V33): 생성기 `AlertRules` |
| `alert-samples/<id>.json` | 골든 표본(아래) | `AlertRulesGoldenTest` |

생성물: `gen/json/alert-rules.json`(`rules` = id → 원천, 정렬). server(H30 `BuiltinRules`)가 클래스패스 리소스 `SchemaResources.ALERT_RULES`로 읽는다.
콘텐츠 팩 묶음(`content-pack.json`)과 따로 둔 이유: 그 묶음의 멤버·`pack_version`은 spec(README §7)이 정하고 server 콘텐츠 API는 모르는 멤버를 거절한다.

| id | 종류 | 무엇 | 근거 |
|---|---|---|---|
| `sys.device_log_gap`·`sys.disk_low`·`sys.ingest_backlog`·`sys.process_down`·`sys.realtime_lag`·`sys.notify_failure` | health | 시스템 장애 6 | alerting.md §4.4.1 #1~6 |
| `fw.mass_block_same_src` | realtime | NGFW `category = traffic` ∧ `action = deny`, 1분 1,000건, 출발지 IP별 | #7. traffic_deny·traffic_blacklist 매핑 |
| `ips.high_severity_attack` | realtime | IPS `category = threat` ∧ `severity ≥ 4`, 1건, 공격명 × 출발지 IP | #8. Aips_Event·Aips_Blacklist 매핑(aips_priority) |
| `ddos.attack_start` | realtime | DDOS `attack_phase = start`, 1건, zone별. 종료(`end`)는 `clear_filter` | #9. Attack_Start·Attack_End 매핑 |
| `sys.forward_disconnected`·`sys.forward_hold_high`·`sys.forward_gap`·`sys.forwarder_down` | health | 전송 기본 알람 4 | forwarding.md §4.12·FW-D11 |
| `sys.audit_backlog` | health | 감사 기록 적체(아웃박스 10,000건 또는 10분, `audit.backlog`) | access.md §4.4.3·AC-R21 (P5) |
| `sys.retention_early_delete` | health | 디스크 상한이 보관 기간이 지나지 않은 날의 로그를 지움(`store.retention_early_delete`, 자동 해결 안 함 — 디스크를 늘리거나 보관 기간을 줄인다) | mvp-goals ST-G3 (FX11) |
| `sys.rollup_error` | health | 롤업(MV) 오류로 통계 숫자에 빠진 블록이 생김(`store.rollup_error`, 자동 해결 안 함 — `clips-ctl rollup recompute`로 고친다) | mvp-gap PA-4 (H39) |

**새 장비 유형을 더할 때 코드 변경이 필요 없다(AN-K3, ADR-0009).** 장비 지식은 `applies_to`(장비 유형 이름)와 IR의 필드·값에만 있다.
엔진은 `applies_to`를 `device_type in [코드…]`로만 쓴다. 새 유형의 대표 위협 알람은 `alerts/<묶음>.<이름>.json`과 `alert-samples/` 표본을 더하고
`./gradlew :schema:generator:generate`로 묶음을 다시 만들면 끝이다. 생성기는 그 유형 모듈(원천 `device`)의 카테고리 필드·장비 칸으로
필드가 실제로 있는지 계산하므로 생성기 코드도 고치지 않는다. 장애 판정(`health.check`)을 새로 더할 때만 server 코드와 생성기 `AlertRules.HEALTH_CHECKS`를 고친다.

생성기 검사(V33): 파일 이름 = id, `user.` 묶음 금지, 종류별 칸 조합, 위협 룰 자동 해결 금지, `applies_to`가 사전에 있음,
필드가 **목록의 모든** 장비 유형에서 쓸 수 있음(`"*"`면 공통 필드만)·별칭·주입 필드 거절·리터럴 타입, realtime은 창 ≤ 15분·`group_by` ≤ 2·
IR이 alerting.md §4.3.2 범위(정규식 거절 — AL-D21, 와일드카드는 앞 고정 + 끝 `*` 하나), periodic `evaluate_every` ≥ 10초,
장애 판정 이름·대상·인자 이름·`levels` 사용 여부·오름차순.

**골든 표본** `alert-samples/<id>.json`: 로그 룰(realtime·periodic)마다 `count`(셈에 들어감)·`ignore`(안 들어감)·(`clear_filter`가 있으면) `clear` 표본이 하나 이상.
표본 로그 = 모듈 골든 `schema/golden/<from>/expected.json`(log-schema.json `example`에서 만든 정규화 레코드) + `set`(가짜 값 덮어쓰기).
한 건 판정(applies_to + filter)만 본다 — 건수 임계·창·묶기는 realtime 엔진 몫이고, realtime도 같은 파일로 자기 평가기를 대조할 수 있다.
