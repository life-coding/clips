# Clips

> 주제·키워드·주기를 등록하면 자동으로 정보를 수집하고 AI(Claude)로 요약해
> 보고서를 만들어 주는 **AI 비서형 자동 보고서 서비스**.

- 아키텍처: [`ARCHITECTURE.md`](./ARCHITECTURE.md)
- 개발 계획: [`PLAN.md`](./PLAN.md)
- 개발 규칙: [`CLAUDE.md`](./CLAUDE.md)

## 기술 스택
Python(FastAPI) · React(Vite+TS) · PostgreSQL · Anthropic Claude · uv 모노레포

## 빠른 시작 (개발)
```bash
cp .env.example .env          # 키 채우기 (ANTHROPIC_API_KEY, GITHUB_TOKEN ...)
make up                        # PostgreSQL 기동 (Docker)
make install                   # 백엔드/프론트 의존성 설치
make migrate                   # DB 마이그레이션
make api                       # FastAPI  (http://localhost:8000)
make worker                    # 스케줄러/워커
make web                       # 프론트   (http://localhost:5173)
```

## 모노레포 구조
```
backend/packages/   clips_core, clips_collectors, clips_ai,
                    clips_report, clips_persistence, clips_scheduler, clips_api
backend/apps/       api(웹), worker(스케줄러)
frontend/           React + Vite + TS
```
