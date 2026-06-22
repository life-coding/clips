"""FastAPI 진입점.

P0: 헬스체크와 CORS 만. 라우터·DI 조립은 P1에서 추가한다.
"""

from __future__ import annotations

from fastapi import FastAPI
from fastapi.middleware.cors import CORSMiddleware

from clips_api.settings import settings

app = FastAPI(title="Clips API", version="0.1.0")

app.add_middleware(
    CORSMiddleware,
    allow_origins=[settings.frontend_origin],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)


@app.get("/health")
async def health() -> dict[str, str]:
    return {"status": "ok", "env": settings.app_env}


# P1 에서 추가될 라우터 예시:
# from clips_api.routers import topics, reports
# app.include_router(topics.router, prefix="/api")
# app.include_router(reports.router, prefix="/api")
