package dev.clipsplatform.data.alerting;

// 알람 룰 리비전 신호. 실시간 룰 스냅샷 long-poll(GET /internal/alerting/rules/snapshot?wait=)이 여기서 잠든다
// (realtime-alerting.md §2). 값은 LISTEN 알림(RuleRevisionWatcher)과 주기 직접 읽기로 오른다.
// 수신 설정의 RevisionSignal(data-ingest-config)과 같은 모양이다 — 리비전이 서로 따로라(alerting.yaml RealtimeRuleSnapshot.revision)
// 신호도 따로 둔다.

import java.time.Duration;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** 지금 리비전과 그 변화를 기다리는 자리. 스레드 안전하다. 값을 모르면 {@link #UNKNOWN}이다. */
final class RuleRevisionSignal {

    /** 아직 DB를 한 번도 읽지 못했다. 호출자는 DB를 직접 읽는다. */
    static final long UNKNOWN = -1;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    /** {@link #lock}으로 지킨다. */
    private long revision = UNKNOWN;

    long current() {
        lock.lock();
        try {
            return revision;
        } finally {
            lock.unlock();
        }
    }

    /** 알림으로 온 커밋 리비전. 지금보다 클 때만 올린다(늦게 온 작은 값은 무시한다). */
    void raise(long committed) {
        lock.lock();
        try {
            if (committed > revision) {
                revision = committed;
                changed.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    /** DB에서 직접 읽은 값. 작아질 수 있다(DB를 백업에서 되돌림 — X-Rule-Revision-Reset). 다르면 깨운다. */
    void observe(long stored) {
        lock.lock();
        try {
            if (stored != revision) {
                revision = stored;
                changed.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 리비전이 {@code since}와 달라질 때까지 최대 {@code max} 기다린다.
     *
     * @return 깨어났을 때의 리비전(시간이 다 되면 {@code since}와 같을 수 있다)
     * @throws InterruptedException server 종료
     */
    long awaitChange(long since, Duration max) throws InterruptedException {
        long remaining = max.toNanos();
        lock.lock();
        try {
            while (revision == since && remaining > 0) {
                remaining = changed.awaitNanos(remaining);
            }
            return revision;
        } finally {
            lock.unlock();
        }
    }
}
