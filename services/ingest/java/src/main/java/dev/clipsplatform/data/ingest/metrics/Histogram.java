package dev.clipsplatform.data.ingest.metrics;

import java.util.concurrent.atomic.AtomicLongArray;

/**
 * 잠금 없는 지연 분포. 데이터 경로는 {@link #observeNanos}만 부르고(원자 덧셈 하나), 분위수는 스냅샷 스레드가 직전
 * 스냅샷과의 차이로 계산한다. 칸 경계가 2배씩(마이크로초 기준)이라 p99는 실제 값의 2배 안쪽 상한이다 — 단계 지연의
 * 크기를 보는 용도이고 정밀 측정은 I1이 한다. Go 구현({@code internal/metrics/histogram.go})과 같은 칸이다.
 *
 * <p>{@link #observeNanos}는 어느 스레드에서나, {@link #windowP99Millis}는 스냅샷 스레드 하나에서만 부른다.
 */
public final class Histogram {

    /** 마이크로초 기준 2의 거듭제곱 칸 수. 마지막 칸은 2^39µs(약 6일) 이상. */
    static final int BUCKETS = 40;

    private final AtomicLongArray counts = new AtomicLongArray(BUCKETS);
    private final long[] prev = new long[BUCKETS];

    /** 시간 하나를 기록한다. */
    public void observeNanos(long nanos) {
        observeMicros(nanos / 1000);
    }

    /** 시간 하나를 마이크로초로 기록한다. */
    public void observeMicros(long us) {
        if (us < 1) {
            us = 1;
        }
        int b = 63 - Long.numberOfLeadingZeros(us);
        counts.incrementAndGet(Math.min(b, BUCKETS - 1));
    }

    /** 직전 호출 이후 기록된 값의 p99(칸 상한, ms). 기록이 없으면 -1. */
    double windowP99Millis() {
        long[] delta = new long[BUCKETS];
        for (int i = 0; i < BUCKETS; i++) {
            long c = counts.get(i);
            delta[i] = c - prev[i];
            prev[i] = c;
        }
        return p99(delta);
    }

    /** 처음부터 기록된 값 전체의 p99(칸 상한, ms). 기록이 없으면 -1. 측정 요약(결과 절)용이다. */
    public double totalP99Millis() {
        long[] all = new long[BUCKETS];
        for (int i = 0; i < BUCKETS; i++) {
            all[i] = counts.get(i);
        }
        return p99(all);
    }

    /** 처음부터 기록된 값의 수. */
    public long totalCount() {
        long n = 0;
        for (int i = 0; i < BUCKETS; i++) {
            n += counts.get(i);
        }
        return n;
    }

    private static double p99(long[] delta) {
        long total = 0;
        for (long d : delta) {
            total += d;
        }
        if (total == 0) {
            return -1;
        }
        long target = (total * 99 + 99) / 100;
        long seen = 0;
        for (int i = 0; i < BUCKETS; i++) {
            seen += delta[i];
            if (seen >= target) {
                return (double) (1L << (i + 1)) / 1000.0;
            }
        }
        return -1;
    }
}
