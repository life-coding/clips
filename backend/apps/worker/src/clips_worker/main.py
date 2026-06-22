"""스케줄러/워커 프로세스 진입점.

P0: 골격만. P2에서 APScheduler 로 due-topic 폴러를 구동하고,
각 주제의 ReportPipeline 을 실행한다.
"""

from __future__ import annotations

import logging

logger = logging.getLogger("clips.worker")


def main() -> None:
    logging.basicConfig(level=logging.INFO)
    logger.info("clips worker 부팅 (P2에서 스케줄러 활성화 예정)")
    # P2:
    # scheduler = AsyncIOScheduler(timezone="Asia/Seoul")
    # scheduler.add_job(poll_due_topics, "interval", seconds=60)
    # scheduler.start(); asyncio.get_event_loop().run_forever()


if __name__ == "__main__":
    main()
