package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * reader가 한도와 손상을 만났을 때 Go reader({@code reader_robust_test.go})와 같은 규칙으로 움직이는지 본다.
 *
 * <ul>
 *   <li>sealed 세그먼트를 {@code head}보다 먼저 보아도 한도에서 레코드를 소비하지 않고 멈춘다
 *   <li>닫힌 세그먼트의 손상 블록 뒤를 버리고 다음 세그먼트로 넘어가며, 버린 수를 {@link JournalReader#skippedRecords()}로 센다
 *   <li>버린 구간만큼 {@link JournalReader#nextReadOffset()}이 앞으로 간다(커밋이 같은 손상을 다시 읽게 하지 않는다)
 * </ul>
 */
class ReaderRobustnessTest {

    private static final String STORE = JournalNames.CONSUMER_STORE;

    @TempDir Path base;

    private static void write(JournalWriter w, int from, int count) throws IOException {
        JournalRecordBuilder b = new JournalRecordBuilder();
        for (int i = 0; i < count; i++) {
            w.append(WriterTestSupport.fixtureRecord(b, from + i));
        }
        w.commit();
    }

    private static void readExpect(JournalReader r, long... offsets) throws IOException {
        for (long want : offsets) {
            assertTrue(r.next(), "offset " + want + "을 읽어야 한다");
            assertEquals(want, r.offset());
        }
    }

    private static void rewrite(Path file, long pos, byte[] bytes) throws IOException {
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

    @Test
    void stopsAtLimitWithoutConsumingWhenSealedSegmentIsSeenBeforeHead() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        Path headPath = cfg.layout().headPath();
        byte[] lagging;
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 5);
            lagging = Files.readAllBytes(headPath);
            write(w, 5, 5);
            w.rotate();
            write(w, 10, 5);
        }
        byte[] current = Files.readAllBytes(headPath);
        Files.write(headPath, lagging); // seal은 끝났는데 head는 옛 값인 틈

        try (JournalReader r = new JournalReader(WriterTestSupport.readerConfig(cfg, STORE))) {
            readExpect(r, 0, 1, 2, 3, 4);
            assertFalse(r.next(), "head 한도를 넘어 읽었다");
            Files.write(headPath, current);
            readExpect(r, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14);
            assertEquals(0, r.skippedRecords());
        }
    }

    @Test
    void corruptBlockInSealedSegmentSkipsToNextSegmentAndCounts() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 4);
            write(w, 4, 4);
            write(w, 8, 4);
            w.rotate();
            write(w, 12, 5);
        }
        StreamLayout.SegmentRef first = cfg.layout().listSegments().get(0);
        List<IndexEntry> entries = SegmentIndex.readOrNull(first).entries();
        assertEquals(3, entries.size(), "블록 3개");
        long pos = entries.get(1).filePos() + SegmentFormat.BLOCK_HEADER_LEN + 3;
        byte[] one = readAt(first.segmentPath(), pos, 1);
        one[0] ^= (byte) 0xFF;
        rewrite(first.segmentPath(), pos, one);

        try (JournalReader r = new JournalReader(WriterTestSupport.readerConfig(cfg, STORE))) {
            readExpect(r, 0, 1, 2, 3, 12, 13, 14, 15, 16);
            assertFalse(r.next());
            assertEquals(8, r.skippedRecords(), "끊어 버린 레코드 수");
            assertEquals(17, r.nextReadOffset());
        }
    }

    @Test
    void brokenFramingInLastBlockOfSealedSegmentMovesOn() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base)
                .compression(SegmentFormat.COMPRESSION_NONE)
                .build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 4);
            write(w, 4, 4);
            w.rotate(); // 다음 세그먼트에는 아직 쓰지 않았다
        }
        StreamLayout.SegmentRef first = cfg.layout().listSegments().get(0);
        List<IndexEntry> entries = SegmentIndex.readOrNull(first).entries();
        breakSecondFrameLen(first.segmentPath(), entries.get(entries.size() - 1));

        try (JournalReader r = new JournalReader(WriterTestSupport.readerConfig(cfg, STORE))) {
            readExpect(r, 0, 1, 2, 3, 4);
            assertFalse(r.next());
            assertEquals(3, r.skippedRecords());
            // 버린 3건도 지나간 것으로 잡혀야 한다(Go와 같다). 그래야 커밋이 손상 블록을 다시 읽게 하지 않는다.
            assertEquals(8, r.nextReadOffset());
        }
    }

    /** 비압축 블록의 두 번째 프레임 {@code record_len}을 0으로 만들고 payload·헤더 CRC를 다시 맞춘다. */
    private void breakSecondFrameLen(Path seg, IndexEntry entry) throws IOException {
        long pos = entry.filePos();
        ByteBuffer hdr = SegmentFormat.littleEndian(ByteBuffer.wrap(readAt(seg, pos, SegmentFormat.BLOCK_HEADER_LEN)));
        assertEquals(SegmentFormat.COMPRESSION_NONE, hdr.get(4));
        int compressedLen = hdr.getInt(8);
        byte[] payload = readAt(seg, pos + SegmentFormat.BLOCK_HEADER_LEN, compressedLen);
        ByteBuffer p = SegmentFormat.littleEndian(ByteBuffer.wrap(payload));
        int firstLen = p.getInt(0);
        p.putInt(SegmentFormat.RECORD_FRAME_LEN + firstLen, 0);
        hdr.putInt(48, SegmentFormat.crc32c(payload, 0, payload.length));
        byte[] h = hdr.array();
        hdr.putInt(52, SegmentFormat.crc32c(h, 0, 52));
        rewrite(seg, pos + SegmentFormat.BLOCK_HEADER_LEN, payload);
        rewrite(seg, pos, h);
    }
}
