# Clips 개발 PLAN

AI 비서형 자동 보고서 서비스의 단계별 실행 계획. 각 단계는 독립적으로 동작·검증 가능하도록 구성한다.

## 마일스톤 개요
| 단계 | 목표 | 완료 기준(DoD) |
|------|------|----------------|
| **P0** 기반 | 모노레포·인프라·도메인 골격 | api 헬스체크 200, DB 마이그레이션 적용, 프론트 부팅 |
| **P1** MVP | GitHub Trending → Claude 요약 → 웹 보고서(수동 실행) | 버튼 클릭 시 실제 보고서 1건 생성·열람 |
| **P2** 자동화 | 스케줄러·추이·주제 CRUD | 등록한 주제가 주기적으로 자동 보고 생성 |
| **P3** 확장 | RSS·뉴스(키워드)·카테고리·이메일 | 멀티 소스 보고 + 이메일 수신 |
| **P4** SaaS화 | 인증·멀티테넌시·과금·대시보드 | 가입→조직→구독→사용량 미터링 동작 |

---

## P0 — 기반 (Foundation)
**목표**: 빌드·기동되는 빈 골격과 인프라.
- [ ] uv 워크스페이스 + 7개 패키지 + 2개 앱(api/worker) 스캐폴드
- [ ] `docker-compose.yml` (PostgreSQL), `.env.example`, `Makefile`
- [ ] `clips_core` 도메인 엔티티·포트 인터페이스 정의(스텁)
- [ ] `clips_persistence` SQLAlchemy 모델 + Alembic 초기 마이그레이션
- [ ] `clips_api` FastAPI 앱 + `/health` 엔드포인트 + 테넌트 미들웨어(단일 테넌트)
- [ ] `frontend` Vite+React+TS 부트스트랩 + API 헬스 표시
- [ ] `ruff`·`mypy`·`pytest` 구성

## P1 — MVP (수직 슬라이스)
**목표**: 한 주제에 대해 수집→요약→보고서 웹 열람까지 끝까지 1줄로 관통.
- [ ] `Collector` 포트 + `GitHubTrendingCollector` (Top N, 언어 필터)
- [ ] `StarSnapshotCollector` (당일 별 적재 — 추이 데이터 누적 시작)
- [ ] `Summarizer` 포트 + `AnthropicSummarizer` + 프롬프트 빌더(비서 페르소나, JSON 출력)
- [ ] `ReportPipeline` (collect→enrich(dedup)→summarize→render→persist)
- [ ] REST: `POST /api/topics/{id}/run`(수동 실행), `GET /api/reports`, `GET /api/reports/{id}`
- [ ] 시드: "GitHub 주간 인기 Top 100" 주제 1건
- [ ] 프론트: 보고서 목록 + 상세 뷰어, "지금 생성" 버튼
- **검증**: 버튼 → 실제 GitHub 데이터로 Claude 요약 보고서 생성·열람

## P2 — 자동화 (Scheduling & Trend)
**목표**: "자동"의 완성 + 추이 분석.
- [ ] `clips_scheduler` due-topic 폴러(@interval) + `ScheduleCalculator`(일/주/월, KST)
- [ ] `apps/worker` 프로세스에서 스케줄 실행(웹과 분리)
- [ ] `next_run_at` 재계산·누락 따라잡기·중복 실행 방지(멱등)
- [ ] `TrendCalculator`: 별 증감·"최근 급상승 Top" 산출
- [ ] 주제 CRUD API + 프론트 주제 관리 UI(키워드·주기·소스·수신자)
- [ ] 실행 이력/상태 모니터링 화면
- **검증**: 주제 등록 후 일/주 주기로 자동 보고 + 추이 섹션 표시

## P3 — 소스/채널 확장
**목표**: 다양한 출처와 전달.
- [ ] `RssCollector` (feedparser, ETag/조건부 GET)
- [ ] `NewsSearchCollector` (Google News RSS — 키워드, 예: "Claude Code")
- [ ] `GitHubReleaseCollector` (releases/tags 추적)
- [ ] 카테고리 프리셋(Front-End/Back-End 기술 묶음)
- [ ] `RelevanceFilter` 고도화(키워드·임베딩 옵션)
- [ ] **이메일 전달**: `Notifier` 포트 + SMTP/발송서비스 어댑터, HTML 이메일 템플릿
- **검증**: 여러 소스 결합 보고 + 이메일 수신

## P4 — SaaS화
**목표**: 상용 서비스 기반.
- [ ] 인증/인가: 회원가입·로그인(OAuth2/JWT), 조직(Org)·역할(RBAC)
- [ ] 멀티테넌시 본격화(테넌트별 데이터·설정·격리 검증)
- [ ] 구독/플랜·사용량 미터링(실행수·토큰)·쿼터
- [ ] 추이 차트 대시보드(Recharts), 알림 센터
- [ ] 운영: 구조적 로깅·추적·헬스/메트릭, 배포 파이프라인(CI/CD)
- [ ] (스케일) Celery+Redis 전환, 캐시·레이트리밋

---

## 횡단 관심사 (모든 단계 공통)
- **시크릿/설정**: `.env`(미커밋), 환경별 설정 분리.
- **테스트**: 수집기 계약 테스트(고정 픽스처), 파이프라인 테스트(가짜 Summarizer), API 테스트.
- **비용 제어**: 항목 캡·맵리듀스·모델 티어링·토큰 예산.
- **타임존**: 저장·계산 KST(Asia/Seoul) 기준.
- **품질 게이트**: `ruff` + `mypy(strict)` + `pytest` CI 통과.

## 다음 액션
P0 스캐폴드는 본 커밋에서 생성한다. 이후 **P1 수직 슬라이스** 구현부터 착수한다.
