"""핵심 도메인 모델.

인프라(DB·HTTP·LLM)에 의존하지 않는 순수 도메인 표현이다.
영속성 모델(SQLAlchemy)·API 스키마와는 분리하며, 어댑터가 이 모델로 매핑한다.
"""

from __future__ import annotations

from datetime import datetime
from enum import StrEnum
from typing import Any
from uuid import UUID

from pydantic import BaseModel, Field


# ===== 열거형 =====
class Frequency(StrEnum):
    DAILY = "daily"
    WEEKLY = "weekly"
    MONTHLY = "monthly"


class SourceType(StrEnum):
    GITHUB_TRENDING = "github_trending"
    GITHUB_RELEASE = "github_release"
    RSS = "rss"
    NEWS_SEARCH = "news_search"


class RunStatus(StrEnum):
    PENDING = "pending"
    COLLECTING = "collecting"
    SUMMARIZING = "summarizing"
    RENDERING = "rendering"
    DONE = "done"
    FAILED = "failed"


# ===== 엔티티 =====
class Tenant(BaseModel):
    """SaaS 테넌트(조직). 모든 데이터의 격리 단위."""

    id: UUID
    name: str
    created_at: datetime


class Schedule(BaseModel):
    """보고 주기 설정."""

    frequency: Frequency
    hour: int = 8  # 발송 시각(KST)
    minute: int = 0
    day_of_week: int | None = None  # WEEKLY: 0=월
    day_of_month: int | None = None  # MONTHLY: 1~28
    timezone: str = "Asia/Seoul"


class Source(BaseModel):
    """수집 소스 설정. type 에 따라 params 해석이 달라진다."""

    id: UUID
    type: SourceType
    params: dict[str, Any] = Field(default_factory=dict)


class Topic(BaseModel):
    """보고 주제 — 무엇을, 언제, 누구에게 보고할지 정의하는 중심 객체."""

    id: UUID
    tenant_id: UUID
    name: str
    category: str = "dev"
    keywords: list[str] = Field(default_factory=list)
    schedule: Schedule
    sources: list[Source] = Field(default_factory=list)
    recipients: list[str] = Field(default_factory=list)
    ai_instructions: str | None = None
    enabled: bool = True
    next_run_at: datetime | None = None


class CollectedItem(BaseModel):
    """정규화된 수집 항목."""

    external_id: str
    source_type: SourceType
    title: str
    url: str
    excerpt: str | None = None
    author: str | None = None
    published_at: datetime | None = None
    metrics: dict[str, Any] = Field(default_factory=dict)  # stars, star_delta 등


class StarSnapshot(BaseModel):
    """추이 계산용 일별 별 스냅샷."""

    repo_full_name: str
    stars: int
    snapshot_date: datetime


class ReportSection(BaseModel):
    """AI가 생성한 보고서 섹션."""

    heading: str
    bullets: list[str] = Field(default_factory=list)
    items: list[CollectedItem] = Field(default_factory=list)


class Report(BaseModel):
    """생성된 최종 보고서."""

    id: UUID
    tenant_id: UUID
    topic_id: UUID
    run_id: UUID
    title: str
    period_label: str
    summary: str
    sections: list[ReportSection] = Field(default_factory=list)
    html: str | None = None
    created_at: datetime


class ReportRun(BaseModel):
    """파이프라인 1회 실행 이력."""

    id: UUID
    tenant_id: UUID
    topic_id: UUID
    status: RunStatus = RunStatus.PENDING
    period_start: datetime
    period_end: datetime
    started_at: datetime | None = None
    finished_at: datetime | None = None
    item_count: int = 0
    token_usage: int = 0
    error: str | None = None
