package dev.clipsplatform.platform.scheduler;

// 스케줄러에 꽂히는 종류 하나(보고서 예약 등). 스케줄러는 뜻을 모르고 때마다 부르기만 한다(report.md §4.10 platform-scheduler).

import java.time.Instant;

/** 정해진 때 할 일이 있는지 보고 작업을 만드는 쪽. 구현은 스레드 안전해야 한다 — 수동 깨우기와 주기 깨우기가 겹칠 수 있다. */
public interface ScheduledWork {

    /** 로그에 쓸 이름(예 {@code report.schedule}). */
    String name();

    /**
     * 때가 된 일을 작업으로 만든다. 여러 server가 같은 때 불러도 한 번만 되게 <b>작업 멱등 키</b>를 쓴다(RP-N8, ADR-0007 §4).
     * 오래 걸리는 일을 여기서 하지 않는다 — 작업 실행기가 한다.
     *
     * @param now 이번 깨우기 시각
     * @throws Exception 이번 깨우기 실패. 스케줄러가 기록하고 다음 깨우기에 다시 부른다
     */
    void runDue(Instant now) throws Exception;
}
