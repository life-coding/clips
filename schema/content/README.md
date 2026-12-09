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
| `dashboard.overview` (Dashboard 10) | D1 차단, D2 위협 탐지, D3 고위험, D4 DDoS 공격(기간 내), D5 이벤트 추이, D7 상위 공격, D8 상위 출발지 국가(표) |
| `monitor.firewall` (Monitor 20, NGFW) | M-FW1 허용/차단 추이, M-FW3 상위 차단 출발지, M-FW6 존 간 흐름 |
| `monitor.ips` (Monitor 30, IPS·NGFW) | M-IPS1 탐지 추이, M-IPS3 상위 공격명, M-IPS6 고위험 탐지 흐름 |
| `monitor.ddos` (Monitor 40, DDOS) | M-DD1 공격 타임라인(A13b), M-DD2 진행 중 공격(`row_filter`), M-DD3 공격 유형, M-DD4 존별 공격(`zone`)·탐지(`threat_zone`)(A13b), M-DD5·DD6 metrics 최종 모양 + **저장 전 자리표시**(`requires: store.category.metrics`) |
| `analysis.target` (Analysis 10) | A-T1 대상 조사: 장비별 시간축, 장비·카테고리·조치, 공격명, 목적지 포트 |
| `analysis.ddos_history` (Analysis 20, DDOS) | A-DD3 공격 이력: 공격 목록, 존별 공격 수, 공격 유형 |

빠진 것과 이유는 [docs/plan/tasks/A13.md](../../docs/plan/tasks/A13.md)·[A13b.md](../../docs/plan/tasks/A13b.md)에 있다.
