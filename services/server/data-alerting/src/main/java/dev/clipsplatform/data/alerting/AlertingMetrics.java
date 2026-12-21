package dev.clipsplatform.data.alerting;

// 알람 지연 계측 (작업 H30 할 일 6, AL-D25: "5초"는 첫 채널에 넘긴 시각까지).
//
// 잰 구간: server가 발동을 받은 순간 → 그 통지가 처음으로 어느 채널(화면·메일·Webhook)에 넘어간 순간. 화면 알림은 늘 가고
// 블록하지 않으므로 보통 화면이 처음이다 — 이 값은 "server 안에서 쓴 시간"(저장 커밋 + 발송 대기)이다. 채널별 넘김 시간은
// notification_log.latency_ms(같은 시작점)에 남는다. 수신 → 판정 → 넘김의 끝에서 끝 측정은 bench(#11)가 한다.
//
// /internal/metrics(ops-metrics.yaml ProcessMetrics)에는 알람 묶음 자리가 아직 없다(additionalProperties: false). 계약에
// 자리가 생기면 snapshot()을 그대로 싣는다 — 그 전에는 프로세스 안에서만 읽는다(TODO(H30-후속): spec PR로 alerting 묶음 추가).

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/** 알람 지표. 스레드 안전하다(원자 변수만 쓴다). */
public final class AlertingMetrics {

    /** 히스토그램 경계(ms, 이하). 5초 목표(AL-N5) 주변을 촘촘히 둔다. 마지막 칸은 그 위 전부다. */
    static final long[] BUCKET_BOUNDS_MS = {50, 100, 250, 500, 1_000, 2_000, 3_000, 5_000, 10_000, 30_000};

    private final AtomicLong firingsReceived = new AtomicLong();
    private final AtomicLong alertsOpened = new AtomicLong();
    private final AtomicLong deliveries = new AtomicLong();
    private final AtomicLong deliveryFailures = new AtomicLong();
    private final AtomicLong handovers = new AtomicLong();
    private final AtomicLong handoverSumMs = new AtomicLong();
    private final AtomicLong handoverMaxMs = new AtomicLong();
    private final AtomicLongArray handoverBuckets = new AtomicLongArray(BUCKET_BOUNDS_MS.length + 1);

    /**
     * 지금 값.
     *
     * @param handoverBuckets 첫 채널 넘김 지연의 칸별 건수({@link #BUCKET_BOUNDS_MS} + 그 위)
     */
    public record Snapshot(long firingsReceived, long alertsOpened, long deliveries, long deliveryFailures,
            long handovers, long handoverSumMs, long handoverMaxMs, long[] handoverBuckets) {

        public Snapshot {
            handoverBuckets = handoverBuckets.clone();
        }

        @Override
        public long[] handoverBuckets() {
            return handoverBuckets.clone();
        }

        /**
         * 칸 경계로 어림한 분위수(ms) — 그 분위가 든 칸의 위 경계. 마지막 칸이면 최대값.
         *
         * @param quantile 0~1
         */
        public long approximateQuantileMs(double quantile) {
            long target = (long) Math.ceil(handovers * quantile);
            long seen = 0;
            for (int i = 0; i < handoverBuckets.length; i++) {
                seen += handoverBuckets[i];
                if (seen >= target && target > 0) {
                    return i < BUCKET_BOUNDS_MS.length ? BUCKET_BOUNDS_MS[i] : handoverMaxMs;
                }
            }
            return 0;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Snapshot that && firingsReceived == that.firingsReceived
                    && alertsOpened == that.alertsOpened && deliveries == that.deliveries
                    && deliveryFailures == that.deliveryFailures && handovers == that.handovers
                    && handoverSumMs == that.handoverSumMs && handoverMaxMs == that.handoverMaxMs
                    && java.util.Arrays.equals(handoverBuckets, that.handoverBuckets);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(firingsReceived, alertsOpened, deliveries, deliveryFailures, handovers,
                    handoverSumMs, handoverMaxMs, java.util.Arrays.hashCode(handoverBuckets));
        }

        @Override
        public String toString() {
            return "Snapshot[handovers=" + handovers + ", max=" + handoverMaxMs + "ms]";
        }
    }

    void firingsReceived(int count) {
        firingsReceived.addAndGet(count);
    }

    void alertOpened() {
        alertsOpened.incrementAndGet();
    }

    void delivery(boolean delivered) {
        (delivered ? deliveries : deliveryFailures).incrementAndGet();
    }

    /** 통지 하나가 처음 채널에 넘어갔다. */
    void firstHandover(Duration latency) {
        long ms = Math.max(0, latency.toMillis());
        handovers.incrementAndGet();
        handoverSumMs.addAndGet(ms);
        handoverMaxMs.accumulateAndGet(ms, Math::max);
        int bucket = BUCKET_BOUNDS_MS.length;
        for (int i = 0; i < BUCKET_BOUNDS_MS.length; i++) {
            if (ms <= BUCKET_BOUNDS_MS[i]) {
                bucket = i;
                break;
            }
        }
        handoverBuckets.incrementAndGet(bucket);
    }

    public Snapshot snapshot() {
        long[] buckets = new long[handoverBuckets.length()];
        for (int i = 0; i < buckets.length; i++) {
            buckets[i] = handoverBuckets.get(i);
        }
        return new Snapshot(firingsReceived.get(), alertsOpened.get(), deliveries.get(), deliveryFailures.get(),
                handovers.get(), handoverSumMs.get(), handoverMaxMs.get(), buckets);
    }
}
