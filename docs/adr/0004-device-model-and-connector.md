# ADR-0004: 장비 모델과 장비 커넥터

- 상태: 승인 (2026-12-20)
- 승인 근거: [status-review-2026-12-20.md](status-review-2026-12-20.md) — 코드·계약 대조. 장비 대장과 로그 매칭은 구현됐다. 능력·커넥터·SecretStore는 단계 3
- 날짜: 2026-12-01
- 관련: ADR-0002, ADR-0007, ADR-0009

## 배경

장비와 관련된 기능이 단계별로 늘어난다.
- 현재: 로그로 장비 식별, 장비 상태 조회, 장비 API로 로그 전송 설정 자동 적용
- 정책 관리(추후): 설정 가져오기, 정책 배포, 설정 변경 감지(drift)
- SaaS / Edge(추후): 고객 내부망 장비와 Edge를 거쳐 통신
- SASE(추후): PoP, Edge 장비, 에이전트 관리

장비 통신을 기능마다 따로 구현하면 인증정보 관리, 연결 방식, 재시도가 중복되고 보안 통제가 흩어진다.

## 결정

1. **장비 모델**(`device` 스키마)

   | 항목 | 내용 |
   |---|---|
   | 식별 | `device_id`, `tenant_id`, `site_id`(ADR-0002), 장비 종류(XTG, TG, AIPS, DPX, TMS, MDS, EPP, 외부, 추후 SASE 요소), 모델, 펌웨어 버전, 시리얼 |
   | 로그 매칭 | 로그 헤더의 장비 ID(예: `0215b3`), 출발지 IP 목록 |
   | 관리 연결 | 관리 주소, 연결 방식, **인증정보 참조**(SecretStore 키. 값은 저장하지 않음) |
   | 능력 | 장비가 지원하는 기능: `status.read`, `logging.configure`, `config.pull`, `policy.deploy` 등 |
   | 분류 | 그룹, 라벨 |

2. **장비 커넥터**는 기능(capability) 단위 인터페이스로 정의한다.

   ```
   DeviceConnector
     status.read          getStatus()
     logging.configure    configureLogging(targets)
     config.pull          pullConfig()            (추후)
     policy.deploy        deployPolicy(changeSet) (추후)
   ```

   - 구현은 **장비 종류와 펌웨어 버전별 드라이버 플러그인**으로 둔다.
   - 호출하는 쪽은 장비 종류를 모른다. 먼저 능력을 확인한 뒤 호출한다.

3. **연결 경로**를 추상화한다.

   | 경로 | 사용 환경 | 방식 |
   |---|---|---|
   | Direct | 온프레미스 | server가 장비 관리 API를 직접 호출 |
   | Relay (Edge) | SaaS | Cloud → Edge가 먼저 열어 둔 아웃바운드 mTLS 채널 → Edge가 장비 호출. **고객망으로 들어오는 인바운드 연결을 열지 않는다** |
   | Device-initiated | SaaS(장비 직접 연결) | 장비가 Cloud에 연결해 명령을 받아감(펌웨어 지원 필요) |

4. 장비 작업(로그 설정 적용, 추후 정책 배포)은 **작업 실행 프레임워크**(ADR-0007)로 실행한다. 장비별 결과, 재시도, 부분 실패를 일관되게 처리한다.
5. 인증정보는 SecretStore에만 둔다. 커넥터 실행 시점에만 꺼내 쓰고, 로그와 감사로그에는 남기지 않는다.
6. 모든 장비 작업은 감사로그(ADR-0006)를 남긴다.

## 결과

**좋아지는 점**
- 정책 관리는 커넥터에 `policy.deploy`, `config.pull` 드라이버만 추가하면 된다.
- SaaS에서도 같은 커넥터 인터페이스를 Relay 경로로 사용한다.
- 인증정보와 장비 통신 보안 통제가 한 곳에 모인다.

**감수할 점**
- 드라이버 플러그인 구조와 능력 모델을 초기에 설계해야 한다.
- 펌웨어 버전별 드라이버를 관리해야 한다.

**후속 작업**
- `device-registry`, `device-connector` 모듈 골격
- XTG·DPX의 `status.read`, `logging.configure` 드라이버(MVP)
- Edge Relay 채널 설계(SaaS 단계)

## 검토한 대안

| 대안 | 채택하지 않은 이유 |
|---|---|
| 기능별로 장비 통신을 개별 구현 | 인증정보·재시도·보안 통제 중복, 정책 관리 추가 시 재작성 |
| SaaS에서 Cloud가 고객 장비로 직접 인바운드 연결 | 고객 방화벽 정책상 수용하기 어렵고 공격면이 커짐 |
