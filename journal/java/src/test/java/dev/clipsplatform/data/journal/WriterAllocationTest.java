package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 쓰기 핫패스의 레코드당 할당 측정 (C4 완료 기준). Go {@code TestAppendDoesNotAllocate}의 Java판이다.
 *
 * <p>{@code com.sun.management.ThreadMXBean#getCurrentThreadAllocatedBytes}로 append 구간에서 이 스레드가 할당한
 * 바이트를 잰다. 측정 구간은 블록 flush(압축·위치 쓰기)와 세그먼트 전환까지 포함한다 — 레코드마다가 아니라 블록·
 * 세그먼트마다 생기는 할당까지 레코드 수로 나눈 값이다. group commit(헤더 파일 교체, 수백 바이트)은 배경 스레드
 * 대신 이 스레드에서 돌지 않게 간격을 길게 두고, commit_bytes 한도도 측정 구간 밖으로 둔다.
 *
 * <p>간이 처리량도 함께 출력한다. <b>판정용 측정이 아니다</b>(I1이 한다).
 */
class WriterAllocationTest {

    @TempDir Path base;

    @Test
    void appendAllocatesNothingPerRecord() throws Exception {
        java.lang.management.ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        assumeTrue(bean instanceof com.sun.management.ThreadMXBean, "할당 측정을 지원하지 않는 JVM");
        com.sun.management.ThreadMXBean threads = (com.sun.management.ThreadMXBean) bean;
        assumeTrue(threads.isThreadAllocatedMemorySupported() && threads.isThreadAllocatedMemoryEnabled());

        WriterConfig cfg = WriterTestSupport.smallConfig(base)
                .segmentBytes(64L << 20)
                .blockBytes(SegmentFormat.DEFAULT_BLOCK_BYTES)
                .commitBytes(1L << 40)
                .commitInterval(Duration.ofHours(1))
                .build();

        // 레코드를 미리 만든다. 측정 대상은 journal 쓰기 경로이고 테스트 레코드 생성 비용이 섞이면 안 된다.
        int distinct = 1024;
        JournalRecordBuilder[] records = new JournalRecordBuilder[distinct];
        for (int i = 0; i < distinct; i++) {
            records[i] = WriterTestSupport.fixtureRecord(new JournalRecordBuilder(), i);
        }

        try (JournalWriter w = JournalWriter.open(cfg)) {
            // 예열: JIT, 버퍼 확장, JDK의 스레드별 임시 direct 버퍼 캐시.
            for (int i = 0; i < 50_000; i++) {
                w.append(records[i % distinct]);
            }
            int n = 200_000;
            long tid = Thread.currentThread().threadId();
            long bytesBefore = w.metrics().appendedBytesTotal();
            long before = threads.getThreadAllocatedBytes(tid);
            for (int i = 0; i < n; i++) {
                w.append(records[i % distinct]);
            }
            long after = threads.getThreadAllocatedBytes(tid);
            long blocks = (w.metrics().appendedBytesTotal() - bytesBefore) / cfg.blockBytes();
            double perRecord = (double) (after - before) / n;
            double perBlock = (double) (after - before) / Math.max(1, blocks);
            System.out.printf("C4 할당: append %d건(블록 약 %d개), 이 스레드 할당 %d바이트, 레코드당 %.3f바이트, "
                    + "블록당 %.0f바이트%n", n, blocks, after - before, perRecord, perBlock);
            // 객체 하나는 헤더만 12~16바이트다. 레코드당 4바이트 미만이면 레코드마다 객체를 만들지 않는다는 뜻이다
            // (Go TestAppendDoesNotAllocate의 "1건당 1회 미만"과 같은 기준). 남는 것은 블록·세그먼트마다 생기는
            // 상수 할당이다(JDK 파일 채널의 위치 쓰기 등, C4 결과 절).
            assertTrue(perRecord < 4.0, () -> "레코드당 %.3f바이트 할당. 쓰기 경로가 레코드마다 할당한다"
                    .formatted(perRecord));
        }
    }

    /** 간이 처리량. 판정용이 아니다(I1). 결과 절에 옮겨 적는다. */
    @Test
    void simpleThroughput() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base)
                .segmentBytes(SegmentFormat.DEFAULT_SEGMENT_BYTES)
                .blockBytes(SegmentFormat.DEFAULT_BLOCK_BYTES)
                .maxRecordBytes(SegmentFormat.DEFAULT_MAX_RECORD_BYTES)
                .commitInterval(WriterConfig.DEFAULT_COMMIT_INTERVAL)
                .commitBytes(WriterConfig.DEFAULT_COMMIT_BYTES)
                .build();
        int distinct = 1024;
        JournalRecordBuilder[] records = new JournalRecordBuilder[distinct];
        for (int i = 0; i < distinct; i++) {
            records[i] = WriterTestSupport.fixtureRecord(new JournalRecordBuilder(), i);
        }
        int recordBytes = records[0].prepare();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            for (int i = 0; i < 100_000; i++) {
                w.append(records[i % distinct]);
            }
            int n = 500_000;
            long start = System.nanoTime();
            for (int i = 0; i < n; i++) {
                w.append(records[i % distinct]);
            }
            w.commit();
            double seconds = (System.nanoTime() - start) / 1e9;
            WriterMetrics m = w.metrics();
            System.out.printf("C4 처리량: %d건 %.2fs = %.0f건/s, 레코드 약 %dB, 압축률 %.2f배%n",
                    n, seconds, n / seconds, recordBytes, m.compressionRatio());
            assertTrue(n / seconds > 10_000, "처리량이 비정상적으로 낮다");
        }
    }
}
