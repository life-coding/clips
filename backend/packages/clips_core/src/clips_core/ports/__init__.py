"""포트(인터페이스). 어댑터가 구현한다.

도메인은 이 추상에만 의존하고, 구체적인 인프라(HTTP/LLM/DB)는 알지 못한다.
Python `Protocol` 로 구조적 타이핑을 사용해 결합도를 낮춘다.
"""

from __future__ import annotations

from typing import Protocol
from uuid import UUID

from clips_core.domain.models import (
    CollectedItem,
    Report,
    ReportRun,
    ReportSection,
    Source,
    Topic,
)


class Collector(Protocol):
    """수집 어댑터. 소스 1종을 담당한다."""

    source_type: str

    async def collect(self, source: Source, keywords: list[str]) -> list[CollectedItem]:
        ...


class Summarizer(Protocol):
    """AI 요약 어댑터(Claude 등)."""

    async def summarize(
        self,
        topic: Topic,
        items: list[CollectedItem],
    ) -> tuple[str, list[ReportSection], int]:
        """(요약문, 섹션들, 사용 토큰수) 반환."""
        ...


class TopicRepository(Protocol):
    async def get(self, tenant_id: UUID, topic_id: UUID) -> Topic | None: ...
    async def list_due(self, now_iso: str) -> list[Topic]: ...
    async def save(self, topic: Topic) -> None: ...


class ReportRepository(Protocol):
    async def save_run(self, run: ReportRun) -> None: ...
    async def save_report(self, report: Report) -> None: ...
    async def get_report(self, tenant_id: UUID, report_id: UUID) -> Report | None: ...
    async def list_reports(self, tenant_id: UUID, topic_id: UUID | None = None) -> list[Report]: ...


class Notifier(Protocol):
    """전달 채널(P3: 이메일 등)."""

    async def notify(self, report: Report, recipients: list[str]) -> None: ...
