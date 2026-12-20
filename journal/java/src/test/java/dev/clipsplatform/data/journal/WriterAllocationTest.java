package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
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
 * 세그먼트마다 생기는 할당까지 레코드 수로 나눈 값이다. group commit은 운영에서 배경 스레드가 하므로 측정
 * 구간 밖(라운드 사이)에서 직접 부른다. 예열 뒤 여러 라운드를 재고 중앙값으로 판정한다.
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
            long tid = Thread.currentThread().threadId();
            // 예열: JIT(C2까지), 버퍼 확장, JDK의 스레드별 임시 direct 버퍼 캐시, 처음 부르는 경로의 클래스 로딩.
            // 라운드와 같은 모양(append 뒤 commit)으로 돌려야 측정 라운드에서 처음 밟는 경로가 없다.
            for (int round = 0; round < WARMUP_ROUNDS; round++) {
                appendRound(w, records);
                w.commit();
            }
            double[] perRecord = new double[MEASURE_ROUNDS];
            double[] perBlock = new double[MEASURE_ROUNDS];
            for (int round = 0; round < MEASURE_ROUNDS; round++) {
                long bytesBefore = w.metrics().appendedBytesTotal();
                long before = threads.getThreadAllocatedBytes(tid);
                appendRound(w, records);
                long after = threads.getThreadAllocatedBytes(tid);
                // commit은 측정 구간 밖에서 한다. group commit(head 파일 교체)은 운영에서 배경 스레드가 하고,
                // 쌓인 색인 항목 버퍼가 라운드마다 커지는 것(측정 설정만의 인공물)도 막는다.
                w.commit();
                long blocks = Math.max(1, (w.metrics().appendedBytesTotal() - bytesBefore) / cfg.blockBytes());
                perRecord[round] = (double) (after - before) / ROUND_RECORDS;
                perBlock[round] = (double) (after - before) / blocks;
                System.out.printf("C4 할당 라운드 %d: append %d건(블록 약 %d개), 할당 %d바이트, 레코드당 %.3f바이트, "
                        + "블록당 %.0f바이트%n", round, ROUND_RECORDS, blocks, after - before,
                        perRecord[round], perBlock[round]);
            }
            // 중앙값으로 본다. 한 라운드에 낀 일회성 할당(지연된 JIT 재컴파일의 deopt 경로, 다른 스레드와 겹친
            // TLAB 교체 시점)이 판정을 흔들지 않게 한다. 기준 자체는 그대로다.
            double medianRecord = median(perRecord);
            double medianBlock = median(perBlock);
            System.out.printf("C4 할당(중앙값): 레코드당 %.3f바이트, 블록당 %.0f바이트%n", medianRecord, medianBlock);
            // 객체 하나는 헤더만 12~16바이트다. 레코드당 4바이트 미만이면 레코드마다 객체를 만들지 않는다는 뜻이다
            // (Go TestAppendDoesNotAllocate의 "1건당 1회 미만"과 같은 기준).
            assertTrue(medianRecord < 4.0, () -> "레코드당 %.3f바이트 할당. 쓰기 경로가 레코드마다 할당한다"
                    .formatted(medianRecord));
            // 블록마다 생기는 상수 할당도 묶어 둔다. /proc/mounts를 블록마다 읽던 회귀(블록당 약 8.5KB)를 이 기준이
            // 잡는다. 남는 것은 JDK 파일 채널의 위치 쓰기·statvfs 결과 객체 같은 수백 바이트다(C4 결과 절).
            assertTrue(medianBlock < 2048, () -> "블록당 %.0f바이트 할당. 블록 쓰기 경로에 할당이 늘었다"
                    .formatted(medianBlock));
        }
    }

    private static final int WARMUP_ROUNDS = 5;
    private static final int MEASURE_ROUNDS = 5;
    private static final int ROUND_RECORDS = 100_000;

    private static void appendRound(JournalWriter w, JournalRecordBuilder[] records) throws IOException {
        for (int i = 0; i < ROUND_RECORDS; i++) {
            w.append(records[i % records.length]);
        }
    }

    private static double median(double[] values) {
        double[] sorted = values.clone();
        java.util.Arrays.sort(sorted);
        return sorted[sorted.length / 2];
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
