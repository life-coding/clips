package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 장애 테스트 4종 (C4 산출물 4, Go {@code failure_test.go}와 같은 것).
 *
 * <ol>
 *   <li>강제 종료 직후 재시작 복구 — {@link #recoversAfterForcedKill}
 *   <li>꼬리 절단 감지 — {@link #garbageAfterTailIsDiscardedAndWriteContinues},
 *       {@link #tornLastBlockIsDetectedByCrc}
 *   <li>공간 부족 시 명확한 오류 — {@link #failsClearlyWhenBothLocationsFull} (+ {@link #spillsWhenPrimaryFills})
 *   <li>느린 소비자 보호 — {@link #slowConsumerHoldsSegments}, {@link #forceDeleteWarnsAndLagsConsumer}
 * </ol>
 */
class WriterFailureTest {

    private static final long SEGMENT_BYTES = 256 << 10;

    @TempDir Path base;

    /** 부모와 자식이 같은 설정을 쓴다. 다르면 복구가 다른 상한으로 돌아 테스트가 뜻을 잃는다. */
    static WriterConfig killConfig(Path dir) {
        return WriterTestSupport.smallConfig(dir).build();
    }

    private WriterTestSupport.CapturingLogger log;

    /** performance 모드 환경. spill·강제 삭제는 바이트 한도로 결정적으로 유발한다(공유 tmpfs를 채우지 않는다). */
    private WriterConfig.Builder perfConfig(WriterTestSupport.TestClock clock) {
        log = new WriterTestSupport.CapturingLogger();
        return WriterTestSupport.smallConfig(base)
                .mode(WriterConfig.Mode.PERFORMANCE)
                .spillRoot(base.resolve("spill"))
                .logger(log)
                .clock(clock);
    }

    private static void write(JournalWriter w, int from, int count) throws IOException {
        JournalRecordBuilder b = new JournalRecordBuilder();
        for (int i = 0; i < count; i++) {
            w.append(WriterTestSupport.fixtureRecord(b, from + i));
        }
        w.commit();
    }

    /** {@code count}건을 끊김 없이 읽는다. 내용이 fixtureRecord(offset)와 같은지도 본다. */
    private static void readContiguous(WriterConfig cfg, String consumer, int count, boolean commit)
            throws IOException {
        try (JournalReader r = new JournalReader(WriterTestSupport.readerConfig(cfg, consumer))) {
            for (int i = 0; i < count; i++) {
                assertTrue(r.next(), "offset " + i + "까지 읽어야 한다");
                assertEquals(i, r.offset(), "구멍이 생겼다");
                WriterTestSupport.assertFixtureRecord(i, r.record());
            }
            if (commit) {
                r.commit();
            }
        }
    }

    private static void assertAllSegmentsIntact(WriterConfig cfg) throws IOException {
        SegmentScanner scanner = new SegmentScanner(new SegmentScanner.Options(cfg.maxRecordBytes(), true, true));
        for (StreamLayout.SegmentRef ref : cfg.layout().listSegments()) {
            SegmentScanner.Scan scan = scanner.scanFile(ref, true);
            assertFalse(scan.corrupt, () -> ref.segmentPath() + ": " + scan.corruptReason);
        }
    }

    // --- 1. 강제 종료 ------------------------------------------------------------

    @Test
    void recoversAfterForcedKill() throws Exception {
        String java = ProcessHandle.current().info().command().orElseThrow();
        Process child = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
                WriterKillChild.class.getName(), base.toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        long committed = 0;
        try (BufferedReader out = new BufferedReader(
                new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            // 세그먼트 전환을 몇 번 지난 뒤에 죽인다.
            while ((line = out.readLine()) != null) {
                committed = Long.parseLong(line.substring("committed ".length()));
                if (committed >= 3000) {
                    break;
                }
            }
        } finally {
            // Linux에서는 SIGKILL이다. close도 종료 훅도 돌지 않는다.
            child.destroyForcibly();
            assertTrue(child.waitFor(30, TimeUnit.SECONDS), "자식이 끝나지 않는다");
        }
        assertTrue(committed >= 3000, "자식이 commit을 보고하지 못했다: " + committed);

        WriterConfig cfg = killConfig(base);
        long recovered;
        try (JournalWriter w = JournalWriter.open(cfg)) {
            recovered = w.nextOffset();
            assertTrue(recovered >= committed,
                    "복구된 next_offset=%d < 자식이 commit한 %d. 지속된 레코드를 잃었다".formatted(recovered, committed));
            // 복구 뒤에도 계속 쓸 수 있어야 한다.
            write(w, (int) recovered, 10);
        }
        assertAllSegmentsIntact(cfg);
        readContiguous(cfg, "kill", (int) recovered + 10, false);
    }

    // --- 2. 꼬리 절단 ------------------------------------------------------------

    @Test
    void garbageAfterTailIsDiscardedAndWriteContinues() throws Exception {
        WriterTestSupport.CapturingLogger log = new WriterTestSupport.CapturingLogger();
        WriterConfig cfg = WriterTestSupport.smallConfig(base).logger(log).build();
        long durableNext;
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 400);
            durableNext = w.nextOffset();
        }
        // 마지막 블록 뒤를 0이 아닌 쓰레기로 덮는다. 전원 장애 뒤 섹터에 옛 데이터가 남은 상황이다.
        Head head = new OffsetStore(cfg.layout()).readHead().orElseThrow();
        overwrite(cfg.layout().listSegments().get(0).segmentPath(), head.dataEnd(),
                "BLK1GARBAGEGARBAGEGARBAGE".getBytes(StandardCharsets.US_ASCII));

        try (JournalWriter w = JournalWriter.open(cfg)) {
            assertEquals(durableNext, w.nextOffset(), "지속된 레코드를 잃거나 더 읽었다");
            assertTrue(log.count("손상된 꼬리") > 0, () -> "꼬리 절단 경고가 없다: " + log.messages());
            write(w, (int) durableNext, 100);
        }
        assertAllSegmentsIntact(cfg);
        readContiguous(cfg, "tail", (int) durableNext + 100, false);
    }

    @Test
    void tornLastBlockIsDetectedByCrc() throws Exception {
        WriterTestSupport.CapturingLogger log = new WriterTestSupport.CapturingLogger();
        WriterConfig cfg = WriterTestSupport.smallConfig(base).logger(log).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 600);
        }
        StreamLayout.SegmentRef ref = cfg.layout().listSegments().get(0);
        List<IndexEntry> entries = SegmentIndex.readOrNull(ref).entries();
        assertTrue(entries.size() >= 2, "블록이 둘 이상이어야 한다");
        IndexEntry last = entries.get(entries.size() - 1);
        // 마지막 블록 payload의 뒤쪽을 0으로 덮는다(찢어진 쓰기). payload_crc32c가 어긋난다.
        overwrite(ref.segmentPath(), last.filePos() + SegmentFormat.BLOCK_HEADER_LEN + last.compressedLen() / 2,
                new byte[(int) (last.compressedLen() / 2)]);

        try (JournalWriter w = JournalWriter.open(cfg)) {
            assertEquals(last.firstOffset(), w.nextOffset(), "손상된 블록부터 버려야 한다");
            assertTrue(log.count("payload_crc32c 불일치") > 0, () -> "CRC 경고가 없다: " + log.messages());
            write(w, (int) last.firstOffset(), 50);
        }
        assertAllSegmentsIntact(cfg);
        readContiguous(cfg, "torn", (int) last.firstOffset() + 50, false);
    }

    private static void overwrite(Path file, long pos, byte[] bytes) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            DurableFiles.writeFully(ch, ByteBuffer.wrap(bytes), pos);
        }
    }

    // --- 3. 공간 부족 ------------------------------------------------------------

    @Test
    void failsClearlyWhenBothLocationsFull() throws Exception {
        WriterConfig cfg = perfConfig(new WriterTestSupport.TestClock(WriterTestSupport.CLOCK_US))
                .primaryMaxBytes(SEGMENT_BYTES + 4096)
                .spillMaxBytes(4096)
                .build();
        JournalWriter w = JournalWriter.open(cfg);
        JournalRecordBuilder b = new JournalRecordBuilder();
        JournalWriteException failure = null;
        long start = System.nanoTime();
        for (int i = 0; i < 200_000 && failure == null; i++) {
            try {
                w.append(WriterTestSupport.fixtureRecord(b, i));
            } catch (JournalWriteException e) {
                failure = e;
            }
        }
        assertNotNull(failure, "공간이 없는데 append가 계속 성공했다");
        JournalWriteException noSpace = failure;
        assertEquals(JournalWriteException.Reason.NO_SPACE, noSpace.reason());
        // 운영자가 무엇을 늘릴지 알 수 있게 판단 근거가 메시지에 있어야 한다.
        assertTrue(noSpace.getMessage().contains("바이트 한도"), () -> "판단 근거가 없다: " + noSpace.getMessage());
        // 무한 재시도로 감싸지 않는다: 바로 실패한다.
        assertTrue(System.nanoTime() - start < Duration.ofSeconds(30).toNanos());
        // 공간이 없으면 마지막 commit도 실패하고 close가 그것을 알린다(쓰지 못한 블록을 성공으로 보고하지 않는다).
        assertThrows(IOException.class, w::close);
        assertAllSegmentsIntact(cfg);
    }

    /**
     * 복구 스캔은 블록 {@code first_offset}이 앞 블록의 끝과 이어지지 않으면 거기를 손상으로 보고 끊는다(§6 3번). 꼬리를 잘라
     * 이어 쓴 뒤 다시 죽으면 잘라낸 뒤의 옛 블록이 온전한 채로 다시 보일 수 있다(Go
     * {@code TestRecoveryCutsAtDiscontinuousFirstOffset}와 같다).
     */
    @Test
    void recoveryCutsAtDiscontinuousFirstOffset() throws Exception {
        WriterConfig cfg = killConfig(base);
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 4);
            write(w, 4, 4);
        }
        StreamLayout.SegmentRef first = cfg.layout().listSegments().get(0);
        List<IndexEntry> entries = SegmentIndex.readOrNull(first).entries();
        assertEquals(2, entries.size());
        long pos = entries.get(1).filePos();
        ByteBuffer hdr = SegmentFormat.littleEndian(ByteBuffer.allocate(SegmentFormat.BLOCK_HEADER_LEN));
        try (FileChannel ch = FileChannel.open(first.segmentPath(), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            while (hdr.hasRemaining()) {
                ch.read(hdr, pos + hdr.position());
            }
            hdr.putLong(24, 100); // first_offset. 헤더 CRC는 맞춘다 — 블록 자체는 온전해 보인다
            hdr.putInt(52, SegmentFormat.crc32c(hdr.array(), 0, 52));
            DurableFiles.writeFully(ch, ByteBuffer.wrap(hdr.array()), pos);
        }
        try (JournalWriter w = JournalWriter.open(cfg)) {
            assertEquals(4, w.nextOffset(), "이어지지 않는 블록에서 끊어야 한다");
        }
    }

    /**
     * 복구가 손상 지점에서 잘라 {@code head}보다 앞으로 돌아가면 새 세대를 연다(§6 9번, Go
     * {@code TestRecoveryCutBelowHeadStartsNewGeneration}와 같다). 손상이 없으면 세대는 그대로다.
     */
    @Test
    void recoveryCutBelowHeadStartsNewGeneration() throws Exception {
        WriterConfig cfg = killConfig(base);
        Generation first;
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 4);
            write(w, 4, 4);
            first = w.generation();
        }
        try (JournalWriter w = JournalWriter.open(cfg)) {
            assertEquals(first, w.generation(), "손상이 없는데 세대가 바뀌었다");
        }
        StreamLayout.SegmentRef seg = cfg.layout().listSegments().get(0);
        long pos = SegmentIndex.readOrNull(seg).entries().get(1).filePos() + SegmentFormat.BLOCK_HEADER_LEN + 3;
        try (FileChannel ch = FileChannel.open(seg.segmentPath(), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            ByteBuffer one = ByteBuffer.allocate(1);
            ch.read(one, pos);
            one.put(0, (byte) (one.get(0) ^ 0xFF));
            DurableFiles.writeFully(ch, one.clear(), pos);
        }
        try (JournalWriter w = JournalWriter.open(cfg)) {
            assertEquals(4, w.nextOffset());
            assertFalse(first.equals(w.generation()), "복구가 head(8)보다 앞(4)에서 잘랐는데 세대가 그대로다");
        }
    }

    /** 세그먼트 헤더의 {@code base_offset}이 파일 이름과 다르면 열기를 거부한다(§6 3번). 이어 쓸 offset을 정할 수 없다. */
    @Test
    void recoveryRefusesBaseOffsetNotMatchingName() throws Exception {
        WriterConfig cfg = killConfig(base);
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 4);
        }
        StreamLayout.SegmentRef first = cfg.layout().listSegments().get(0);
        Files.move(first.segmentPath(), first.segmentPath().resolveSibling(JournalNames.segmentFileName(7)));
        Files.deleteIfExists(first.indexPath());
        assertThrows(IOException.class, () -> JournalWriter.open(cfg).close());
    }

    /**
     * 레코드를 블록에 넣은 <b>뒤</b> 이어진 블록 내보내기가 실패해도 그 append는 성공(offset)이다. 레코드는 블록 버퍼에 남아
     * 다음 내보내기에 들어가므로, 예외를 던지면 호출자가 다시 넣어 같은 레코드가 두 offset으로 저장된다. 실패는 다음 호출이
     * 넣기 전에 다시 내보내다 알린다 — 그때는 offset을 주지 않는다(Go {@code TestAppendReturnsOffsetWhenTrailingFlushFails}와 같다).
     *
     * <p>프레임 8192바이트 레코드 8건이 목표 블록(64KiB)을 정확히 채우므로 모든 내보내기가 "넣은 뒤"에 일어난다.
     */
    @Test
    void appendThatFilledTheBlockSucceedsEvenIfTrailingFlushFails() throws Exception {
        WriterConfig cfg = perfConfig(new WriterTestSupport.TestClock(WriterTestSupport.CLOCK_US))
                .compression(SegmentFormat.COMPRESSION_NONE)
                .primaryMaxBytes(SEGMENT_BYTES + 4096)
                .spillMaxBytes(4096)
                .build();
        JournalWriter w = JournalWriter.open(cfg);
        byte[] rec = new byte[8192 - SegmentFormat.RECORD_FRAME_LEN];
        JournalWriteException failure = null;
        long failedCall = -1;
        for (int i = 0; i < 10_000 && failure == null; i++) {
            long before = w.nextOffset();
            try {
                assertEquals(before, w.appendRaw(rec, 0, rec.length, i));
            } catch (JournalWriteException e) {
                failure = e;
                failedCall = before;
            }
        }
        assertNotNull(failure, "공간이 없는데 append가 계속 성공했다");
        assertEquals(JournalWriteException.Reason.NO_SPACE, failure.reason());
        // 실패한 호출은 offset을 받지 않았다: 다음 offset이 그대로다. 고치기 전에는 실패한 호출의 레코드가 이미 들어가 있었다.
        assertEquals(failedCall, w.nextOffset(), "예외를 던진 append가 레코드를 넣었다(다시 넣으면 중복)");
        // 실패는 넣기 전의 내보내기에서 났다: 블록 버퍼가 꽉 찬 채로 남아 있다(레코드 8건 단위).
        assertEquals(0, failedCall % 8, "넣은 뒤의 내보내기 실패가 예외로 올라왔다");
        assertThrows(IOException.class, w::close);
    }

    @Test
    void spillsWhenPrimaryFills() throws Exception {
        WriterConfig cfg = perfConfig(new WriterTestSupport.TestClock(WriterTestSupport.CLOCK_US))
                .primaryMaxBytes(SEGMENT_BYTES * 3)
                .spillMaxBytes(SEGMENT_BYTES * 50)
                .build();
        int count = 12_000;
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, count);
            w.runRetention();
            assertTrue(w.metrics().spillEventsTotal() > 0, "spill 지표가 0이다");
        }
        long spilled = cfg.layout().listSegments().stream()
                .filter(r -> r.location() == StreamLayout.Location.SPILL).count();
        assertTrue(spilled > 0, "spill이 일어나지 않았다");
        // 소비자는 두 위치에 걸친 레코드를 끊김 없이 읽는다.
        readContiguous(cfg, "spill", count, false);
    }

    // --- 4. 느린 소비자 ----------------------------------------------------------

    @Test
    void slowConsumerHoldsSegments() throws Exception {
        WriterTestSupport.TestClock clock = new WriterTestSupport.TestClock(WriterTestSupport.CLOCK_US);
        WriterConfig cfg = perfConfig(clock)
                .primaryMaxBytes(SEGMENT_BYTES * 100)
                .spillMaxBytes(SEGMENT_BYTES * 100)
                .build();
        int count = 10_000;
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, count);
            w.rotate();
            clock.advance(WriterConfig.minRetentionFor(cfg.stream()).multipliedBy(2));
            assertEquals(List.of(), w.runRetention().deleted(), "필수 소비자가 뒤처져 있는데 삭제했다");

            readContiguous(cfg, "store", count, true);
            assertEquals(List.of(), w.runRetention().deleted(), "archive가 아직 뒤처져 있다. 모두 지나야 한다");

            readContiguous(cfg, "archive", count, true);
            RetentionReport report = w.runRetention();
            assertFalse(report.deleted().isEmpty(), "필수 소비자가 모두 지났는데 삭제되지 않았다");
            assertEquals(List.of(), report.forceDeleted(), "일반 삭제로 처리돼야 한다");
        }
    }

    @Test
    void forceDeleteWarnsAndLagsConsumer() throws Exception {
        WriterConfig cfg = perfConfig(new WriterTestSupport.TestClock(WriterTestSupport.CLOCK_US))
                .primaryMaxBytes(SEGMENT_BYTES * 3)
                .spillMaxBytes(SEGMENT_BYTES * 2)
                .build();
        OffsetStore offsets = new OffsetStore(cfg.layout());
        try (JournalWriter w = JournalWriter.open(cfg)) {
            // archive 소비자가 맨 앞에 멈춰 있다.
            offsets.writeConsumer(JournalNames.CONSUMER_ARCHIVE, new ConsumerOffset(0, 0, 0));
            write(w, 0, 20_000);
            w.runRetention();
            assertTrue(w.metrics().segmentsForceDeletedTotal() > 0, "강제 삭제가 일어나지 않았다");
        }
        assertTrue(log.count("강제 삭제했다(유실 발생)") > 0, () -> "강제 삭제 경고가 없다: " + log.messages());
        assertTrue(log.count("lagging_consumers=[archive") > 0, () -> "뒤처진 소비자를 알리지 않았다: " + log.messages());

        // 추월당한 소비자는 자동으로 건너뛰지 않고 오류를 받는다.
        ReaderConfig archive = WriterTestSupport.readerConfig(cfg, JournalNames.CONSUMER_ARCHIVE);
        try (JournalReader r = new JournalReader(archive)) {
            fail("추월당한 소비자가 열렸다: " + r.nextReadOffset());
        } catch (OffsetOutOfRangeException expected) {
            // 운영자가 되돌리면 다시 읽을 수 있다.
        }
        long earliest = cfg.layout().listSegments().get(0).baseOffset();
        assertTrue(earliest > 0);
        offsets.writeConsumer(JournalNames.CONSUMER_ARCHIVE, new ConsumerOffset(earliest, 0, 0));
        try (JournalReader r = new JournalReader(archive)) {
            assertTrue(r.next());
            assertEquals(earliest, r.offset());
        }
    }
}
