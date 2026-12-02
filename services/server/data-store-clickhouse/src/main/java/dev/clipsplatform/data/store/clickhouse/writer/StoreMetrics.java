package dev.clipsplatform.data.store.clickhouse.writer;

import java.util.Arrays;

/**
 * store-clickhouse의 지표. {@code /internal/metrics}(spec/openapi/ops-metrics.yaml)로 옮기는 것은 이 writer를
 * 돌리는 프로세스(server 또는 ingest-java)의 몫이다 — 이 클래스는 <b>읽을 수 있는 값</b>만 낸다.
 *
 * <table>
 *   <caption>ops-metrics.yaml 항목과의 대응</caption>
 *   <tr><th>항목</th><th>출처</th></tr>
 *   <tr><td>{@code stages[store_insert]} 처리량·배치 크기·오류</td><td>{@link Snapshot} {@code rowsWritten}·{@code insertsTotal}·{@code insertErrors}·{@code rejected}</td></tr>
 *   <tr><td>{@code consumers[store]} lag</td><td>C3 런너의 {@code ConsumerRunnerMetrics}</td></tr>
 *   <tr><td>{@code io.store_disk_used_bytes}·{@code io.store_merges_running}·{@code io.bytes_per_event}</td><td>{@code ClickHouseStoreWriter.storageStats()}</td></tr>
 *   <tr><td>{@code io.retention_delete_active}</td><td>{@link Snapshot#retentionDeleteActive()}</td></tr>
 *   <tr><td>{@code latency.recv_to_searchable_p50_ms}·{@code _p95_ms}</td><td>{@link Snapshot} — insert 확인 시각 − recv_time. sync insert라 확인되면 바로 조회된다</td></tr>
 * </table>
 *
 * <p>쓰는 쪽은 writer 스레드 하나, 읽는 쪽은 아무 스레드다. 메서드를 잠금으로 묶는다(배치마다 한 번 불리므로
 * 경합 비용은 무시할 만하다).
 */
public final class StoreMetrics {

    /** 지연 표본 수. 최근 표본만으로 분위수를 낸다. */
    static final int LATENCY_SAMPLES = 4096;

    private long insertsTotal;
    private long insertErrors;
    private long rowsWritten;
    private long bytesSent;
    private long rejected;
    private long duplicatesSkipped;
    private long listFieldsDropped;
    private long retentionPartitionsDropped;
    private boolean retentionDeleteActive;
    private final long[] latencies = new long[LATENCY_SAMPLES];
    private int latencyCount;
    private int latencyNext;

    /** 지표 한 시점. */
    public record Snapshot(
            long insertsTotal,
            long insertErrors,
            long rowsWritten,
            long bytesSent,
            long rejected,
            long duplicatesSkipped,
            long listFieldsDropped,
            long retentionPartitionsDropped,
            boolean retentionDeleteActive,
            /* 표본이 없으면 -1. 0과 다르다(모르는 값을 0으로 채우지 않는다). */
            long recvToSearchableP50Millis,
            long recvToSearchableP95Millis) {
    }

    synchronized void insertSucceeded(int rows, int bytes) {
        insertsTotal++;
        rowsWritten += rows;
        bytesSent += bytes;
    }

    synchronized void insertFailed() {
        insertsTotal++;
        insertErrors++;
    }

    synchronized void rejected(int count) {
        rejected += count;
    }

    synchronized void duplicatesSkipped(int count) {
        duplicatesSkipped += count;
    }

    synchronized void listFieldsDropped(int count) {
        listFieldsDropped += count;
    }

    synchronized void retention(boolean active, int droppedPartitions) {
        retentionDeleteActive = active;
        retentionPartitionsDropped += droppedPartitions;
    }

    /** 레코드 하나의 수신 → 검색 가능 지연(ms). */
    synchronized void latency(long millis) {
        latencies[latencyNext] = Math.max(0, millis);
        latencyNext = (latencyNext + 1) % LATENCY_SAMPLES;
        latencyCount = Math.min(latencyCount + 1, LATENCY_SAMPLES);
    }

    /** 지금 값. */
    public synchronized Snapshot snapshot() {
        long p50 = -1;
        long p95 = -1;
        if (latencyCount > 0) {
            long[] sorted = Arrays.copyOf(latencies, latencyCount);
            Arrays.sort(sorted);
            p50 = sorted[(int) Math.min(sorted.length - 1, Math.round(0.50 * (sorted.length - 1)))];
            p95 = sorted[(int) Math.min(sorted.length - 1, Math.round(0.95 * (sorted.length - 1)))];
        }
        return new Snapshot(insertsTotal, insertErrors, rowsWritten, bytesSent, rejected, duplicatesSkipped,
                listFieldsDropped, retentionPartitionsDropped, retentionDeleteActive, p50, p95);
    }
}
