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

    /**
     * 블록 하나가 깨지면 그 블록만 건너뛰고 뒤의 온전한 블록을 계속 읽는다(§6 5번 reader 규칙). 닫힌 세그먼트와 쓰는 중인
     * 세그먼트, payload 손상(블록 헤더로 끝을 안다)과 헤더 손상({@code .idx}로 다음 블록을 찾는다)을 다 본다. Go
     * {@code TestReaderSkipsOnlyCorruptBlock}과 같다.
     */
    @Test
    void skipsOnlyTheCorruptBlock() throws Exception {
        for (boolean sealed : new boolean[] {true, false}) {
            for (boolean header : new boolean[] {false, true}) {
                Path dir = base.resolve("s" + sealed + "-h" + header);
                WriterConfig cfg = WriterTestSupport.smallConfig(dir).build();
                try (JournalWriter w = JournalWriter.open(cfg)) {
                    write(w, 0, 4);
                    write(w, 4, 4);
                    write(w, 8, 4);
                    if (sealed) {
                        w.rotate();
                    }
                    write(w, 12, 5);
                }
                StreamLayout.SegmentRef first = cfg.layout().listSegments().get(0);
                List<IndexEntry> entries = SegmentIndex.readOrNull(first).entries();
                long pos = entries.get(1).filePos() + (header ? 12 : SegmentFormat.BLOCK_HEADER_LEN + 3);
                flip(first.segmentPath(), pos);

                try (JournalReader r = new JournalReader(WriterTestSupport.readerConfig(cfg, STORE))) {
                    readExpect(r, 0, 1, 2, 3, 8, 9, 10, 11, 12, 13, 14, 15, 16);
                    assertFalse(r.next());
                    assertEquals(4, r.skippedRecords(), "sealed=" + sealed + " header=" + header);
                    assertEquals(17, r.nextReadOffset());
                }
            }
        }
    }

    /**
     * 쓰는 중인 세그먼트의 마지막 블록 헤더가 깨져 건너뛸 자리를 아직 모르면 기다렸다가, writer가 다음 블록을 commit하면
     * ({@code .idx}에 뒤 항목이 생긴다) 그리로 건너뛴다. 세그먼트가 넘어갈 때까지 멈추지 않는다.
     */
    @Test
    void waitsAtCorruptLastBlockUntilNextCommit() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(base).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            write(w, 0, 4);
            write(w, 4, 4);
            StreamLayout.SegmentRef first = cfg.layout().listSegments().get(0);
            List<IndexEntry> entries = SegmentIndex.readOrNull(first).entries();
            flip(first.segmentPath(), entries.get(1).filePos() + 12);
            try (JournalReader r = new JournalReader(WriterTestSupport.readerConfig(cfg, STORE))) {
                readExpect(r, 0, 1, 2, 3);
                assertFalse(r.next(), "건너뛸 자리가 없는데 읽었다");
                assertFalse(r.next());
                write(w, 8, 3);
                readExpect(r, 8, 9, 10);
                assertEquals(4, r.skippedRecords());
            }
        }
    }

    private static void flip(Path file, long pos) throws IOException {
        byte[] one = readAt(file, pos, 1);
        one[0] ^= (byte) 0xFF;
        rewrite(file, pos, one);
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
