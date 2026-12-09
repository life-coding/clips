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
