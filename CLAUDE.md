# Clips — AI 브리핑 비서 (CLAUDE.md)

## 프로젝트 개요
Clips는 사용자가 **주제·키워드·주기**를 등록해두면, 시스템이 자동으로 정보를 수집 →
AI(Claude)로 요약·정리 → 보고서를 생성해 **전용 웹**(추후 이메일)으로 전달하는
**AI 비서형 자동 보고서 서비스**다. "사장님께 매일 보고하는 비서"가 컨셉이며,
개발 기술 도메인으로 시작해 추후 여러 분야로 확장하고 **SaaS 상용 서비스**로 발전시킨다.

## 기술 스택
- **백엔드**: Python 3.12, FastAPI, SQLAlchemy 2.0(async), Alembic, Pydantic v2
- **프론트엔드**: React 18, Vite, TypeScript, TanStack Query, React Router, Recharts
- **DB**: PostgreSQL (개발은 Docker Compose 로 기동)
- **AI**: Anthropic Claude (Haiku→Sonnet/Opus 티어링)
- **수집**: httpx(async), feedparser(RSS), GitHub REST/GraphQL API
- **스케줄/워커**: APScheduler (MVP) → Celery+Redis (스케일)
- **패키지/의존성**: uv 워크스페이스 (모노레포 멀티패키지)
- **컨테이너**: Docker / Docker Compose

## 아키텍처 한눈에
**모듈형 모놀리식 + 헥사고날(포트&어댑터) + 멀티테넌시(SaaS 준비)**
- `clips_core` 가 도메인 모델과 포트(인터페이스)를 정의하고,
  수집/AI/영속성/웹 어댑터가 이를 구현한다.
- **API 프로세스**와 **워커 프로세스**를 분리해 수평 확장 가능.
- 모든 도메인 엔티티에 `tenant_id` 를 두어 테넌트 격리.

자세한 내용은 [`ARCHITECTURE.md`](./ARCHITECTURE.md), 단계 계획은 [`PLAN.md`](./PLAN.md) 참조.

## 모노레포 구조
```
clips/
├── backend/
│   ├── packages/            # 도메인·어댑터 패키지(서브모듈)
│   │   ├── clips_core/        # 도메인 모델 + 포트(인터페이스)
│   │   ├── clips_collectors/  # 수집 어댑터 (GitHub, RSS …)
│   │   ├── clips_ai/          # Claude 요약 어댑터
│   │   ├── clips_report/      # 보고서 파이프라인·렌더
│   │   ├── clips_persistence/ # SQLAlchemy 모델·리포지토리·마이그레이션
│   │   ├── clips_scheduler/   # 스케줄러·워커 잡
│   │   └── clips_api/         # FastAPI 라우터·조립
│   └── apps/
│       ├── api/             # FastAPI 웹/REST 엔트리포인트
│       └── worker/          # 스케줄러·수집 워커 엔트리포인트
└── frontend/                # React + Vite + TS (대시보드·뷰어·관리)
```

## 개발 규칙
- **의존성 방향**: `core` 는 아무것도 의존하지 않는다. 어댑터(collectors/ai/persistence/api)가
  `core` 의 포트를 구현한다. 도메인이 인프라를 import 하지 않는다.
- **타입 강제**: 모든 백엔드 코드는 타입 힌트 필수, `mypy`(strict)·`ruff` 통과해야 한다.
- **테넌트 격리**: 데이터 접근은 항상 `tenant_id` 스코프를 거친다. 리포지토리 밖에서 raw 쿼리 금지.
- **포트 우선**: 외부 연동(LLM·HTTP·DB)은 반드시 포트 인터페이스 뒤에 둔다(테스트·교체 용이).
- **시크릿**: API 키(Anthropic·GitHub·DB)는 `.env`(미커밋)/환경변수로만. 코드·커밋에 넣지 않는다.

## 자주 쓰는 명령 (Makefile)
- `make up` — Docker Compose(Postgres) 기동
- `make api` — FastAPI 개발 서버 실행
- `make worker` — 스케줄러/워커 실행
- `make web` — 프론트 개발 서버(Vite) 실행
- `make migrate` — Alembic 마이그레이션 적용
- `make lint` / `make test` — 정적분석·테스트

## 언어
응답·문서·주석은 한국어를 기본으로 한다.
