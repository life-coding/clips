package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * C9 reader 동작: 읽기 한도 {@code written}(segment-format.md §8.2, streams.md §2.1), 범위 초과 건너뛰기와 잃은 구간
 * 알림(streams.md §3.5), performance 모드 소비자 위치 사본(§9.1), 지속 위치를 잃은 스트림의 미정 시작 위치(§9.2).
 *
 * <p>{@code written}은 Java writer가 아직 공개하지 않으므로, writer로 블록을 쓴 뒤 {@code head}를 옛 값으로 되돌리고
 * 나중 {@code head} 값을 {@code written}으로 써서 "쓰였지만 아직 지속되지 않은" 상태를 재현한다.
 */
class ReaderLimitAndGapTest {

    private static final String REALTIME = JournalNames.CONSUMER_REALTIME;
    private static final String STORE = JournalNames.CONSUMER_STORE;

    /** 256KiB 세그먼트(smallConfig) 여러 개를 채우는 레코드 수. LZ4가 잘 줄이므로 넉넉히 쓴다. */
    private static final int MANY = 10_000;

    @TempDir Path base;

    private static void write(JournalWriter w, int from, int count) throws IOException {
        JournalRecordBuilder b = new JournalRecordBuilder();
        for (int i = 0; i < count; i++) {
            w.append(WriterTestSupport.fixtureRecord(b, from + i));
        }
        w.commit();
    }

    private static ReaderConfig reader(WriterConfig cfg, String consumer) {
        return WriterTestSupport.readerConfig(cfg, consumer);
    }

