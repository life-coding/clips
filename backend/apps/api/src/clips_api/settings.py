"""애플리케이션 설정. 환경변수/.env 에서 로드한다."""

from __future__ import annotations

from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", extra="ignore")

    app_env: str = "local"
    log_level: str = "INFO"
    timezone: str = "Asia/Seoul"

    database_url: str = "postgresql+asyncpg://clips:clips@localhost:5432/clips"

    anthropic_api_key: str = ""
    ai_model_draft: str = "claude-haiku-4-5-20251001"
    ai_model_compose: str = "claude-sonnet-4-6"

    github_token: str = ""

    frontend_origin: str = "http://localhost:5173"


settings = Settings()
