package dev.clipsplatform.data.realtime;

// 룰 상태(키 표·칸 고리)가 쓸 수 있는 프로세스 전체 메모리 상한 (작업 R1 "키별 상한·메모리 상한").
// key_limit(AL-N8)은 룰 하나의 키 수만 묶는다. 룰이 수백 개이고 창이 15분이면 key_limit 안에서도 힙을 넘을 수 있어 바이트로도 묶는다.
// 넘으면 새 키를 세지 않고 key_limit_exceeded와 같이 보인다 — 프로세스가 OOM으로 죽어 모든 실시간 알람이 멈추는 것보다 낫다.

import java.util.concurrent.atomic.AtomicLong;

/** 바이트 예산. 잡고 놓는 것은 평가 스레드 하나다. 지표 스레드가 {@link #used()}를 읽어서 AtomicLong으로 둔다. */
final class MemoryBudget {

    /** 기본 예산 512 MiB({@code data.realtime.state_memory_bytes}). 키 1만 × 15분 창 룰 열 개 남짓이다. */
    static final long DEFAULT_BYTES = 512L << 20;

    private final long limit;
    private final AtomicLong used = new AtomicLong();

    MemoryBudget(long limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("메모리 예산은 양수다: " + limit);
        }
        this.limit = limit;
    }

    /** 예산 안이면 잡고 true. */
    boolean tryReserve(long bytes) {
        if (bytes <= 0) {
            return true;
        }
        if (used.get() + bytes > limit) {
            return false;
        }
        used.addAndGet(bytes);
        return true;
    }

    /** 넘어도 잡는다 — 룰마다 처음 잡는 작은 표(몇 KB)는 거절할 수 없다(룰을 아예 못 세게 된다). */
    void forceReserve(long bytes) {
        used.addAndGet(bytes);
    }

    void release(long bytes) {
        used.updateAndGet(value -> Math.max(0, value - bytes));
    }

    long used() {
        return used.get();
    }

    long limit() {
        return limit;
    }
}
