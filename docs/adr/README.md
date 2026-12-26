# Architecture Decision Records (ADR)

되돌리기 어려운 아키텍처 결정을 기록한다. 전체 구조는 [target-architecture.md](../target-architecture.md)를 본다.

## 목록

| ADR | 제목 | 상태 | 날짜 |
|---|---|---|---|
| [0001](0001-layered-architecture-and-module-boundaries.md) | 계층 구조와 모듈 경계 | 승인 | 2026-12-20 |
| [0002](0002-organization-tenant-hierarchy.md) | 조직(테넌트) 계층 모델 | 승인 | 2026-12-20 |
| [0003](0003-permission-model.md) | 권한 모델 | 승인 | 2026-12-20 |
| [0004](0004-device-model-and-connector.md) | 장비 모델과 장비 커넥터 | 승인 | 2026-12-20 |
| [0005](0005-postgresql-schema-separation.md) | PostgreSQL 스키마 분리 | 승인 | 2026-12-20 |
| [0006](0006-audit-log-model.md) | 감사로그 모델 | 승인 | 2026-12-20 |
| [0007](0007-job-execution-framework.md) | 작업 실행 프레임워크 | 승인 | 2026-12-20 |
| [0008](0008-api-and-naming-conventions.md) | API 경로·버전과 이름 규칙 | 승인 | 2026-12-20 |
| [0009](0009-data-engine-device-neutrality.md) | 데이터 엔진의 장비 중립성 | 승인 | 2026-12-20 |
| [0010](0010-metadata-store.md) | 메타데이터 저장소 선택과 최소 유지 원칙 | 승인 (일부 대체: 세션 줄 → 0014) | 2026-12-20 |
| [0011](0011-ocsf-conformance.md) | OCSF 준수 방식 (평탄화 저장, 분류 필드, 버전·확장 규칙) | 승인 | 2026-12-03 |
| [0012](0012-primary-log-store.md) | 기본 로그 저장소 선택 (ClickHouse) | 승인 | 2026-12-12 |
| [0013](0013-ingest-language.md) | clips-ingest·clips-forwarder 구현 언어 (Go) | 승인 | 2026-12-18 |
| [0014](0014-server-side-session.md) | 세션은 서버 세션(PostgreSQL)으로 둔다 | 승인 | 2026-12-26 |

> **상태 점검 (2026-12-20):** ADR-0001~0010이 *제안* 상태인 채로 쓰이고 구현돼 있어 코드·계약과 대조했다 → [status-review-2026-12-20.md](status-review-2026-12-20.md). 결정 내용에 틀린 것은 없었고, 미구현은 **④ platform 계층을 아직 열지 않은 것**으로 모인다.

### 추가 작성 후보

이미 [architecture.md](../architecture.md)에서 방향을 정했지만 ADR로 남길 만한 결정:

- 로컬 Journal(tmpfs 기본 + 디스크 spill) 채택, Kafka·Redis 미사용
- OCSF 기반 공통 모델과 3계층 저장(공통, 카테고리, 장비 고유 + 원본) — OCSF 준수 규칙은 ADR-0011
- 프로세스 분리 기준(ingest / realtime / forwarder / server / web / worker)
- capability 기반 환경 차이 처리(환경 분기 금지)
- 정책 객체 모델(공통 정책 모델 필드, 승인 절차, 배포 상태와 drift, 동시 편집): 단계 4 착수 시 (ADR-0010 후속)

## 상태 값

| 상태 | 의미 |
|---|---|
| 제안 (Proposed) | 검토 중 |
| 승인 (Accepted) | 확정. 구현은 이 결정을 따른다 |
| 대체됨 (Superseded by NNNN) | 새 ADR로 바뀜. 기존 문서는 지우지 않는다 |
| 폐기 (Deprecated) | 더 이상 유효하지 않음 |

## 작성 규칙

- 파일명: `NNNN-kebab-case-title.md`
- 한 ADR에는 결정 하나. 분량은 반 페이지에서 한 페이지
- 승인된 ADR은 고치지 않는다. 바꿔야 하면 새 ADR을 쓰고 기존 ADR을 "대체됨"으로 표시한다

## 템플릿

```markdown
# ADR-NNNN: 제목

- 상태: 제안
- 날짜: YYYY-MM-DD
- 관련: ADR-XXXX

## 배경
왜 이 결정이 필요한가. 제약 조건.

## 결정
무엇을 하기로 했는가.

## 결과
좋아지는 점, 감수할 점, 후속 작업.

## 검토한 대안
대안과 채택하지 않은 이유.
```
