# device-registry — 장비 대장

장비·식별 키·HTTP 수집 토큰의 저장과 검사. 작업 문서: [H9](../../../docs/plan/tasks/H9.md).
명세: [ingest-config.md](../../../docs/spec/ingest-config.md) §4.2·§4.4, 계약: [device-registry.yaml](../../../spec/openapi/device-registry.yaml).

- PostgreSQL `device` 스키마의 유일한 주인이다(ADR-0005 규칙 2). 마이그레이션은 `db/device/`, 이력 표는 `device.schema_history`(Flyway).
- HTTP·JSON을 모른다. 응답 모양은 app-visibility-ops가 만든다.
- 장비 계층이라 data 계층을 볼 수 없다(ADR-0001). 설정 리비전(`ConfigChangeLog`)과 장비 유형·로그 유형 대장(`DeviceReferences`)은
  이 모듈이 인터페이스만 정하고 data-ingest-config가 구현한다.

| 클래스 | 하는 일 |
|---|---|
| `DeviceRegistry` | 목록·조회·등록·수정·삭제됨 표시·토큰 발급·폐기. 쓰기마다 설정 잠금 → 검사 → 쓰기 → 리비전 +1 → 커밋 → 대기자 깨우기 |
| `NormalizedSpec`, `IpAddresses` | 본문 검사·정규화(IP RFC 5952, IPv4-mapped → IPv4, CIDR 네트워크 주소, 호스트 이름·헤더 ID 소문자 비교, 같은 장비 안 중복 합치기, 32개 상한, 식별 방법 조건, 시간대) |
| `DeviceTokens` | 원문 32바이트 CSPRNG base64url(43자), 저장은 SHA-256 16진수. 원문은 발급 응답에만 |
| `DeviceStore` | SQL(값은 모두 바인딩) |

삭제는 행을 지우지 않는다(`deleted_at`): 키 행을 지워 키를 풀고, 토큰을 폐기하고, 이름을 유일성 검사에서 뺀다. 번호는 다시 쓰지 않는다.
테스트는 DB 없이 도는 단위 테스트뿐이다. DB가 필요한 검사는 data-ingest-config `IngestConfigIT`가 리비전과 함께 띄워 본다.
