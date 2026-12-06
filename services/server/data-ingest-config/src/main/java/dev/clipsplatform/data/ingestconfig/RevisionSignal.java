package dev.clipsplatform.data.ingestconfig;

// server 안의 "리비전이 바뀌었다" 신호. long-poll 대기자(GET /internal/config/snapshot?wait=)가 여기서 잠든다.
//
// 값을 올리는 길은 둘이다: 같은 프로세스의 커밋 직후(ConfigChangeLog.committed)와 PostgreSQL LISTEN 알림(RevisionWatcher).
// 앞의 것은 빠르고, 뒤의 것은 다른 server 프로세스·손으로 고친 DB까지 덮는다(ADR-0010 결정 2).

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 지금 리비전과 그 변화를 기다리는 자리. 스레드 안전하다.
 *
 * <p>값을 모르면(-1) 아직 DB를 한 번도 읽지 못한 것이다 — 호출자는 DB를 직접 읽는다.
 */
public final class RevisionSignal {

    /** 아직 모른다. */
    public static final long UNKNOWN = -1;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition changed = lock.newCondition();
    /** {@link #lock}으로 지킨다. */
    private long revision = UNKNOWN;

    /** 지금 아는 리비전. 모르면 {@link #UNKNOWN}. */
    public long current() {
        lock.lock();
        try {
            return revision;
        } finally {
            lock.unlock();
        }
    }

    /** 커밋된 리비전을 알린다. 지금 값보다 크면 올리고 대기자를 깨운다(늦게 온 작은 값은 무시한다). */
    public void raise(long committed) {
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

    /**
     * DB에서 읽은 값을 그대로 둔다. 작아질 수도 있다 — DB를 백업에서 되돌린 경우다(ingest-config.yaml
     * {@code X-Config-Revision-Reset}). 다르면 대기자를 깨운다.
     */
    public void observe(long stored) {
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
     * 리비전이 {@code since}와 달라질 때까지 기다린다.
     *
     * @param since 호출자가 가진 리비전
     * @param max 최대 대기
     * @return 깨어났을 때의 리비전(시간이 다 되면 그때의 값 — {@code since}와 같을 수 있다)
     * @throws InterruptedException 기다리는 스레드가 끊겼다(server 종료)
     */
    public long awaitChange(long since, Duration max) throws InterruptedException {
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

    /** 테스트: 기다리는 스레드가 있을 때까지 기다린다. */
    boolean hasWaiters(long timeoutMillis) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            lock.lock();
            try {
                if (lock.hasWaiters(changed)) {
                    return true;
                }
            } finally {
                lock.unlock();
            }
            Thread.sleep(5);
        }
        return false;
    }
}
