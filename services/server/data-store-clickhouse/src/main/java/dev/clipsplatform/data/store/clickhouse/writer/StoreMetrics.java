package dev.clipsplatform.data.store.clickhouse.writer;

import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * store-clickhouse의 지표. {@code /internal/metrics}(spec/openapi/ops-metrics.yaml)로 옮기는 것은 이 writer를
 * 돌리는 프로세스(server 또는 ingest-java)의 몫이다 — 이 클래스는 <b>읽을 수 있는 값</b>만 낸다.
 *
 * <table>
 *   <caption>ops-metrics.yaml 항목과의 대응</caption>
 *   <tr><th>항목</th><th>출처</th></tr>
 *   <tr><td>{@code stages[store_insert]} 처리량·배치 크기·오류</td><td>{@link Snapshot} {@code rowsWritten}·{@code insertsTotal}·{@code insertErrors}·{@code insertErrorsByCause}·{@code rejected}</td></tr>
 *   <tr><td>{@code stages[store_insert]} 지연 p50·p95·p99</td><td>{@link Snapshot} {@code insertLatencyP50Millis}… — 테이블 하나의 insert 요청 왕복(보내기 시작 → 서버 확인)</td></tr>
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
    /** 원인별 카운터의 종류 상한. 원인 이름은 서버가 주는 오류 이름이라 무한히 늘지 않게 막는다. */
    static final int MAX_CAUSES = 64;
    /** 상한을 넘은 원인을 모으는 이름. */
    static final String OTHER_CAUSE = "other";

    private long insertsTotal;
    private long insertErrors;
    private long rowsWritten;
    private long bytesSent;
    private long rejected;
    private long duplicatesSkipped;
    private long retentionPartitionsDropped;
    private boolean retentionDeleteActive;
    private final Samples recvToSearchable = new Samples();
    private final Samples insertLatency = new Samples();
    private final Map<String, Long> errorsByCause = new TreeMap<>();

    /** 지표 한 시점. 분위수는 표본이 없으면 -1이다(모르는 값을 0으로 채우지 않는다). */
    public record Snapshot(
            long insertsTotal,
            long insertErrors,
            long rowsWritten,
            long bytesSent,
            long rejected,
            long duplicatesSkipped,
            long retentionPartitionsDropped,
            boolean retentionDeleteActive,
            long recvToSearchableP50Millis,
            long recvToSearchableP95Millis,
            /* 테이블 하나의 insert 요청 왕복(ms). 실패한 요청은 넣지 않는다. */
            long insertLatencyP50Millis,
            long insertLatencyP95Millis,
            long insertLatencyP99Millis,
            /* 실패 원인별 횟수. 키는 ClickHouseStoreWriter.cause()의 이름(예: ch_TOO_MANY_PARTS, http_503, connect). */
            Map<String, Long> insertErrorsByCause) {

        public Snapshot {
            insertErrorsByCause = Collections.unmodifiableMap(new TreeMap<>(insertErrorsByCause));
        }
    }

    synchronized void insertSucceeded(int rows, int bytes, long latencyMillis) {
        insertsTotal++;
        rowsWritten += rows;
        bytesSent += bytes;
        insertLatency.add(latencyMillis);
    }

    synchronized void insertFailed(String cause) {
        insertsTotal++;
        insertErrors++;
        String key = errorsByCause.containsKey(cause) || errorsByCause.size() < MAX_CAUSES ? cause : OTHER_CAUSE;
        errorsByCause.merge(key, 1L, Long::sum);
    }

    synchronized void rejected(int count) {
        rejected += count;
    }

    synchronized void duplicatesSkipped(int count) {
        duplicatesSkipped += count;
    }

    synchronized void retention(boolean active, int droppedPartitions) {
        retentionDeleteActive = active;
        retentionPartitionsDropped += droppedPartitions;
    }

    /** 레코드 하나의 수신 → 검색 가능 지연(ms). */
    synchronized void latency(long millis) {
        recvToSearchable.add(millis);
    }

    /** 지금 값. */
    public synchronized Snapshot snapshot() {
        return new Snapshot(insertsTotal, insertErrors, rowsWritten, bytesSent, rejected, duplicatesSkipped,
                retentionPartitionsDropped, retentionDeleteActive,
                recvToSearchable.quantile(0.50), recvToSearchable.quantile(0.95),
                insertLatency.quantile(0.50), insertLatency.quantile(0.95), insertLatency.quantile(0.99),
                errorsByCause);
    }

    /** 최근 표본 링 버퍼. 잠금은 바깥(StoreMetrics)이 잡는다. */
    private static final class Samples {
        private final long[] values = new long[LATENCY_SAMPLES];
        private int count;
        private int next;

        void add(long millis) {
            values[next] = Math.max(0, millis);
            next = (next + 1) % LATENCY_SAMPLES;
            count = Math.min(count + 1, LATENCY_SAMPLES);
        }

        long quantile(double q) {
            if (count == 0) {
                return -1;
            }
            long[] sorted = Arrays.copyOf(values, count);
            Arrays.sort(sorted);
            return sorted[(int) Math.min(sorted.length - 1, Math.round(q * (sorted.length - 1)))];
        }
    }
}
