package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * reader의 자원: 읽고 지나간 세그먼트를 바로 놓아주는지(메모리 맵을 GC에 맡기지 않는다), 읽기 핫패스가 레코드마다 객체를
 * 만들지 않는지(AGENTS.md §5.6).
 *
 * <p>왜 맵을 GC에 맡기면 안 되나: tmpfs에서 지운 세그먼트의 RAM은 맵이 풀릴 때 돌아온다. GC가 늦으면 그만큼 tmpfs가 차 spill과
 * 강제 삭제가 더 돈다. Windows에서는 맵이 남은 파일을 지울 수도 없다.
 */
class ReaderResourceTest {

    @TempDir Path base;

    private static void write(JournalWriter w, int from, int count) throws IOException {
        JournalRecordBuilder b = new JournalRecordBuilder();
        for (int i = 0; i < count; i++) {
            w.append(WriterTestSupport.fixtureRecord(b, from + i));
        }
        w.commit();
    }

    @Test
    void segmentIsReleasedWhenReaderMovesOn() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 10);
            w.rotate();
            write(w, 10, 10);
        }
        List<StreamLayout.SegmentRef> segments = cfg.layout().listSegments();
        assertEquals(2, segments.size());
        Path first = segments.get(0).segmentPath();

        try (JournalReader r = new JournalReader(WriterTestSupport.readerConfig(cfg, JournalNames.CONSUMER_STORE))) {
            for (int i = 0; i < 11; i++) { // 두 번째 세그먼트의 첫 레코드까지 읽는다
                assertTrue(r.next());
                assertEquals(i, r.offset());
            }
            assertFalse(mappedNow(first), "지나간 세그먼트가 아직 맵에 남아 있다: " + first);
            // Windows는 맵이 남은 파일의 크기를 바꾸지 못한다(사용자 맵 구역이 열린 파일). 맵을 놓았으면 성공한다.
            try (FileChannel ch = FileChannel.open(first, StandardOpenOption.WRITE)) {
                ch.truncate(SegmentFormat.SEGMENT_HEADER_LEN);
            }
            // 보관이 지운다.
            Files.delete(first);
            Files.deleteIfExists(segments.get(0).indexPath());
            for (int i = 11; i < 20; i++) {
                assertTrue(r.next());
                assertEquals(i, r.offset());
            }
        }
        assertFalse(mappedNow(segments.get(1).segmentPath()), "닫은 reader의 세그먼트가 맵에 남아 있다");
    }

    /** 이 프로세스가 path를 메모리 맵으로 들고 있는지. /proc가 없으면(Windows·macOS) false — 그때는 위의 지우기가 본다. */
    private static boolean mappedNow(Path path) throws IOException {
        Path maps = Path.of("/proc/self/maps");
        if (!Files.isReadable(maps)) {
            return false;
        }
        String needle = path.toAbsolutePath().toString();
        return Files.readAllLines(maps).stream().anyMatch(line -> line.endsWith(needle));
    }

    @Test
    void nextAllocatesNothingPerRecord() throws Exception {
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
        int total = ROUNDS * ROUND_RECORDS + WARMUP_RECORDS;
        try (JournalWriter w = JournalWriter.open(cfg)) {
            JournalRecordBuilder b = new JournalRecordBuilder();
            for (int i = 0; i < total; i++) {
                w.append(WriterTestSupport.fixtureRecord(b, i % 1024));
            }
            w.commit();
        }
        try (JournalReader r = new JournalReader(WriterTestSupport.readerConfig(cfg, JournalNames.CONSUMER_STORE))) {
            long tid = Thread.currentThread().threadId();
            long sink = 0;
            for (int i = 0; i < WARMUP_RECORDS; i++) { // 예열: JIT, 버퍼 확장, 클래스 로딩
                assertTrue(r.next());
                sink += r.eventTimeUs();
            }
            double[] perRecord = new double[ROUNDS];
            for (int round = 0; round < ROUNDS; round++) {
                long before = threads.getThreadAllocatedBytes(tid);
                for (int i = 0; i < ROUND_RECORDS; i++) {
                    if (!r.next()) {
                        throw new AssertionError("레코드가 모자란다");
                    }
                    sink += r.eventTimeUs();
                }
                long after = threads.getThreadAllocatedBytes(tid);
                perRecord[round] = (double) (after - before) / ROUND_RECORDS;
                System.out.printf("reader 할당 라운드 %d: 레코드당 %.3f바이트%n", round, perRecord[round]);
            }
            assertTrue(sink != 0);
            double[] sorted = perRecord.clone();
            java.util.Arrays.sort(sorted);
            double median = sorted[sorted.length / 2];
            // 블록마다 생기는 상수 할당(블록 헤더 값 객체 등)을 레코드 수로 나누면 1바이트 아래다. 4바이트 이상이면 레코드마다
            // 객체를 만든다는 뜻이다(WriterAllocationTest와 같은 기준).
            assertTrue(median < 4.0, () -> "레코드당 %.3f바이트 할당. 읽기 경로가 레코드마다 할당한다".formatted(median));
        }
    }

    private static final int WARMUP_RECORDS = 200_000;
    private static final int ROUNDS = 5;
    private static final int ROUND_RECORDS = 50_000;
}
