package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Java writer의 정상 경로. Go {@code journal_test.go}와 같은 시나리오를 Java로 옮겼다: 왕복, 세그먼트 전환과
 * seal, 배치, 크기 상한, 큰 레코드, 비압축 블록, 재시작 이어쓰기, 설정 키, 잠금.
 */
class JournalWriterTest {

    @TempDir Path base;

    private static long[] writeFixture(JournalWriter w, int from, int count) throws IOException {
        JournalRecordBuilder b = new JournalRecordBuilder();
        long[] offsets = new long[count];
        for (int i = 0; i < count; i++) {
            offsets[i] = w.append(WriterTestSupport.fixtureRecord(b, from + i));
        }
        return offsets;
    }

    /** {@code count}건을 읽어 fixtureRecord와 대조하고, 그 뒤에 더 없는지 본다. */
    private static void readAndCheck(WriterConfig cfg, String consumer, int count) throws IOException {
        try (JournalReader r = new JournalReader(WriterTestSupport.readerConfig(cfg, consumer))) {
            for (int i = 0; i < count; i++) {
                assertTrue(r.next(), "offset " + i + "을 읽어야 한다");
                assertEquals(i, r.offset());
                WriterTestSupport.assertFixtureRecord(i, r.record());
            }
            assertFalse(r.next(), "쓴 것보다 더 읽혔다");
            assertEquals(0, r.skippedRecords());
        }
    }

