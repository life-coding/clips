# Clips 아키텍처

## 1. 설계 목표
- **유지보수성**: 도메인과 인프라를 분리(헥사고날)해 변경 파급을 격리.
- **확장성**: 새 수집 소스·AI 공급자·전달 채널을 "모듈 추가"로 붙인다.
- **SaaS 준비**: 멀티테넌시, 웹/워커 분리, 사용량 미터링을 처음부터 전제.

## 2. 아키텍처 스타일
**모듈형 모놀리식(Modular Monolith) + 포트&어댑터(Hexagonal)**
- 단일 배포 단위로 시작하되 패키지 경계를 명확히 → 추후 서비스 분리 가능.
- 마이크로서비스의 운영 복잡도를 초기에 피하면서 확장 경로를 확보.

```
            ┌──────────────────────────── inbound adapters ───────────────────────────┐
            │   clips_api (FastAPI REST)            apps/worker (스케줄러 트리거)        │
            └───────────────┬──────────────────────────────┬──────────────────────────┘
                            ▼                              ▼
            ┌──────────────────────────────────────────────────────────────────────────┐
            │                          clips_core (도메인 + 포트)                          │
            │   엔티티: Tenant, User, Topic, Source, CollectedItem,                       │
            │           ReportRun, Report, StarSnapshot                                   │
            │   포트(인터페이스): Collector, Summarizer, ReportRepository,                 │
            │                    TopicRepository, Notifier, Clock                         │
            │   도메인 서비스: ReportPipeline, ScheduleCalculator, TrendCalculator …       │
            └───────────────┬───────────────┬───────────────┬───────────────┬────────────┘
                            ▼               ▼               ▼               ▼
            ┌──────── outbound adapters (포트 구현) ───────────────────────────────────────┐
            │ clips_collectors   clips_ai         clips_persistence    clips_report(render) │
            │ (GitHub/RSS)       (Claude)         (SQLAlchemy/PG)       (markdown→HTML)      │
            └──────────────────────────────────────────────────────────────────────────────┘
```

## 3. 패키지(서브모듈) 책임

| 패키지 | 책임 | 의존 |
|--------|------|------|
| **clips_core** | 순수 도메인. 엔티티·값객체·**포트 인터페이스**·도메인 서비스. 인프라 무의존 | (pydantic만) |
| **clips_collectors** | `Collector` 포트 구현: GitHubTrending·StarSnapshot·RSS. 레지스트리/팩토리 | core, httpx, feedparser |
| **clips_ai** | `Summarizer` 포트 구현: Claude. 프롬프트 빌더·맵리듀스·토큰/비용 제어 | core, anthropic |
| **clips_report** | 파이프라인 오케스트레이션, 중복제거·관련도필터·추이계산, HTML 렌더 | core |
| **clips_persistence** | SQLAlchemy 모델·리포지토리(포트 구현)·Alembic 마이그레이션·테넌트 격리 | core, sqlalchemy, alembic |
| **clips_scheduler** | due-topic 폴러·ScheduleCalculator·워커 잡 정의 | core, apscheduler |
| **clips_api** | FastAPI 라우터·DI 조립·인증·테넌트 컨텍스트 미들웨어 | 모든 어댑터 |

**apps**
- `apps/api`: uvicorn 으로 FastAPI 기동(웹/REST).
- `apps/worker`: 스케줄러+수집 워커(웹과 별도 프로세스 → 독립 스케일).

## 4. 핵심 파이프라인 (Topic 1회 실행)
```
Schedule(due) → Collect(병렬·레이트리밋) → Enrich(중복제거·추이·관련도)
              → Summarize(Claude, 맵리듀스) → Render(HTML) → Persist → (Deliver: 추후 이메일)
```
- **Collect**: 소스별 Collector 병렬 실행, 캐시·ETag, 부분 실패 허용.
- **Enrich**: `externalId` 중복제거, `StarSnapshot` 조인해 별 증감/급상승 계산, 키워드 관련도 필터.
- **Summarize**: 항목 과다 시 소스별 1차 요약(Haiku) → 전체 종합(Sonnet/Opus). 구조화 JSON 출력.
- **Render**: JSON → FreeMarker 아닌 **서버 마크다운→HTML** 또는 프론트 렌더용 구조화 데이터.
- **Persist**: `Report`·`ReportRun` 저장 → 웹 뷰어 게시.

## 5. 도메인 모델 (요약)
- **Tenant**: 조직(SaaS 테넌트). 모든 데이터의 격리 단위.
- **User**: 테넌트 소속 사용자(인증·수신자).
- **Topic**: 보고 주제. name, category, schedule(freq/time/tz), sources[], recipients[], ai_instructions, enabled, next_run_at.
- **Source**: 수집 소스 설정. type + params(JSON).
- **CollectedItem**: 정규화 수집 항목. external_id, title, url, excerpt, published_at, metrics(JSON).
- **StarSnapshot**: repo별 일별 별 스냅샷(추이 계산용).
- **ReportRun**: 실행 이력. status, period, started/finished, token_usage, error.
- **Report**: 생성 보고서. title, period_label, sections(JSON), html, summary, created_at.

## 6. 멀티테넌시 (SaaS)
- 모든 도메인 테이블에 `tenant_id`(FK). 리포지토리에서 **항상** 테넌트 스코프 강제.
- API: 요청 컨텍스트에 tenant 주입(미들웨어). 단일 테넌트로 시작 → 가입/조직 추가 시 확장.
- 격리 강화 경로: 애플리케이션 필터 → PostgreSQL RLS → (대형 고객) 스키마/DB 분리.

## 7. 보안·운영
- **인증/인가**: OAuth2 + JWT, 조직-사용자-역할(RBAC). (SaaS 단계에서 도입)
- **시크릿**: `.env`/시크릿 매니저. 키 로테이션 고려.
- **사용량 미터링**: 실행 수·토큰 사용량 기록 → 과금/쿼터 기반.
- **관측성**: 구조적 로깅(JSON), 요청/잡 추적 ID, ReportRun 상태로 파이프라인 가시화.
- **회복력**: 외부 호출 재시도·백오프, 캐시, 부분 실패 격리.

## 8. 기술 결정 로그
| 결정 | 선택 | 이유 |
|------|------|------|
| 백엔드 언어 | Python/FastAPI | AI·수집 생태계 적합, 빠른 반복, IO 바운드 워크로드 |
| 프론트 | React+Vite+TS | 추이 차트·라이브 상태 등 인터랙티브 대시보드, 독립 모듈 |
| DB | PostgreSQL | 트랜잭션·JSON·RLS·SaaS 확장성 |
| AI | Claude | 한국어 장문 보고 품질, 모델 티어링으로 비용 제어 |
| 구조 | 모듈형 모놀리식 | 초기 단순성 + 추후 분리 경로 |
| 스케줄 | APScheduler→Celery | MVP 단순, 스케일 시 분산 |
