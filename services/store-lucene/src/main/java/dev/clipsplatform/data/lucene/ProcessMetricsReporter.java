package dev.clipsplatform.data.lucene;

// GET /internal/metrics의 본문(spec/openapi/ops-metrics.yaml ProcessMetrics)을 1초마다 미리 만든다.
// "값은 미리 계산해 두고 응답에서 계산하지 않는다" — 디스크 사용량처럼 파일을 훑는 값을 요청마다 재지 않는다.
// 모르는 값은 null이다(0으로 채우지 않는다).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.store.ConsumerRunnerMetrics;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 지표 스냅샷. 스레드 안전하다: 주기 스레드가 문자열을 만들어 volatile로 바꿔 끼우고, 요청 스레드는 읽기만 한다.
 */
final class ProcessMetricsReporter implements AutoCloseable {

    /** ops-metrics.yaml {@code ProcessName}. 배포물 이름이 아니라 역할 이름이다(ADR-0008). */
    static final String PROCESS_NAME = "store-lucene";

    /** 스냅샷 주기(초). server가 1초 주기로 가져간다(ops-metrics.yaml). */
    private static final long PERIOD_SECONDS = 1;

    private static final System.Logger LOG = System.getLogger(ProcessMetricsReporter.class.getName());

    private final Supplier<ConsumerRunnerMetrics> runner;
    private final LuceneStoreWriter writer;
    private final LuceneIndex index;
    private final Instant startedAt;
    private final ScheduledExecutorService scheduler;
    private volatile String snapshot;

    ProcessMetricsReporter(Supplier<ConsumerRunnerMetrics> runner, LuceneStoreWriter writer, LuceneIndex index,
            Instant startedAt) {
        this.runner = runner;
        this.writer = writer;
        this.index = index;
        this.startedAt = startedAt;
        this.snapshot = build();
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "metrics-snapshot");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleAtFixedRate(this::refresh, PERIOD_SECONDS, PERIOD_SECONDS, TimeUnit.SECONDS);
    }

    /** 마지막 스냅샷(JSON). */
    String snapshot() {
        return snapshot;
    }

    private void refresh() {
        try {
            snapshot = build();
        } catch (RuntimeException e) {
            // 주기 작업이 예외로 끝나면 다시 불리지 않는다. 이전 스냅샷을 두고 다음 주기에 다시 한다.
            LOG.log(System.Logger.Level.WARNING, "지표 스냅샷 실패", e);
        }
    }

    String build() {
        ConsumerRunnerMetrics metrics = runner.get();
        JsonObject.Builder root = JsonObject.builder()
                .put("process", PROCESS_NAME)
                .put("collected_at", Instant.now().toString())
                .put("started_at", startedAt.toString())
                .put("window_seconds", Json.of((double) PERIOD_SECONDS))
                .put("schema_version", FieldIds.SCHEMA_VERSION);
        root.put("stages", new JsonArray(List.of(storeInsert(metrics))));
        if (metrics != null) {
            root.put("consumers", new JsonArray(List.of(consumer(metrics))));
        }
        root.put("resources", resources());
        root.put("io", io(metrics));
        root.put("latency", latency());
        return root.build().toJson();
    }

    /**
     * {@code stages[store_insert]}. 거절한 레코드는 저장되지 않았으므로 {@code errors_total}과 {@code dropped_total}
     * 둘 다에 들어간다(store-writer.md §7 "거절·중복 건수"). 멱등 구현이라 중복은 생기지 않는다.
     */
    private JsonObject storeInsert(ConsumerRunnerMetrics metrics) {
        JsonObject.Builder stage = JsonObject.builder()
                .put("stage", "store_insert")
                .put("process", PROCESS_NAME)
                .put("events_total", writer.documentsAdded())
                .put("errors_total", writer.recordsRejected())
                .put("dropped_total", writer.recordsRejected())
                .put("bytes_per_sec", Json.ofNull())
                .put("bytes_total", Json.ofNull())
                .put("queue_depth", Json.ofNull())
                .put("p99_ms", Json.ofNull());
        if (metrics != null) {
            stage.put("eps", Json.of(metrics.writeEps()));
            stage.put("batch_size_avg", metrics.batches() == 0 ? Json.ofNull()
                    : Json.of((double) metrics.recordsWritten() / metrics.batches()));
        } else {
            stage.put("eps", Json.ofNull()).put("batch_size_avg", Json.ofNull());
        }
        return stage.build();
    }

    private static JsonObject consumer(ConsumerRunnerMetrics metrics) {
        return JsonObject.builder()
                .put("stream", metrics.stream())
                .put("consumer", metrics.consumer())
                .put("required", true)
                .put("committed_next_offset", metrics.committedNextOffset())
                .put("head_next_offset", metrics.headNextOffset())
                .put("lag_records", Math.max(0L, metrics.lagRecords()))
                .put("lag_seconds", Json.of(Math.max(0.0, metrics.lagSeconds())))
                .put("status", "ok")
                .build();
    }

    private static JsonObject resources() {
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        return JsonObject.builder()
                .put("process", PROCESS_NAME)
                .put("runtime", "jvm")
                .put("jvm_heap_used_bytes", heap.getUsed())
                .put("jvm_heap_max_bytes", heap.getMax() < 0 ? Json.ofNull() : Json.of(heap.getMax()))
                .put("threads", ManagementFactory.getThreadMXBean().getThreadCount())
                .build();
    }

    private JsonObject io(ConsumerRunnerMetrics metrics) {
        JsonObject.Builder io = JsonObject.builder();
        try {
            long disk = index.diskUsedBytes();
            long docs = index.docCount();
            io.put("store_disk_used_bytes", disk);
            io.put("bytes_per_event", docs == 0 ? Json.ofNull() : Json.of((double) disk / docs));
        } catch (IOException e) {
            io.put("store_disk_used_bytes", Json.ofNull()).put("bytes_per_event", Json.ofNull());
        }
        io.put("store_merges_running", index.mergesRunning());
        // 검색기 새로 고침(S18): 분위수보다 먼저 본다 — 새로 고침이 멈추면 이 나이가 주기(1초)를 넘어 계속 자란다.
        io.put("store_last_refresh_age_seconds", Json.of(index.lastRefreshAgeSeconds()));
        io.put("store_refresh_failures_total", index.refreshFailures());
        if (metrics != null) {
            io.put("retention_delete_active", metrics.retentionActive());
            io.put("retention_deleted_bytes_total", metrics.retentionDeletedBytes());
        }
        return io.build();
    }

    /**
     * 검색 가능 지연(ops-metrics.yaml S18). 표본은 새로 고침이 성공할 때만 쌓이므로 검색기가 멈추면 과거 값이 남는다 — 그래서
     * 지금 보이지 않는 가장 오래된 문서의 대기보다 작게 내지 않는다. 검색기가 멈추면 분위수도 함께 자란다.
     */
    private JsonObject latency() {
        long stale = index.stalenessMillis();
        long p50 = honest(index.latency().percentile(0.50), stale);
        long p95 = honest(index.latency().percentile(0.95), stale);
        return JsonObject.builder()
                .put("recv_to_searchable_p50_ms", p50 < 0 ? Json.ofNull() : Json.of(p50))
                .put("recv_to_searchable_p95_ms", p95 < 0 ? Json.ofNull() : Json.of(p95))
                .build();
    }

    /** 표본 분위수와 지금의 대기 중 큰 값. 둘 다 없으면 -1(모른다). */
    static long honest(long percentile, long stalenessMillis) {
        if (stalenessMillis <= 0) {
            return percentile;
        }
        return Math.max(percentile, stalenessMillis);
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
