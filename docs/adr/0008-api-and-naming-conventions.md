# ADR-0008: API 경로·버전과 이름 규칙

- 상태: 승인 (2026-12-20)
- 승인 근거: [status-review-2026-12-20.md](status-review-2026-12-20.md) — 코드·계약 대조. 경로·오류·페이징·추적·패키지·설정 키 모두 지켜진다
- 날짜: 2026-12-01
- 관련: ADR-0001, ADR-0003, ADR-0005

## 배경

clips의 API를 쓰는 쪽은 여럿이다.
- web
- AI(clips-worker)
- 외부 연동(EDR, XDR, SOAR)
- 추후 SASE 콘솔

API와 코드 이름에 제품명(`clips`)이나 화면 구조가 섞이면, 공통 모듈을 다른 제품에서 재사용하기 어렵다. 외부 연동 API는 한번 공개하면 바꾸기 어렵다.

## 결정

### API 경로

| 구분 | 경로 | 예 |
|---|---|---|
| 플랫폼 공통 | `/api/v1/<리소스>` | `/api/v1/orgs`, `/api/v1/users`, `/api/v1/roles`, `/api/v1/jobs`, `/api/v1/audit-events` |
| 장비 | `/api/v1/devices...` | `/api/v1/devices`, `/api/v1/devices/{id}/status` |
| 데이터 플랫폼 | `/api/v1/logs`, `/api/v1/stats`, `/api/v1/alerts`, `/api/v1/entities` | `/api/v1/logs/search` |
| 제품 앱 | `/api/v1/<리소스>` | `/api/v1/dashboards`, `/api/v1/reports`, `/api/v1/policies`(추후) |
| 화면 전용 조합 | `/api/ui/...` | 여러 리소스를 묶은 화면 전용 응답. **외부에 공개하지 않음** |
| 내부 프로세스 간 | `/internal/...` | ingest·realtime 내부 API. 외부 노출 금지, mTLS 또는 Unix socket |

- 리소스 이름은 제품명이 아니라 **도메인 명사**로 짓는다(`clips` 사용 금지).
- 권한 문자열(ADR-0003)의 도메인·리소스와 API 리소스 이름을 맞춘다.

### 버전과 호환성

- URL에 메이저 버전을 둔다(`/v1`). 같은 버전 안에서는 **추가만 허용**한다(필드·엔드포인트 추가).
- 호환되지 않는 변경은 새 메이저 버전으로 한다. 이전 버전은 공지된 기간 동안 유지한다.
- **명세 우선:** `spec/`의 OpenAPI 명세로 서버 코드와 클라이언트를 생성한다.

### 공통 규약

| 항목 | 규칙 |
|---|---|
| 오류 형식 | RFC 9457 (`application/problem+json`) |
| 페이징 | 커서 기반(`cursor`, `limit`) |
| 시간 | RFC 3339, UTC로 저장하고 표시할 때 타임존 변환 |
| 요청 추적 | `X-Request-Id`. 감사로그(ADR-0006)와 연결 |
| 인증 | 사용자는 세션 또는 JWT, 외부 연동은 OAuth2 client credentials 또는 API 키 |
| 제한 | 클라이언트별 rate limit |

### 이름 규칙

| 대상 | 규칙 | 예 |
|---|---|---|
| server 모듈 | 계층 접두어 + 도메인 | `platform-authz`, `device-connector`, `data-query`, `app-visibility-search` |
| Java 패키지 | `<회사 도메인>.<계층>.<도메인>` | `<company>.platform.authz`, `<company>.data.query`, `<company>.app.visibility` |
| PostgreSQL 스키마 | ADR-0005 | `platform`, `device`, `data`, `visibility`, `policy` |
| 설정 키 | 계층·도메인 네임스페이스 | `platform.auth.*`, `device.connector.*`, `data.journal.*` |
| 제품명 사용 | **배포물과 제품 앱에만** 쓴다 | 실행 파일 `clips-server`, 패키지 `clips-*.rpm` |

## 결과

**좋아지는 점**
- 공통 모듈과 API를 SASE 콘솔에서 이름 변경 없이 재사용한다.
- 외부 연동 API의 호환성이 관리된다.
- API, 권한, DB, 설정의 이름이 일관된다.

**감수할 점**
- 명세 우선 개발과 버전 관리 규율이 필요하다.
- 기존 Java server 코드의 패키지·경로를 정리해야 할 수 있다.

**후속 작업**
- `spec/openapi` 골격과 코드 생성 설정
- 기존 server 코드의 패키지·API 경로 현황 조사

## 검토한 대안

| 대안 | 채택하지 않은 이유 |
|---|---|
| 제품명 기반 경로(`/clips/api/...`) | 공통 영역 재사용 시 이름이 어색해지고 변경 비용 발생 |
| 화면 단위 API | 외부 연동, AI, 다른 제품에서 재사용 불가 |
| 헤더 기반 버전 | 디버깅과 문서화가 어렵고 외부 연동처가 실수하기 쉬움 |
