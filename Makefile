# Clips 개발 명령 모음
# Windows 에서는 make 미설치 시 각 명령을 직접 실행해도 됩니다.

.PHONY: up down install migrate api worker web lint test fmt

up:            ## PostgreSQL 기동
	docker compose up -d

down:          ## 인프라 종료
	docker compose down

install:       ## 백엔드/프론트 의존성 설치
	uv sync
	cd frontend && npm install

migrate:       ## DB 마이그레이션 적용
	cd backend && uv run alembic upgrade head

api:           ## FastAPI 개발 서버 (http://localhost:8000)
	uv run uvicorn clips_api.main:app --reload --port 8000

worker:        ## 스케줄러/워커 프로세스
	uv run python -m clips_worker.main

web:           ## 프론트 개발 서버 (http://localhost:5173)
	cd frontend && npm run dev

lint:          ## 정적 분석 (ruff + mypy)
	uv run ruff check backend
	uv run mypy backend

fmt:           ## 코드 포맷
	uv run ruff format backend

test:          ## 테스트
	uv run pytest backend
