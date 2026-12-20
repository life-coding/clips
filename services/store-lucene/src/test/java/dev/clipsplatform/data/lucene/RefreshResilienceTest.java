package dev.clipsplatform.data.lucene;

// G23: 주기 새로 고침 안에서 Error(OOM 등)가 나도 새로 고침이 멈추지 않고, 멈춘 동안은 지표·상태가 그것을 드러낸다.
// I4(3,000만 건): OOM이 주기 작업을 조용히 죽여 새 문서가 35~40분 검색에 보이지 않았는데 지표는 "p50 1.2초"였다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.StringField;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.TermQuery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RefreshResilienceTest {

    private static final Duration PERIOD = Duration.ofMillis(20);
    private static final Duration STALE_LIMIT = Duration.ofMillis(300);

    @TempDir
    Path dir;

    @Test
    @DisplayName("OOM이 주기 새로 고침에서 나도 다음 주기에 다시 하고, JVM 오류 처리기를 부르며, 멈춘 동안 '쓸 수 없음'")
    void outOfMemoryInPeriodicRefreshKeepsSchedulingAndAlerts() throws Exception {
        try (LuceneIndex index = LuceneIndex.open(dir, PERIOD, STALE_LIMIT)) {
            List<VirtualMachineError> fatal = new CopyOnWriteArrayList<>();
            index.onFatal(fatal::add);
            add(index, "before");
            waitUntil(() -> visible(index, "before"));
            assertTrue(index.searchable());

            index.injectRefreshFault(() -> {
                throw new OutOfMemoryError("시험: 새로 고침 중 힙 부족");
            });
            add(index, "during");
            // 고치기 전에는 첫 실패에서 주기 작업이 사라져 실패 수가 1에서 멈췄다. 여러 주기에 걸쳐 계속 시도해야 한다.
            waitUntil(() -> index.refreshFailures() >= 5);
            assertFalse(fatal.isEmpty(), "JVM 오류 처리기를 불렀다");
            assertFalse(visible(index, "during"));
            waitUntil(() -> index.stalenessMillis() > STALE_LIMIT.toMillis());
            assertFalse(index.searchable(), "JVM 오류를 본 뒤·검색기가 한도보다 뒤처지면 조회를 받지 않는다");
            assertTrue(index.lastRefreshAgeSeconds() >= STALE_LIMIT.toMillis() / 1000.0);
        }
    }

    @Test
    @DisplayName("JVM 오류가 아닌 실패(예외·다른 Error)는 처리기를 부르지 않고, 원인이 사라지면 저절로 회복한다")
    void otherFailuresRecoverWhenTheCauseGoesAway() throws Exception {
        try (LuceneIndex index = LuceneIndex.open(dir, PERIOD, STALE_LIMIT)) {
            List<VirtualMachineError> fatal = new CopyOnWriteArrayList<>();
            index.onFatal(fatal::add);
            index.injectRefreshFault(() -> {
                throw new AssertionError("시험: 예상하지 못한 Error");
            });
            add(index, "x");
            waitUntil(() -> index.refreshFailures() >= 3 && index.stalenessMillis() > STALE_LIMIT.toMillis());
            assertFalse(index.searchable(), "검색기가 한도보다 뒤처졌다");
            assertFalse(visible(index, "x"));

            index.injectRefreshFault(() -> {
                throw new IllegalStateException("시험: 예외");
            });
            long failures = index.refreshFailures();
            waitUntil(() -> index.refreshFailures() > failures + 2);

            index.injectRefreshFault(null);
            waitUntil(() -> visible(index, "x"));
            waitUntil(index::searchable);
            assertEquals(0L, index.stalenessMillis());
            assertTrue(index.lastRefreshAgeSeconds() < 5);
            assertTrue(fatal.isEmpty(), "JVM 오류가 아니면 프로세스를 끝내지 않는다");
        }
    }

    @Test
    @DisplayName("검색 가능 지연 분위수는 검색기가 멈춘 동안 옛 표본으로 작게 남지 않는다")
    void latencyReportIsNotSmallerThanCurrentStaleness() throws Exception {
        try (LuceneIndex index = LuceneIndex.open(dir, PERIOD, STALE_LIMIT)) {
            add(index, "fast");
            waitUntil(() -> index.latency().samples() >= 1);
            long fastP50 = index.latency().percentile(0.5);
            index.injectRefreshFault(() -> {
                throw new IllegalStateException("시험");
            });
            add(index, "stuck");
            Thread.sleep(400);
            // 표본 분위수는 그대로지만(새로 고침이 성공해야 쌓인다) 내보내는 값은 지금의 대기 이상이다.
            assertEquals(fastP50, index.latency().percentile(0.5));
            long reported = ProcessMetricsReporter.honest(index.latency().percentile(0.5), index.stalenessMillis());
            assertTrue(reported >= 400, "보고 " + reported + " ms");
        }
        assertEquals(-1L, ProcessMetricsReporter.honest(-1L, 0L));
        assertEquals(1500L, ProcessMetricsReporter.honest(-1L, 1500L));
        assertEquals(1200L, ProcessMetricsReporter.honest(1200L, 300L));
    }

    @Test
    @DisplayName("넣은 것이 모두 보이면 대기 0, 새로 고침 실패 0")
    void healthyIndexReportsNoStaleness() throws Exception {
        try (LuceneIndex index = LuceneIndex.open(dir, PERIOD, STALE_LIMIT)) {
            for (int i = 0; i < 50; i++) {
                add(index, "d" + i);
            }
            waitUntil(() -> visible(index, "d49") && index.stalenessMillis() == 0L);
            assertTrue(index.searchable());
            assertEquals(0L, index.refreshFailures());
        }
    }

    private static void add(LuceneIndex index, String key) throws Exception {
        Document doc = new Document();
        doc.add(new StringField("k", key, Field.Store.NO));
        index.add(doc, System.currentTimeMillis() * 1000L);
    }

    private static boolean visible(LuceneIndex index, String key) {
        try {
            IndexSearcher searcher = index.acquire();
            try {
                return searcher.count(new TermQuery(new Term("k", key))) == 1;
            } finally {
                index.release(searcher);
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("조건이 10초 안에 참이 되지 않았다");
            }
            Thread.sleep(10);
        }
    }
}