    @Test
    void writeReadRoundTrip() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            long[] offsets = writeFixture(w, 0, 500);
            for (int i = 0; i < offsets.length; i++) {
                assertEquals(i, offsets[i]);
            }
            assertEquals(500, w.nextOffset());
            // commit 전에는 head가 움직이지 않는다(append 성공 ≠ 지속됨).
            assertTrue(w.metrics().headNextOffset() < 500, "commit 전에 전부 공개되면 안 된다");
            w.commit();
            assertEquals(500, w.metrics().headNextOffset());
            assertTrue(w.metrics().compressionRatio() > 2, "LZ4가 실제로 듣는다");
        }
        readAndCheck(cfg, "rt", 500);
    }

    @Test
    void segmentsRollAndSeal() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            writeFixture(w, 0, 10000); // 256KiB 세그먼트 여러 개
            w.commit();
        }
        StreamLayout layout = cfg.layout();
        List<StreamLayout.SegmentRef> segs = layout.listSegments();
        assertTrue(segs.size() >= 3, "세그먼트가 여러 개여야 한다: " + segs.size());
        // 마지막을 뺀 세그먼트는 sealed다(꼬리 magic + SEALED 비트).
        SegmentScanner scanner = new SegmentScanner(new SegmentScanner.Options(cfg.maxRecordBytes(), true, true));
        long expectedBase = 0;
        for (int i = 0; i < segs.size(); i++) {
            SegmentScanner.Scan scan = scanner.scanFile(segs.get(i), true);
            assertFalse(scan.corrupt, scan.corruptReason);
            assertEquals(expectedBase, scan.header.baseOffset(), "세그먼트 사이에 구멍이 없어야 한다");
            expectedBase = scan.nextOffset;
            boolean last = i == segs.size() - 1;
            assertEquals(!last, scan.sealed, "sealed 여부 " + i);
            if (!last) {
                assertTrue(scan.header.sealedBitSet(), "SEALED 비트");
            }
            assertEquals(scan.entries.size(), SegmentIndex.readOrNull(segs.get(i)).size(), ".idx 항목 수");
        }
        assertEquals(10000, expectedBase);
        readAndCheck(cfg, "roll", 10000);
    }

    @Test
    void appendBatchAndRaw() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            JournalRecordBuilder[] batch = new JournalRecordBuilder[10];
            for (int i = 0; i < batch.length; i++) {
                batch[i] = WriterTestSupport.fixtureRecord(new JournalRecordBuilder(), i);
            }
            assertEquals(0, w.appendBatch(batch, 0, 10));
            byte[] raw = WriterTestSupport.fixtureRecord(new JournalRecordBuilder(), 10).toByteArray();
            assertEquals(10, w.appendRaw(raw, 0, raw.length, WriterTestSupport.CLOCK_US + 10_000_000L));
            assertEquals(11, w.appendBatch(batch, 0, 0), "빈 배치는 다음 offset을 돌려준다");
        }
        readAndCheck(cfg, "batch", 11);
    }

    @Test
    void oversizedAndEmptyRecordsRejectedWithoutOffset() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            JournalRecordBuilder b = new JournalRecordBuilder();
            b.reset().eventTimeUs(1).raw(new byte[cfg.maxRecordBytes()]);
            JournalWriteException e = assertThrows(JournalWriteException.class, () -> w.append(b));
            assertEquals(JournalWriteException.Reason.RECORD_TOO_LARGE, e.reason());
            JournalWriteException empty =
                    assertThrows(JournalWriteException.class, () -> w.append(b.reset()));
            assertEquals(JournalWriteException.Reason.EMPTY_RECORD, empty.reason());
            assertEquals(0, w.nextOffset(), "거절된 레코드는 offset을 받지 않는다");
        }
    }

    @Test
    void recordLargerThanBlockGetsOwnBlockAndIncompressibleStoredRaw() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).maxRecordBytes(SegmentFormat.MIN_BLOCK_BYTES + 4096)
                .build();
        JournalRecordBuilder b = new JournalRecordBuilder();
        byte[] big = new byte[SegmentFormat.MIN_BLOCK_BYTES + 1000];
        int state = 1;
        for (int i = 0; i < big.length; i++) {
            state = state * 1664525 + 1013904223;
            big[i] = (byte) (state >>> 24);
        }
        try (JournalWriter w = JournalWriter.open(cfg)) {
            writeFixture(w, 0, 3);
            w.append(b.reset().eventTimeUs(5).raw(big));
            writeFixture(w, 4, 1);
            w.commit();
        }
        StreamLayout.SegmentRef ref = cfg.layout().listSegments().get(0);
        SegmentScanner.Scan scan = new SegmentScanner(new SegmentScanner.Options(cfg.maxRecordBytes(), true, true))
                .scanFile(ref, true);
        assertFalse(scan.corrupt, scan.corruptReason);
        assertEquals(3, scan.entries.size(), "앞 블록, 큰 레코드 혼자, 뒤 블록");
        assertEquals(1, scan.entries.get(1).recordCount());
        // 큰 레코드는 난수라 압축이 안 듣는다 → 비압축 블록이어야 한다.
        try (FileChannel ch = FileChannel.open(ref.segmentPath(), StandardOpenOption.READ)) {
            ByteBuffer one = ByteBuffer.allocate(1);
            ch.read(one, scan.entries.get(1).filePos() + 4);
            assertEquals(SegmentFormat.COMPRESSION_NONE, one.get(0));
            one.clear();
            ch.read(one, scan.entries.get(0).filePos() + 4);
            assertEquals(SegmentFormat.COMPRESSION_LZ4, one.get(0));
        }
    }

    @Test
    void restartContinuesSameSegment() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            writeFixture(w, 0, 50);
        }
        try (JournalWriter w = JournalWriter.open(cfg)) {
            assertEquals(50, w.nextOffset(), "close한 위치에서 이어 쓴다");
            writeFixture(w, 50, 50);
        }
        assertEquals(1, cfg.layout().listSegments().size(), "재시작마다 세그먼트를 새로 만들지 않는다");
        readAndCheck(cfg, "restart", 100);
    }

    @Test
    void secondWriterIsLockedOutAndClosedWriterRejects() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        JournalWriter w = JournalWriter.open(cfg);
        try {
            JournalWriteException e = assertThrows(JournalWriteException.class, () -> JournalWriter.open(cfg));
            assertEquals(JournalWriteException.Reason.LOCKED, e.reason());
        } finally {
            w.close();
        }
        w.close(); // 두 번째 close는 아무것도 하지 않는다
        JournalWriteException closed =
                assertThrows(JournalWriteException.class, () -> w.append(WriterTestSupport.fixtureRecord(
                        new JournalRecordBuilder(), 0)));
        assertEquals(JournalWriteException.Reason.CLOSED, closed.reason());
        // 닫은 뒤에는 다시 열 수 있다(잠금이 풀렸다).
        JournalWriter.open(cfg).close();
    }

    @Test
    void groupCommitTimerPublishesWithoutExplicitCommit() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).commitInterval(Duration.ofMillis(20)).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            writeFixture(w, 0, 10);
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (w.metrics().headNextOffset() < 10 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            assertEquals(10, w.metrics().headNextOffset(), "group commit 타이머가 head를 공개해야 한다");
        }
    }

    @Test
    void reconcilesConsumerOffsetAheadOfRecoveredEnd() throws Exception {
        WriterTestSupport.CapturingLogger log = new WriterTestSupport.CapturingLogger();
        WriterConfig cfg = WriterTestSupport.smallConfig(base).logger(log).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            writeFixture(w, 0, 5);
        }
        OffsetStore offsets = new OffsetStore(cfg.layout());
        offsets.writeConsumer("store", new ConsumerOffset(99, 0, 0));
        try (JournalWriter w = JournalWriter.open(cfg)) {
            assertEquals(5, w.nextOffset());
        }
        assertEquals(5, offsets.readConsumer("store").orElseThrow().committedNextOffset());
        assertEquals(1, log.count("소비자 offset이 복구된 next_offset보다 앞서 있다"));
    }

    @Test
    void settingsKeysMatchGo() {
        Map<String, String> s = new HashMap<>();
        s.put(WriterConfig.KEY_ROOT, base.resolve("p").toString());
        s.put(WriterConfig.KEY_SPILL_ROOT, base.resolve("s").toString());
        s.put(WriterConfig.KEY_SEGMENT_BYTES, "64MiB");
        s.put(WriterConfig.KEY_BLOCK_BYTES, "128KiB");
        s.put(WriterConfig.KEY_WRITE_ALIGN_BYTES, "4096");
        s.put(WriterConfig.KEY_COMPRESSION, "lz4");
        s.put(WriterConfig.KEY_MAX_RECORD_BYTES, "512KiB");
        s.put(WriterConfig.KEY_COMMIT_INTERVAL, "150ms");
        s.put(WriterConfig.KEY_COMMIT_BYTES, "4MB");
        s.put(WriterConfig.KEY_RETENTION_INTERVAL, "1h30m");
        s.put(WriterConfig.KEY_MIN_RETENTION, "5m");
        s.put(WriterConfig.minRetentionKeyFor("received"), "1.5s");
        s.put(WriterConfig.KEY_SPILL_HIGH_RATIO, "0.8");
        s.put(WriterConfig.KEY_SPILL_LOW_RATIO, "0.6");
        s.put(WriterConfig.KEY_REQUIRED_CONSUMERS, "store, archive ,");
        s.put("data.store.other", "무시된다");
        WriterConfig c = WriterConfig.fromSettings("received", s);
        assertEquals(WriterConfig.Mode.PERFORMANCE, c.mode());
        assertEquals(64L << 20, c.segmentBytes());
        assertEquals(128 << 10, c.blockBytes());
        assertEquals(4096, c.writeAlignBytes());
        assertEquals(SegmentFormat.COMPRESSION_LZ4, c.compression());
        assertEquals(512 << 10, c.maxRecordBytes());
        assertEquals(Duration.ofMillis(150), c.commitInterval());
        assertEquals(4_000_000L, c.commitBytes());
        assertEquals(Duration.ofMinutes(90), c.retentionInterval());
        assertEquals(Duration.ofMillis(1500), c.minRetention(), "스트림별 키가 전역보다 우선");
        assertEquals(0.8, c.spillHighRatio());
        assertEquals(List.of("store", "archive"), c.requiredConsumers());

        Map<String, String> typo = Map.of(WriterConfig.KEY_ROOT, "x", "data.journal.segmnet_bytes", "1");
        assertThrows(IllegalArgumentException.class, () -> WriterConfig.fromSettings("received", typo));
    }

    @Test
    void defaultsAndInvalidConfigs() {
        WriterConfig d = WriterConfig.builder(base, "event").mode(WriterConfig.Mode.DURABLE).build();
        assertEquals(Duration.ofHours(1), d.minRetention());
        assertEquals(List.of("store"), d.requiredConsumers());
        assertEquals(Duration.ofMillis(200), d.commitInterval());
        assertEquals(SegmentFormat.DEFAULT_SEGMENT_BYTES, d.segmentBytes());

        assertThrows(IllegalArgumentException.class, () -> WriterConfig.builder(base, "received").build(),
                "performance 모드는 spill_root가 필요하다");
        assertThrows(IllegalArgumentException.class, () -> WriterConfig.builder(base, "received")
                .spillRoot(base).build(), "root와 spill_root가 같으면 안 된다");
        assertThrows(IllegalArgumentException.class, () -> WriterConfig.builder(base, "received")
                .mode(WriterConfig.Mode.DURABLE).compression(SegmentFormat.COMPRESSION_ZSTD).build());
        assertThrows(IllegalArgumentException.class, () -> WriterConfig.builder(base, "received")
                .mode(WriterConfig.Mode.DURABLE).writeAlignBytes(12).build());
        assertThrows(IllegalArgumentException.class, () -> WriterConfig.builder(base, "received")
                .mode(WriterConfig.Mode.DURABLE).blockBytes(1024).build());
        assertThrows(IllegalArgumentException.class, () -> WriterConfig.builder(base, "received")
                .mode(WriterConfig.Mode.DURABLE).segmentBytes(1024).build());
        assertThrows(IllegalArgumentException.class, () -> WriterConfig.builder(base, "Bad/Name")
                .mode(WriterConfig.Mode.DURABLE).build());
        assertThrows(IllegalArgumentException.class, () -> WriterConfig.builder(base, "received")
                .mode(WriterConfig.Mode.DURABLE).spillLowRatio(0.9).build());
    }

    @Test
    void goDurationGrammar() {
        assertEquals(Duration.ZERO, SettingValues.parseGoDuration("0"));
        assertEquals(Duration.ofMillis(200), SettingValues.parseGoDuration("200ms"));
        assertEquals(Duration.ofMinutes(90), SettingValues.parseGoDuration("1h30m"));
        assertEquals(Duration.ofNanos(1500), SettingValues.parseGoDuration("1.5us"));
        assertEquals(Duration.ofNanos(1500), SettingValues.parseGoDuration("1.5µs"));
        assertEquals(Duration.ofMillis(-500), SettingValues.parseGoDuration("-.5s"));
        for (String bad : new String[] {"", "10", "1x", "ms", "1h 2m", "."}) {
            assertThrows(IllegalArgumentException.class, () -> SettingValues.parseGoDuration(bad), bad);
        }
    }

    @Test
    void lockFileLivesInPrimaryStreamDir() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        JournalWriter.open(cfg).close();
        Path streamDir = cfg.root().resolve(cfg.stream());
        assertTrue(Files.isRegularFile(streamDir.resolve("writer.lock")));
        // spill 위치에는 두지 않는다(head·consumers처럼 primary에만, segment-format.md §2.1).
        assertFalse(Files.exists(cfg.root().resolve("segments").resolve("writer.lock")));
    }
}
