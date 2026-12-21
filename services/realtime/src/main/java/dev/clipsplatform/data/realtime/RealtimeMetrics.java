package dev.clipsplatform.data.realtime;

// realtime 지표 (작업 R1 할 일 5: 소비자 지연, 평가 시간, 발동 수, 키 상한 도달).
// 소비자 지연은 계약 자리(ops-metrics.yaml ProcessMetrics.consumers[])로 GET /internal/metrics에 낸다. 평가 시간·발동 수·넘김 지연은
// ProcessMetrics에 자리가 없어(additionalProperties: false) 프로세스 안 값으로 두고 로그로 남긴다 — 계약에 자리가 생기면 snapshot()을
// 싣는다(R1 PR "남은 문제", H30 AlertingMetrics와 같은 처리). 키 상한 도달은 상태 API(keys_dropped_total)에도 있다.

import java.util.concurrent.atomic.AtomicLong;

/** 지표. 스레드 안전하다(쓰는 쪽은 소비·전송 스레드, 읽는 쪽은 HTTP 스레드). */
final class RealtimeMetrics {

    private final AtomicLong recordsEvaluated = new AtomicLong();
    private final AtomicLong batches = new AtomicLong();
    private final AtomicLong batchNanosTotal = new AtomicLong();
    private final AtomicLong batchNanosMax = new AtomicLong();
    private final AtomicLong fires = new AtomicLong();
    private final AtomicLong updates = new AtomicLong();
    private final AtomicLong clears = new AtomicLong();
    private final AtomicLong keysDropped = new AtomicLong();
    private final AtomicLong handedOver = new AtomicLong();
    private final AtomicLong handoverNanosMax = new AtomicLong();
    private final AtomicLong handoverNanosLast = new AtomicLong();
    private final AtomicLong sendFailures = new AtomicLong();
    private final AtomicLong updatesDropped = new AtomicLong();
    private final AtomicLong batchesRejected = new AtomicLong();
    private final AtomicLong recordsSkipped = new AtomicLong();
    // 소비자 지연(ops-metrics.yaml ConsumerLag). 소비 스레드가 커밋할 때 채운다. -1이면 아직 모른다.
    private final AtomicLong committedNextOffset = new AtomicLong(-1);
    private final AtomicLong headNextOffset = new AtomicLong(-1);
    private final AtomicLong committedEventTimeUs = new AtomicLong();
    /** 마지막으로 평가한 레코드의 수신 시각과 그때 벽시계의 차(ms) — 5초 예산의 4번 단계 입력(쓰인 위치 대비 지연). */
    private final AtomicLong recvLagMillis = new AtomicLong(-1);

    /** 묶음 하나를 평가했다. */
    void batch(int records, long nanos) {
        recordsEvaluated.addAndGet(records);
        batches.incrementAndGet();
        batchNanosTotal.addAndGet(nanos);
        batchNanosMax.accumulateAndGet(nanos, Math::max);
    }

    void firing(Firing.Kind kind) {
        switch (kind) {
            case FIRE -> fires.incrementAndGet();
            case UPDATE -> updates.incrementAndGet();
            case CLEAR -> clears.incrementAndGet();
        }
    }

    void keyDropped() {
        keysDropped.incrementAndGet();
    }

    /** server가 발동을 받았다(200). {@code nanos} = 판정 → 응답 받음. */
    void handedOver(long nanos) {
        handedOver.incrementAndGet();
        handoverNanosLast.set(nanos);
        handoverNanosMax.accumulateAndGet(nanos, Math::max);
    }

    void sendFailed() {
        sendFailures.incrementAndGet();
    }

    void updateDropped() {
        updatesDropped.incrementAndGet();
    }

    void batchRejected() {
        batchesRejected.incrementAndGet();
    }

    void recordSkipped() {
        recordsSkipped.incrementAndGet();
    }

    void committed(long nextOffset, long head, long eventTimeUs) {
        committedNextOffset.set(nextOffset);
        headNextOffset.set(head);
        committedEventTimeUs.set(eventTimeUs);
    }

    void recvLag(long millis) {
        recvLagMillis.set(millis);
    }

    /** 지금 값. */
    Snapshot snapshot() {
        long batchCount = batches.get();
        return new Snapshot(recordsEvaluated.get(), batchCount,
                batchCount == 0 ? 0 : (double) batchNanosTotal.get() / batchCount / 1_000_000.0, batchNanosMax.get() / 1_000_000.0,
                fires.get(), updates.get(), clears.get(), keysDropped.get(), handedOver.get(),
                handoverNanosLast.get() / 1_000_000.0, handoverNanosMax.get() / 1_000_000.0, sendFailures.get(),
                updatesDropped.get(), batchesRejected.get(), recordsSkipped.get(), committedNextOffset.get(),
                headNextOffset.get(), committedEventTimeUs.get(), recvLagMillis.get());
    }

    /** 지표 값 한 벌. -1은 모른다. */
    record Snapshot(long recordsEvaluated, long batches, double batchMillisAvg, double batchMillisMax, long fires,
            long updates, long clears, long keysDropped, long handedOver, double handoverMillisLast,
            double handoverMillisMax, long sendFailures, long updatesDropped, long batchesRejected,
            long recordsSkipped, long committedNextOffset, long headNextOffset, long committedEventTimeUs,
            long recvLagMillis) {
    }
}