    private static void overwrite(Path file, long pos, byte[] bytes) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
            DurableFiles.writeFully(ch, ByteBuffer.wrap(bytes), pos);
        }
    }

    private static byte[] readAt(Path file, long pos, int len) throws IOException {
        try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
            ByteBuffer buf = ByteBuffer.allocate(len);
            while (buf.hasRemaining()) {
                if (ch.read(buf, pos + buf.position()) < 0) {
                    throw new IOException("짧다");
                }
            }
            return buf.array();
        }
    }

    /** {@code from}부터 {@code count}건을 빈틈없이 읽는다. */
    private static void readContiguous(JournalReader r, int from, int count) throws IOException {
        for (int i = from; i < from + count; i++) {
            assertTrue(r.next(), "offset " + i + "을 읽어야 한다");
            assertEquals(i, r.offset(), "구멍이 생겼다");
            WriterTestSupport.assertFixtureRecord(i, r.record());
        }
    }

    /**
     * {@code durable}건을 commit해 둔 head를 기억하고, {@code durable + extra}건까지 쓴 뒤 head는 기억한 값으로 되돌리고
     * 마지막 head를 written으로 쓴다. 기억한 head를 돌려준다.
     */
    private Head writeWithWrittenAhead(WriterConfig cfg, int durable, int extra) throws IOException {
        Path headPath = cfg.layout().headPath();
        byte[] oldHead;
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, durable);
            oldHead = Files.readAllBytes(headPath);
            write(w, durable, extra);
        }
        Head last = Head.read(Files.readAllBytes(headPath));
        assertEquals(durable + extra, last.nextOffset());
        Files.write(cfg.layout().writtenPath(), last.toWrittenBytes());
        Files.write(headPath, oldHead);
        return Head.read(oldHead);
    }

    // --- 이름 검사·기본값 ----------------------------------------------------------

    @Test
    void defaultsFollowConsumerTable() {
        Path p = base.resolve("primary");
        ReaderConfig rt = ReaderConfig.of(p, null, JournalNames.STREAM_RECEIVED, REALTIME);
        assertEquals(ReaderConfig.ReadLimit.WRITTEN, rt.readLimit());
        assertEquals(ReaderConfig.OutOfRange.SKIP, rt.onOutOfRange());
        ReaderConfig fw = ReaderConfig.of(p, null, JournalNames.STREAM_RECEIVED, "forward-siem-a");
        assertEquals(ReaderConfig.ReadLimit.HEAD, fw.readLimit());
        assertEquals(ReaderConfig.OutOfRange.SKIP, fw.onOutOfRange());
        for (String c : List.of(STORE, JournalNames.CONSUMER_ARCHIVE, "forwarder", "rt")) {
            ReaderConfig cfg = ReaderConfig.of(p, null, JournalNames.STREAM_RECEIVED, c);
            assertEquals(ReaderConfig.ReadLimit.HEAD, cfg.readLimit(), c);
            assertEquals(ReaderConfig.OutOfRange.ERROR, cfg.onOutOfRange(), c);
        }
        // 기존 7인자 생성자도 같은 기본값을 받는다.
        ReaderConfig legacy = new ReaderConfig(p, null, JournalNames.STREAM_RECEIVED, REALTIME,
                ReaderConfig.StartPosition.EARLIEST, ReaderConfig.DEFAULT_POLL_INTERVAL, 1 << 20);
        assertEquals(ReaderConfig.ReadLimit.WRITTEN, legacy.readLimit());
        assertEquals(ReaderConfig.OutOfRange.SKIP, legacy.onOutOfRange());
        // 명시적으로 물릴 수는 있다.
        assertEquals(ReaderConfig.ReadLimit.HEAD, rt.withReadLimit(ReaderConfig.ReadLimit.HEAD).readLimit());
        assertEquals(ReaderConfig.OutOfRange.ERROR, rt.withOnOutOfRange(ReaderConfig.OutOfRange.ERROR).onOutOfRange());
    }

    @Test
    void writtenAndSkipAreRefusedForOtherConsumers() {
        Path p = base.resolve("primary");
        for (String c : List.of(STORE, JournalNames.CONSUMER_ARCHIVE, "forward-siem-a", "realtime2")) {
            ReaderConfig cfg = ReaderConfig.of(p, null, JournalNames.STREAM_RECEIVED, c);
            assertThrows(IllegalArgumentException.class, () -> cfg.withReadLimit(ReaderConfig.ReadLimit.WRITTEN), c);
        }
        for (String c : List.of(STORE, JournalNames.CONSUMER_ARCHIVE, "forwarder", "realtime2")) {
            ReaderConfig cfg = ReaderConfig.of(p, null, JournalNames.STREAM_RECEIVED, c);
            assertThrows(IllegalArgumentException.class, () -> cfg.withOnOutOfRange(ReaderConfig.OutOfRange.SKIP), c);
        }
        assertThrows(IllegalArgumentException.class, () -> new ReaderConfig(p, null, JournalNames.STREAM_RECEIVED,
                STORE, ReaderConfig.StartPosition.EARLIEST, ReaderConfig.DEFAULT_POLL_INTERVAL, 1 << 20,
                ReaderConfig.ReadLimit.WRITTEN, ReaderConfig.OutOfRange.ERROR));
    }

    // --- read_limit = written ---------------------------------------------------

    @Test
    void realtimeReadsUpToWrittenWhileStoreStopsAtHead() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        writeWithWrittenAhead(cfg, 100, 150);

        try (JournalReader r = new JournalReader(reader(cfg, REALTIME))) {
            readContiguous(r, 0, 250);
            assertFalse(r.next(), "written보다 더 읽혔다");
            assertEquals(100, r.headNextOffset(), "head의 의미는 그대로다");
            assertEquals(250, r.readLimitNextOffset());
            assertEquals(0, r.skippedRecords());
        }
        try (JournalReader r = new JournalReader(reader(cfg, STORE))) {
            readContiguous(r, 0, 100);
            assertFalse(r.next(), "store가 head를 넘어 읽었다");
            assertEquals(100, r.readLimitNextOffset());
        }
    }

    @Test
    void writtenInLaterSegmentIsFollowedBlockByBlock() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        Head durable = writeWithWrittenAhead(cfg, 100, MANY - 100);
        List<StreamLayout.SegmentRef> segs = cfg.layout().listSegments();
        assertTrue(segs.size() >= 3, "written이 뒤 세그먼트를 가리켜야 한다: " + segs.size());
        assertEquals(segs.get(0).baseOffset(), durable.segmentBaseOffset());

        // head가 있는 세그먼트의 꼬리가 아직 지속되지 않은 것처럼 지운다. reader는 꼬리 없이 블록을 끝까지 따라가야 한다.
        StreamLayout.SegmentRef first = segs.get(0);
        SegmentHeader header = SegmentHeader.read(
                SegmentFormat.littleEndian(ByteBuffer.wrap(readAt(first.segmentPath(), 0, 64))), 0);
        long footer = SegmentIndex.readOrNull(first).dataEnd(header.writeAlignBytes());
        overwrite(first.segmentPath(), footer, new byte[SegmentFormat.SEGMENT_FOOTER_LEN]);

        try (JournalReader r = new JournalReader(reader(cfg, REALTIME))) {
            readContiguous(r, 0, MANY);
            assertFalse(r.next());
            assertEquals(0, r.skippedRecords());
        }
    }

    @Test
    void missingOrBrokenWrittenFallsBackToHead() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        writeWithWrittenAhead(cfg, 100, 150);
        Path written = cfg.layout().writtenPath();
        byte[] good = Files.readAllBytes(written);

        // 처음부터 깨졌으면 head로 물러선다.
        byte[] torn = good.clone();
        torn[20] ^= 0x40; // next_offset 일부가 바뀐 찢어진 읽기 — crc가 맞지 않는다
        Files.write(written, torn);
        try (JournalReader r = new JournalReader(reader(cfg, REALTIME))) {
            readContiguous(r, 0, 100);
            assertFalse(r.next());
            assertEquals(100, r.readLimitNextOffset());

            // 온전해지면 거기까지 읽는다.
            Files.write(written, good);
            readContiguous(r, 100, 150);
            assertEquals(250, r.readLimitNextOffset());

            // 다시 찢어지면 직전 값을 유지한다(§8.2 찢어진 읽기).
            Files.write(written, torn);
            assertEquals(250, r.readLimitNextOffset());
            byte[] badMagic = good.clone();
            badMagic[0] = 'X';
            Files.write(written, badMagic);
            assertEquals(250, r.readLimitNextOffset());

            // 없어지면 head로 물러선다.
            Files.delete(written);
            assertEquals(100, r.readLimitNextOffset());
        }
        try (JournalReader r = new JournalReader(reader(cfg, REALTIME))) {
            readContiguous(r, 0, 100);
            assertFalse(r.next(), "written이 없는데 head를 넘어 읽었다");
        }
    }

    @Test
    void brokenBlockInWrittenRegionIsNotYetVisibleUntilFixed() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        Head durable = writeWithWrittenAhead(cfg, 100, 150);
        Path seg = cfg.layout().findSegment(durable.segmentBaseOffset()).segmentPath();
        long payloadByte = durable.dataEnd() + SegmentFormat.BLOCK_HEADER_LEN + 10;
        byte[] original = readAt(seg, payloadByte, 1);
        overwrite(seg, payloadByte, new byte[] {(byte) (original[0] ^ 0xff)});

        try (JournalReader r = new JournalReader(reader(cfg, REALTIME))) {
            readContiguous(r, 0, 100);
            for (int i = 0; i < 3; i++) {
                assertFalse(r.next(), "깨진 written 구간 블록을 넘겼다");
                assertEquals(100, r.nextReadOffset(), "아직 안 보이는 구간에서 위치를 옮겼다");
            }
            assertEquals(0, r.skippedRecords(), "아직 안 보임을 손상으로 셌다");

            // 블록 magic이 깨진 경우도 같다.
            byte[] magic = readAt(seg, durable.dataEnd(), 4);
            overwrite(seg, durable.dataEnd(), new byte[] {'X', 'X', 'X', 'X'});
            assertFalse(r.next());
            assertEquals(100, r.nextReadOffset());

            // writer가 마저 쓴 것처럼 고쳐지면 그 자리부터 읽는다.
            overwrite(seg, durable.dataEnd(), magic);
            overwrite(seg, payloadByte, original);
            readContiguous(r, 100, 150);
            assertFalse(r.next());
            assertEquals(0, r.skippedRecords());
        }
    }

    // --- on_out_of_range = skip ---------------------------------------------------

    /** 앞 세그먼트 {@code n}개를 지운다(강제 삭제 흉내). 지운 뒤 가장 오래된 base_offset을 돌려준다. */
    private static long deleteOldest(WriterConfig cfg, int n) throws IOException {
        List<StreamLayout.SegmentRef> segs = cfg.layout().listSegments();
        assertTrue(segs.size() > n + 1, "세그먼트가 모자라다: " + segs.size());
        for (int i = 0; i < n; i++) {
            Files.delete(segs.get(i).segmentPath());
            Files.deleteIfExists(segs.get(i).indexPath());
        }
        return segs.get(n).baseOffset();
    }

    @Test
    void skipReportsGapOnFirstNextAfterOpen() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, MANY);
        }
        long lastEventUs = WriterTestSupport.CLOCK_US + 4 * 1_000_000L;
        OffsetStore offsets = new OffsetStore(cfg.layout());
        offsets.writeConsumer(REALTIME, new ConsumerOffset(5, 123, lastEventUs));
        long earliest = deleteOldest(cfg, 2);

        long before = System.currentTimeMillis() * 1000L;
        try (JournalReader r = new JournalReader(reader(cfg, REALTIME))) { // 열 때 던지지 않는다
            JournalGapException e = assertThrows(JournalGapException.class, r::next);
            JournalGap gap = e.gap();
            assertEquals(JournalNames.STREAM_RECEIVED, gap.stream());
            assertEquals(REALTIME, gap.consumer());
            assertEquals(Generation.read(cfg.layout()), gap.generation());
            assertTrue(gap.generation().isPresent());
            assertEquals(5, gap.fromOffset());
            assertEquals(earliest, gap.toOffset());
            assertEquals(earliest - 5, gap.recordCount());
            assertEquals(lastEventUs, gap.fromTimeUs());
            assertEquals(WriterTestSupport.CLOCK_US + earliest * 1_000_000L, gap.toTimeUs(), "첫 블록 min_event_time_us");
            assertTrue(gap.detectedTimeUs() >= before, "알아챈 시각");
            // 기존 예외 필드도 채운다 — seek(e.earliestOffset())하던 소비자가 그대로 동작한다.
            assertEquals(5, e.requestedOffset());
            assertEquals(earliest, e.earliestOffset());

            // 위치는 이미 옮겨졌고, 스스로 커밋하지 않았다.
            assertEquals(earliest, r.nextReadOffset());
            assertEquals(5, offsets.readConsumer(REALTIME).orElseThrow().committedNextOffset());

            // 같은 구간을 다시 알리지 않고 이어 읽는다.
            readContiguous(r, (int) earliest, MANY - (int) earliest);
            assertFalse(r.next());
        }
    }

    @Test
    void skipWithLegacySeekAfterGapStillWorks() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, MANY);
        }
        new OffsetStore(cfg.layout()).writeConsumer(REALTIME, new ConsumerOffset(0, 0, 0));
        long earliest = deleteOldest(cfg, 1);
        try (JournalReader r = new JournalReader(reader(cfg, REALTIME))) {
            try {
                r.next();
                fail("잃은 구간을 알리지 않았다");
            } catch (OffsetOutOfRangeException e) { // RealtimeConsumer가 받는 모양
                assertTrue(e instanceof JournalGapException);
                r.seek(e.earliestOffset());
            }
            assertTrue(r.next());
            assertEquals(earliest, r.offset());
        }
    }

    @Test
    void skipReportsGapWhenSegmentsVanishWhileReading() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, MANY);
        }
        List<StreamLayout.SegmentRef> segs = cfg.layout().listSegments();
        long secondBase = segs.get(1).baseOffset();
        try (JournalReader r = new JournalReader(reader(cfg, REALTIME))) {
            assertEquals(0, r.nextReadOffset(), "EARLIEST에서 시작한다");
            readContiguous(r, 0, 1); // 첫 세그먼트를 연 상태
            long earliest = deleteOldest(cfg, 2);

            // 들고 있는 첫 세그먼트는 끝까지 읽고, 다음으로 넘어갈 때 잃은 구간을 알린다.
            readContiguous(r, 1, (int) secondBase - 1);
            JournalGapException e = assertThrows(JournalGapException.class, r::next);
            assertEquals(secondBase, e.gap().fromOffset());
            assertEquals(earliest, e.gap().toOffset());
            assertEquals(0, e.gap().fromTimeUs(), "offset 파일이 없으면 모른다(0)");
            readContiguous(r, (int) earliest, MANY - (int) earliest);
            assertFalse(r.next());
        }
    }

    @Test
    void errorModeStillRefusesToSkip() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, MANY);
        }
        OffsetStore offsets = new OffsetStore(cfg.layout());
        offsets.writeConsumer(STORE, new ConsumerOffset(5, 0, 0));
        long earliest = deleteOldest(cfg, 1);

        // 열 때: 지금처럼 생성자가 던진다(잃은 구간 알림이 아니다).
        OffsetOutOfRangeException atOpen =
                assertThrows(OffsetOutOfRangeException.class, () -> new JournalReader(reader(cfg, STORE)));
        assertFalse(atOpen instanceof JournalGapException);
        assertEquals(earliest, atOpen.earliestOffset());

        // realtime도 ERROR를 고르면 같다.
        offsets.writeConsumer(REALTIME, new ConsumerOffset(5, 0, 0));
        ReaderConfig rtError = reader(cfg, REALTIME).withOnOutOfRange(ReaderConfig.OutOfRange.ERROR);
        assertThrows(OffsetOutOfRangeException.class, () -> new JournalReader(rtError));
        assertEquals(5, offsets.readConsumer(STORE).orElseThrow().committedNextOffset());
    }

    @Test
    void errorModeReportsVanishedSegmentsWhileReadingWithoutMoving() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, MANY);
        }
        long secondBase = cfg.layout().listSegments().get(1).baseOffset();
        try (JournalReader r = new JournalReader(reader(cfg, STORE))) {
            readContiguous(r, 0, 1);
            long earliest = deleteOldest(cfg, 2);
            readContiguous(r, 1, (int) secondBase - 1);
            OffsetOutOfRangeException e = assertThrows(OffsetOutOfRangeException.class, r::next);
            assertFalse(e instanceof JournalGapException, "store가 조용히 건너뛰면 안 된다");
            assertEquals(secondBase, e.requestedOffset());
            assertEquals(earliest, e.earliestOffset());
            assertEquals(secondBase, r.nextReadOffset(), "ERROR는 위치를 옮기지 않는다");
            assertThrows(OffsetOutOfRangeException.class, r::next);
        }
    }

    // --- 소비자 위치 사본 (§9.1) ----------------------------------------------------

    private WriterConfig perfConfig() {
        return WriterTestSupport.smallConfig(base)
                .mode(WriterConfig.Mode.PERFORMANCE)
                .spillRoot(base.resolve("spill"))
                .build();
    }

    @Test
    void performanceCommitWritesSpillCopy() throws Exception {
        WriterConfig cfg = perfConfig();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 100);
        }
        Path primary = cfg.layout().offsetPath(STORE);
        Path copy = cfg.layout().spillOffsetPath(STORE);
        assertNotNull(copy);
        try (JournalReader r = new JournalReader(reader(cfg, STORE))) {
            readContiguous(r, 0, 10);
            r.commit();
            assertArrayEquals(Files.readAllBytes(primary), Files.readAllBytes(copy));
            assertEquals(10, ConsumerOffset.read(Files.readAllBytes(copy)).committedNextOffset());
            r.commit(7, 42);
            assertArrayEquals(Files.readAllBytes(primary), Files.readAllBytes(copy));
            assertEquals(7, ConsumerOffset.read(Files.readAllBytes(copy)).committedNextOffset());
        }
        assertFalse(Files.exists(copy.resolveSibling(STORE + ".offset.tmp")), "임시 파일이 남았다");
    }

    /**
     * writer가 열 때 소비자 위치를 복구된 {@code next_offset}으로 되돌리면 spill 사본도 같이 되돌린다(§9.1 "사본 ≤ 원본",
     * Go {@code TestRewindAlsoRewindsConsumerCopy}와 같다). 사본을 그대로 두면 tmpfs를 한 번 더 잃었을 때 앞선 사본이
     * 되살아나 되돌린 뒤 새로 쓰인 구간을 건너뛴다.
     */
    @Test
    void rewindOnOpenAlsoRewindsSpillCopy() throws Exception {
        WriterConfig cfg = perfConfig();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 10);
        }
        OffsetStore offsets = new OffsetStore(cfg.layout());
        ConsumerOffset ahead = new ConsumerOffset(50, 1, 7);
        offsets.writeConsumer(STORE, ahead);
        offsets.writeConsumerCopy(STORE, ahead);
        offsets.writeConsumerCopy("forward-a", ahead); // 원본 없이 사본만 앞선 소비자

        try (JournalWriter w = JournalWriter.open(cfg)) {
            assertEquals(10, w.nextOffset());
        }
        assertEquals(10, offsets.readConsumer(STORE).orElseThrow().committedNextOffset());
        for (String consumer : List.of(STORE, "forward-a")) {
            ConsumerOffset copy = ConsumerOffset.read(Files.readAllBytes(cfg.layout().spillOffsetPath(consumer)));
            assertEquals(10, copy.committedNextOffset(), consumer + " 사본을 되돌리지 않았다");
            assertEquals(7, copy.lastEventTimeUs());
        }
    }

    @Test
    void realtimeWithWrittenLimitDoesNotWriteSpillCopy() throws Exception {
        WriterConfig cfg = perfConfig();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 100);
        }
        try (JournalReader r = new JournalReader(reader(cfg, REALTIME))) {
            readContiguous(r, 0, 10);
            r.commit();
        }
        assertTrue(Files.exists(cfg.layout().offsetPath(REALTIME)));
        assertFalse(Files.exists(cfg.layout().spillOffsetPath(REALTIME)), "written 소비자가 사본을 썼다");

        // head까지만 읽는 realtime은 다른 소비자처럼 사본을 쓴다(§9.1 "쓰지 않는 소비자"는 read_limit로 정한다).
        try (JournalReader r = new JournalReader(reader(cfg, REALTIME).withReadLimit(ReaderConfig.ReadLimit.HEAD))) {
            readContiguous(r, 10, 1);
            r.commit();
        }
        assertTrue(Files.exists(cfg.layout().spillOffsetPath(REALTIME)));
    }

    @Test
    void durableCommitHasNoCopy() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 10);
        }
        try (JournalReader r = new JournalReader(reader(cfg, STORE))) {
            readContiguous(r, 0, 10);
            r.commit();
        }
        assertEquals(null, cfg.layout().spillOffsetPath(STORE));
        assertTrue(Files.exists(cfg.layout().offsetPath(STORE)));
    }

    @Test
    void spillCopyFailureFailsCommitAfterPrimary() throws Exception {
        WriterConfig cfg = perfConfig();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 100);
        }
        // consumers/ 자리에 파일을 두어 사본 디렉터리를 만들 수 없게 한다.
        Path consumersDir = cfg.layout().spillOffsetPath(STORE).getParent();
        Files.createDirectories(consumersDir.getParent());
        Files.write(consumersDir, new byte[] {1});
        try (JournalReader r = new JournalReader(reader(cfg, STORE))) {
            readContiguous(r, 0, 10);
            IOException e = assertThrows(IOException.class, r::commit);
            assertTrue(e.getMessage().contains(STORE), e.getMessage());
            // 원본은 먼저 바뀌었다(§9.1 순서).
            assertEquals(10, new OffsetStore(cfg.layout()).readConsumer(STORE).orElseThrow().committedNextOffset());
        }
    }

    // --- 지속 위치를 잃은 스트림 (§9.2) --------------------------------------------------

    @Test
    void startIsPendingUntilWriterRestoresHead() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 100);
        }
        OffsetStore offsets = new OffsetStore(cfg.layout());
        offsets.writeConsumer(STORE, new ConsumerOffset(40, 0, 0));
        Files.delete(cfg.layout().headPath()); // tmpfs가 비어 head를 잃었다. generation은 남아 있다

        try (JournalReader r = new JournalReader(reader(cfg, STORE))) {
            assertTrue(r.isStartPending());
            assertFalse(r.next(), "writer가 복구하기 전에 레코드를 넘겼다");
            assertTrue(r.generation().isEmpty(), "미정 상태에서 세대를 넘기면 옛 세대로 저장한다");
            r.commit();
            r.commit(0, 0);
            assertEquals(40, offsets.readConsumer(STORE).orElseThrow().committedNextOffset(), "미정 상태에서 커밋했다");
            assertThrows(IllegalStateException.class, () -> r.seek(0));
            assertThrows(IllegalStateException.class, r::seekToEarliest);

            // writer가 다시 열면(복구 → head) 그때 offset 파일 위치에서 시작한다.
            try (JournalWriter w = JournalWriter.open(cfg)) {
                assertEquals(100, w.nextOffset());
                assertTrue(Files.exists(cfg.layout().headPath()));
                readContiguous(r, 40, 60);
                assertFalse(r.isStartPending());
                assertTrue(r.generation().isPresent());
                assertFalse(r.next());
            }
        }
    }

    @Test
    void newStreamWithoutGenerationOrHeadStillStartsImmediately() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalReader r = new JournalReader(reader(cfg, STORE))) {
            assertFalse(r.isStartPending());
            assertFalse(r.next());
            assertEquals(0, r.nextReadOffset());
        }
    }
}
