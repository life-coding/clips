package dev.clipsplatform.data.ingest.metrics;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntSupplier;

/**
 * 처리 단계 하나(recv·parse·journal_append·store_insert)의 카운터. 여러 스레드가 함께 올린다. 데이터 경로는 배치마다
 * 한 번씩 더한다(이벤트마다가 아니다).
 */
public final class Stage {

    final String name;
    public final AtomicLong events = new AtomicLong();
    public final AtomicLong bytes = new AtomicLong();
    public final AtomicLong errors = new AtomicLong();
    public final AtomicLong dropped = new AtomicLong();
    public final AtomicLong batches = new AtomicLong();
    /** true면 이 단계가 앞 단계를 막고 있다(docs/architecture.md §4.1). */
    public final AtomicBoolean backpressure = new AtomicBoolean();
    /** false면 응답에 담지 않는다(예: 저장 소비자를 띄우지 않은 구성). */
    public final AtomicBoolean enabled = new AtomicBoolean();
    final Histogram latency = new Histogram();

    /** 이 단계 앞 큐의 길이·용량. 큐가 없으면 null(기동 시 한 번 정한다). */
    volatile IntSupplier queueDepth;
    volatile IntSupplier queueCapacity;

    // 스냅샷 스레드만 쓴다.
    long prevEvents;
    long prevBytes;
    long prevBatches;
    double eps;
    double bps;
    double batchAvg = -1;
    double p99ms = -1;

    Stage(String name) {
        this.name = name;
    }

    /** 배치 하나를 처리한 시간. */
    public void observeNanos(long nanos) {
        latency.observeNanos(nanos);
    }

    /** 이 단계 앞 큐를 알린다. 기동 시에만 부른다. */
    public void queue(IntSupplier depth, IntSupplier capacity) {
        this.queueDepth = depth;
        this.queueCapacity = capacity;
    }

    void tick(double window) {
        long ev = events.get();
        long by = bytes.get();
        long bat = batches.get();
        eps = Registry.rate(ev, prevEvents, window);
        bps = Registry.rate(by, prevBytes, window);
        batchAvg = bat > prevBatches ? (double) (ev - prevEvents) / (bat - prevBatches) : -1;
        p99ms = latency.windowP99Millis();
        prevEvents = ev;
        prevBytes = by;
        prevBatches = bat;
    }
}
