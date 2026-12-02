package dev.clipsplatform.data.lucene;

// 새로 고침 두 개가 겹칠 때(주기 새로 고침 스레드 + 커밋 뒤 새로 고침) 검색 가능 지연 집계가
// ArrayIndexOutOfBoundsException을 던져 소비자 스레드를 죽이던 문제(I1 스모크)의 재현 테스트.

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.Field;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RefreshRaceTest {

    /**
     * 경쟁이 만드는 순서를 그대로 밟는다: 두 새로 고침이 같은 표본 수를 잡고, 하나가 먼저 소비한 뒤 다른 하나가
     * 끝난다. 수정 전에는 두 번째 endRefresh가 음수 길이로 arraycopy해 예외를 던졌다.
     */
    @Test
    void overlappingBeginEndDoesNotThrowAndCountsEachSampleOnce() {
        LuceneIndex.SearchableLatency latency = new LuceneIndex.SearchableLatency();
        long now = System.currentTimeMillis() * 1000L;
        for (int i = 0; i < 5; i++) {
            latency.added(now);
        }
        long first = latency.beginRefresh();
        long second = latency.beginRefresh();
        latency.endRefresh(second);
        assertDoesNotThrow(() -> latency.endRefresh(first));
        assertEquals(5, latency.samples());
    }

    /** 색인 수준: 여러 스레드가 문서를 넣는 동안 동시에 새로 고친다. 어느 새로 고침도 예외를 던지지 않는다. */
    @Test
    void concurrentRefreshesOnIndexDoNotFail(@TempDir Path dir) throws Exception {
        // 주기 새로 고침도 함께 돌게 짧게 둔다.
        try (LuceneIndex index = LuceneIndex.open(dir, Duration.ofMillis(1))) {
            int threads = 4;
            int rounds = 300;
            CountDownLatch start = new CountDownLatch(1);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            List<Thread> workers = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                Thread worker = new Thread(() -> {
                    try {
                        start.await();
                        for (int r = 0; r < rounds; r++) {
                            Document doc = new Document();
                            doc.add(new StringField("k", "v", Field.Store.NO));
                            index.add(doc, System.currentTimeMillis() * 1000L);
                            index.refresh();
                        }
                    } catch (Throwable e) {
                        failure.compareAndSet(null, e);
                    }
                });
                worker.start();
                workers.add(worker);
            }
            start.countDown();
            for (Thread worker : workers) {
                worker.join();
            }
            if (failure.get() != null) {
                throw new AssertionError("동시 새로 고침이 실패했다", failure.get());
            }
            index.refresh();
            assertEquals(threads * rounds, index.latency().samples());
            assertEquals(0, index.refreshFailures());
            assertTrue(index.latency().percentile(0.5) >= 0);
        }
    }
}
