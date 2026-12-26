package dev.clipsplatform.data.journal;

import java.io.IOException;
import java.lang.System.Logger.Level;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.CRC32C;

/**
 * 스트림 하나의 <b>유일한 writer</b> (Java). Go {@code journal.StreamWriter}와 같은 바이트를 쓰고 같은 규칙으로
 * 동작한다 ({@code journal/go/writer.go}, {@code retention.go}). 작업 문서: C4.
 *
 * <h2>쓰는 법</h2>
 *
 * <pre>{@code
 * WriterConfig cfg = WriterConfig.fromSettings("received", settings);   // data.journal.*
 * try (JournalWriter writer = JournalWriter.open(cfg)) {
 *     JournalRecordBuilder rec = new JournalRecordBuilder();             // 재사용
 *     rec.reset().eventTimeUs(t).raw(buf, off, len).addString(20, "session-1");
 *     long offset = writer.append(rec);   // 아직 지속되지 않았다
 *     writer.commit();                    // 보통은 group commit이 한다
 * }                                       // close 오류를 반드시 확인한다
 * }</pre>
 *
 * <h2>계약 (Go {@code journal.Writer}와 같은 의미)</h2>
 *
 * <ul>
 *   <li><b>{@code append} 성공 ≠ 지속됨.</b> 돌려준 offset은 commit(또는 group commit 간격·바이트 한도)
 *       뒤에야 {@code head}로 공개되어 reader가 본다. append에서 fsync하지 않는 것은 의도다.
 *   <li><b>{@link #close()} 오류를 확인해야 한다.</b> close가 마지막 commit을 한다. 오류를 버리면 append가 성공했다고
 *       믿은 레코드를 잃을 수 있다. close는 열린 세그먼트를 seal하지 않는다(다음 writer가 이어 쓴다).
 *   <li><b>공간 부족은 {@link JournalWriteException.Reason#NO_SPACE}로 바로 실패한다.</b> 보관(spill·강제 삭제)을
 *       한 번 돌려 보고 그래도 없으면 실패다. 무한 재시도로 감싸지 않는다 — ingest가 역압으로 대응한다.
 * </ul>
 *
 * <h2>할당</h2>
 *
 * <p>쓰기 경로는 레코드마다 할당하지 않는다 (AGENTS.md §5.6). 레코드는 {@link JournalRecordBuilder}가 블록
 * 버퍼에 바로 직렬화하고(중간 버퍼 없음), 블록 버퍼·프레임 버퍼·LZ4 해시 테이블·CRC 객체를 재사용한다.
 * 측정값은 C4 결과 절과 {@code WriterAllocationTest}.
 *
 * <h2>writer는 하나</h2>
 *
 * <p>{@code <primary>/<stream>/writer.lock}에 OS 파일 잠금을 건다. 같은 스트림을 두 번째로 열면
 * {@link JournalWriteException.Reason#LOCKED}다(같은 JVM 안이어도). Go writer도 <b>같은 파일에 같은 OS
 * 잠금</b>(Linux fcntl F_SETLK 전체 범위, Windows LockFileEx 0~Long.MAX_VALUE)을 잡으므로 Go와 Java writer도
 * 서로를 막는다 (C5, {@code journal/go/writerlock.go}, {@code CrossLanguageWriterLockTest}).
 *
 * <h2>동시성</h2>
 *
 * <p>여러 스레드에서 불러도 안전하다(내부 잠금). 다만 offset을 단조 증가로 유지하려면 append가 직렬화되므로
 * 동시성으로 얻는 것은 없다. 배경 스레드 하나가 group commit 타이머와 보관을 돌린다. {@link #close()}가 끝낸다.
 */
public final class JournalWriter implements AutoCloseable {

    private final WriterConfig cfg;
    private final StreamLayout layout;
    private final OffsetStore offsets;
    private final System.Logger log;
    private final SpaceSource primarySpace;
    private final SpaceSource spillSpace;

    /** 아래 전부를 보호한다. 배경 스레드와 호출자 스레드가 같이 들어온다. */
    private final ReentrantLock lock = new ReentrantLock();

    private final Condition stopSignal = lock.newCondition();
    private boolean closed;
    private boolean stopRequested;

    private SegmentFile seg;
    private IndexFileWriter index;

    /** 다음 append가 받을 offset. 아직 지속되지 않은 위치다. */
    private long nextOffset;

    // --- 쓰다 만 블록 (압축 전 payload: 프레이밍된 레코드들) ---
    private final byte[] blockBuf;
    private int blockLen;
    private int blockRecords;
    private long blockFirstOffset;
    private long blockMinEventUs;
    private long blockMaxEventUs;

    /** 블록 헤더 자리(56B) + 압축 결과 + 패딩. 블록 하나를 한 번의 쓰기로 내보내려고 한 버퍼에 모은다. */
    private final byte[] frameBuf;

    private final ByteBuffer frameBuffer;
    private final Lz4BlockCompressor lz4 = new Lz4BlockCompressor();
    private final CRC32C crc = new CRC32C();

    /** 블록이 지속된 뒤 {@code .idx}에 쓸 항목들(인코딩된 상태). commit이 쓴다 (§5). */
    private byte[] pendingIndex = new byte[SegmentFormat.INDEX_ENTRY_LEN * 64];

    private int pendingIndexLen;

    /** 지속되지 않은 바이트. commit_bytes를 넘으면 commit을 당긴다. */
    private long unsyncedBytes;

    /** 마지막으로 공개한 head. */
    private Head head = Head.EMPTY;

    /** sealed 세그먼트 요약 캐시. sealed 세그먼트는 변하지 않으므로 안전하다. */
    private final Map<Long, Summary> summaries = new HashMap<>();

    private long statAppendedRecords;
    private long statAppendedBytes;
    private long statCompressedBytes;
    private long statSegmentsDeleted;
    private long statSegmentsForceDeleted;
    private long statSpillEvents;
    private long statSpillBytes;

    private final FileChannel lockChannel;
    private final FileLock fileLock;
    private Thread background;

    /** 이 스트림의 세대 ID(§8.1). 열 때 정하고 바꾸지 않는다. */
    private Generation generation;

    /** 이 writer가 쓰는 스트림의 세대 ID(segment-format.md §8.1). */
    public Generation generation() {
        return generation;
    }

    private JournalWriter(WriterConfig cfg, FileChannel lockChannel, FileLock fileLock) {
        this.cfg = cfg;
        this.layout = cfg.layout();
        this.offsets = new OffsetStore(layout);
        this.log = cfg.logger();
        this.lockChannel = lockChannel;
        this.fileLock = fileLock;
        this.primarySpace = SpaceSource.of(cfg.primaryMaxBytes(), layout.streamDir(StreamLayout.Location.PRIMARY));
        this.spillSpace = layout.hasSpill()
                ? SpaceSource.of(cfg.spillMaxBytes(), layout.streamDir(StreamLayout.Location.SPILL))
                : null;
        // 버퍼를 미리 잡는다. 첫 블록부터 할당 없이 돌게 하려는 것이다.
        int maxPayload = cfg.maxBlockPayload();
        this.blockBuf = new byte[maxPayload];
        this.frameBuf = new byte[SegmentFormat.BLOCK_HEADER_LEN + Lz4BlockCompressor.maxCompressedLength(maxPayload)
                + cfg.writeAlignBytes()];
        this.frameBuffer = ByteBuffer.wrap(frameBuf);
        resetBlock();
    }

    /**
     * 스트림의 writer를 연다. 여는 동안 복구를 끝낸다 ({@code segment-format.md} §6): 마지막 세그먼트의 잘린
     * 꼬리를 버리고, 색인을 맞추고, {@code head}와 소비자 offset이 복구값보다 앞서 있으면 되돌린다(유실이 있었다는
     * 뜻이므로 경고한다). 배경 스레드 하나를 띄운다.
     *
     * @throws JournalWriteException 다른 writer가 이 스트림을 잡고 있으면 {@code LOCKED}
     * @throws IOException 디렉터리·세그먼트를 열 수 없거나 세그먼트 헤더가 깨졌을 때
     */
    public static JournalWriter open(WriterConfig cfg) throws IOException {
        StreamLayout layout = cfg.layout();
        ensureDirs(layout);
        Path lockPath = layout.writerLockPath();
        FileChannel lockChannel =
                DurableFiles.open(lockPath, Set.of(StandardOpenOption.CREATE, StandardOpenOption.WRITE));
        FileLock fileLock;
        try {
            fileLock = lockChannel.tryLock();
        } catch (OverlappingFileLockException | IOException e) {
            closeQuietly(lockChannel, e);
            throw new JournalWriteException(JournalWriteException.Reason.LOCKED,
                    "스트림 %s의 writer 잠금(%s)을 잡을 수 없다".formatted(cfg.stream(), lockPath), e);
        }
        if (fileLock == null) {
            JournalWriteException e = new JournalWriteException(JournalWriteException.Reason.LOCKED,
                    "스트림 %s를 다른 writer가 쓰고 있다(%s). 스트림 하나에 writer는 하나다 (streams.md §1)"
                            .formatted(cfg.stream(), lockPath));
            closeQuietly(lockChannel, e);
            throw e;
        }
        JournalWriter writer = new JournalWriter(cfg, lockChannel, fileLock);
        // 배경 스레드를 띄우기 전이라 경쟁은 없지만, 상태 필드는 언제나 잠금 안에서 쓴다는 규칙을 지킨다.
        writer.lock.lock();
        try {
            writer.recoverAndOpen();
        } catch (IOException | RuntimeException e) {
            writer.releaseAfterFailedOpen(e);
            throw e;
        } finally {
            writer.lock.unlock();
        }
        writer.startBackground();
        return writer;
    }

    private static void ensureDirs(StreamLayout layout) throws IOException {
        List<Path> dirs = new ArrayList<>();
        dirs.add(layout.segmentsDir(StreamLayout.Location.PRIMARY));
        dirs.add(layout.consumersDir());
        if (layout.hasSpill()) {
            dirs.add(layout.segmentsDir(StreamLayout.Location.SPILL));
        }
        for (Path dir : dirs) {
            try {
                Files.createDirectories(dir, DurableFiles.dirAttrs());
            } catch (IOException e) {
                throw new IOException("디렉터리 %s 생성 실패: %s".formatted(dir, e.getMessage()), e);
            }
        }
        // 디렉터리 엔트리가 지속되지 않으면 전원 장애 후 방금 만든 세그먼트가 사라진 것처럼 보인다.
        for (Path dir : dirs) {
            DurableFiles.syncDir(dir);
            DurableFiles.syncDir(DurableFiles.parentOf(dir));
        }
    }

    private void releaseAfterFailedOpen(Exception cause) {
        try {
            if (index != null) {
                index.close();
            }
            if (seg != null) {
                seg.close();
            }
        } catch (IOException e) {
            cause.addSuppressed(e);
        }
        try {
            fileLock.release();
        } catch (IOException e) {
            cause.addSuppressed(e);
        }
        closeQuietly(lockChannel, cause);
    }

    private static void closeQuietly(FileChannel channel, Exception cause) {
        try {
            channel.close();
        } catch (IOException e) {
            cause.addSuppressed(e);
        }
    }

    // --- 복구 ------------------------------------------------------------------

    private void recoverAndOpen() throws IOException {
        // 프레이밍까지 검사한다. 블록 CRC는 맞는데 프레이밍이 깨진 세그먼트에 이어 쓰면 그 블록을 읽는 소비자가
        // 전부 막힌다.
        SegmentScanner scanner = new SegmentScanner(new SegmentScanner.Options(cfg.maxRecordBytes(), true, false));
        Head previous = null;
        try {
            previous = offsets.readHead().orElse(null);
        } catch (IOException e) {
            // 깨진 head는 reconcileDurablePositions가 경고하고 다시 쓴다. 여기서는 비교만 하지 않는다.
        }
        SegmentScanner.StreamRecovery recovery = scanner.recoverStream(layout, this::warn);
        nextOffset = recovery.nextOffset;
        // 복구가 head보다 앞에서 잘랐다: 지속된 블록이 손상돼 지속된 레코드를 버렸다(segment-format.md §6 9번). 잘라낸 구간의
        // offset이 새 레코드에 다시 붙는데, reader는 손상 블록만 건너뛰고 그 뒤 블록을 이미 넘겼을 수 있다.
        boolean durableCut = previous != null && Long.compareUnsigned(previous.nextOffset(), nextOffset) > 0;
        // 세대는 세그먼트를 쓰기 전에 정한다(segment-format.md §8.1). 저장소가 멱등 키 (stream, generation, offset)로 이 Journal의
        // 레코드를 옛 Journal의 같은 offset과 가른다(C7). 복구가 head보다 앞에서 잘랐으면 새 세대다(§6 9번).
        generation = Generation.ensure(layout, !recovery.segments.isEmpty(), durableCut, cfg.generationSource(), this::warn);

        if (recovery.active != null) {
            // 쓰다 말고 죽은(또는 close한) 세그먼트다. 논리적 끝부터 이어 쓴다.
            StreamLayout.SegmentRef ref = recovery.activeRef;
            seg = SegmentFile.openForAppend(ref.segmentPath(), recovery.active);
            index = IndexFileWriter.create(ref.indexPath(), ref.baseOffset(), recovery.indexes.get(ref.baseOffset()));
        } else {
            createSegmentLocked(nextOffset);
        }

        // sealed 세그먼트 요약을 캐시에 채운다. 보관 판단이 바로 돌 수 있게 한다.
        for (StreamLayout.SegmentRef ref : recovery.segments) {
            if (seg != null && ref.baseOffset() == seg.baseOffset) {
                continue;
            }
            List<IndexEntry> entries = recovery.indexes.get(ref.baseOffset());
            Summary summary = summaryFromIndex(ref, entries);
            if (summary != null) {
                summaries.put(ref.baseOffset(), summary);
            }
        }
        reconcileDurablePositions();
    }

    /**
     * {@code head}와 소비자 offset을 복구된 {@code next_offset}에 맞춘다 (§6 7번). 앞서 있으면 유실이 있었다는
     * 뜻이다(performance 모드의 전원·OS 장애). 조용히 되돌리면 아무도 모르므로 경고한다.
     */
    private void reconcileDurablePositions() throws IOException {
        Head previous = null;
        try {
            previous = offsets.readHead().orElse(null);
        } catch (IOException e) {
            // head를 못 읽는다고 스트림을 못 열면 복구할 방법이 없다. 복구값으로 새로 쓴다.
            warn("head를 읽을 수 없어 복구값으로 다시 쓴다 error=" + e.getMessage());
        }
        if (previous != null && Long.compareUnsigned(previous.nextOffset(), nextOffset) > 0) {
            warn("head가 복구된 next_offset보다 앞서 있다. 되돌린다(유실 발생) head_next_offset=%d recovered_next_offset=%d"
                    .formatted(previous.nextOffset(), nextOffset));
        }
        head = new Head(nextOffset, seg.baseOffset, seg.dataEnd, nowUs());
        offsets.writeHead(head);

        for (String consumer : offsets.listConsumers()) {
            ConsumerOffset offset;
            try {
                offset = offsets.readConsumer(consumer).orElse(null);
            } catch (IOException e) {
                // 깨진 offset 파일을 0으로 되돌리면 소비자가 전부 재처리한다. 경고만 하고 둔다.
                warn("소비자 offset을 읽을 수 없다. 그대로 둔다 consumer=%s error=%s".formatted(consumer, e.getMessage()));
                continue;
            }
            if (offset == null || Long.compareUnsigned(offset.committedNextOffset(), nextOffset) <= 0) {
                continue;
            }
            warn("소비자 offset이 복구된 next_offset보다 앞서 있다. 되돌린다(유실 발생) consumer=%s committed_next_offset=%d recovered_next_offset=%d"
                    .formatted(consumer, offset.committedNextOffset(), nextOffset));
            offsets.writeConsumer(consumer, new ConsumerOffset(nextOffset, nowUs(), offset.lastEventTimeUs()));
        }
        // 사본도 같이 되돌린다(§9.1 "사본은 원본과 같거나 뒤처진다"). 원본만 되돌리면 tmpfs를 한 번 더 잃었을 때 앞선 사본이
        // 되살아나, 되돌린 뒤 같은 offset으로 새로 쓰인 구간을 소비자가 조용히 건너뛴다. 원본을 먼저 바꿨다.
        for (String consumer : offsets.listConsumerCopies()) {
            ConsumerOffset copy;
            try {
                copy = offsets.readConsumerCopy(consumer).orElse(null);
            } catch (IOException e) {
                warn("소비자 위치 사본을 읽을 수 없다. 그대로 둔다 consumer=%s error=%s".formatted(consumer, e.getMessage()));
                continue;
            }
            if (copy == null || Long.compareUnsigned(copy.committedNextOffset(), nextOffset) <= 0) {
                continue;
            }
            warn("소비자 위치 사본이 복구된 next_offset보다 앞서 있다. 되돌린다 consumer=%s copy_committed_next_offset=%d recovered_next_offset=%d"
                    .formatted(consumer, copy.committedNextOffset(), nextOffset));
            offsets.writeConsumerCopy(consumer, new ConsumerOffset(nextOffset, nowUs(), copy.lastEventTimeUs()));
        }
    }

    private void createSegmentLocked(long baseOffset) throws IOException {
        // 세그먼트는 사전 할당되므로 생성 시점에 공간을 전부 쓴다. 여기서 막지 않으면 사전 할당이 실패한다.
        try {
            ensureSpaceLocked(cfg.segmentBytes());
        } catch (JournalWriteException e) {
            throw new JournalWriteException(e.reason(),
                    "세그먼트 base_offset=%d 생성 공간 확보 실패: %s".formatted(baseOffset, e.getMessage()), e);
        }
        SegmentFile created = SegmentFile.create(
                layout.segmentPath(StreamLayout.Location.PRIMARY, baseOffset),
                cfg.blockBytes(), baseOffset, nowUs(), cfg.compression(), cfg.writeAlignBytes(), cfg.segmentBytes());
        IndexFileWriter createdIndex;
        try {
            createdIndex = IndexFileWriter.create(
                    layout.indexPath(StreamLayout.Location.PRIMARY, baseOffset), baseOffset, List.of());
        } catch (IOException e) {
            try {
                created.close();
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
        seg = created;
        index = createdIndex;
    }

    private long nowUs() {
        Instant now = cfg.clock().instant();
        return now.getEpochSecond() * 1_000_000L + now.getNano() / 1_000;
    }

    /** 쓰다 만 블록을 비운다. 센티넬을 쓰는 이유는 레코드가 시간순이라고 가정하지 않기 때문이다. */
    private void resetBlock() {
        blockLen = 0;
        blockRecords = 0;
        blockFirstOffset = 0;
        blockMinEventUs = Long.MAX_VALUE;
        blockMaxEventUs = Long.MIN_VALUE;
    }

    // --- append ----------------------------------------------------------------

    /**
     * 레코드 하나를 추가하고 부여한 offset을 돌려준다. 레코드는 호출 중에 직렬화되므로 돌아오면 {@code record}를
     * 바로 {@link JournalRecordBuilder#reset()}해 재사용할 수 있다.
     *
     * <p>돌려준 offset은 <b>아직 지속되지 않았다</b>(클래스 주석).
     *
     * @throws JournalWriteException {@code RECORD_TOO_LARGE}·{@code EMPTY_RECORD}(offset을 받지 않았다),
     *     {@code NO_SPACE}, {@code CLOSED}
     * @throws IOException 파일 쓰기 실패
     */
    public long append(JournalRecordBuilder record) throws IOException {
        lock.lock();
        try {
            return appendLocked(record);
        } finally {
            lock.unlock();
        }
    }

    /**
     * {@code records[from, from+count)}를 순서대로 추가하고 첫 offset을 돌려준다. 데이터 경로는 이벤트마다가 아니라
     * <b>ingest 배치마다</b> 이것을 부른다(잠금을 한 번만 잡는다, AGENTS.md §5.6).
     *
     * <p>중간에 실패하면 그 앞까지는 append된 상태로 남는다(부분 성공). 몇 건이 들어갔는지는 {@link #nextOffset()}로
     * 본다. 예외의 종류는 원인의 종류를 따른다.
     */
    public long appendBatch(JournalRecordBuilder[] records, int from, int count) throws IOException {
        if (from < 0 || count < 0 || from > records.length - count) {
            throw new IndexOutOfBoundsException("배치 구간 [%d, %d+%d)가 배열(%d)을 벗어난다"
                    .formatted(from, from, count, records.length));
        }
        lock.lock();
        try {
            long first = nextOffset;
            for (int i = 0; i < count; i++) {
                try {
                    appendLocked(records[from + i]);
                } catch (JournalWriteException e) {
                    throw new JournalWriteException(e.reason(),
                            "배치 %d건 중 %d번째 레코드 append 실패: %s".formatted(count, i, e.getMessage()), e);
                } catch (IOException e) {
                    throw new IOException(
                            "배치 %d건 중 %d번째 레코드 append 실패: %s".formatted(count, i, e.getMessage()), e);
                }
            }
            return first;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 이미 직렬화된 {@code JournalRecord} 바이트를 추가한다. {@code eventTimeUs}는 그 레코드의
     * {@code event_time_us}여야 한다(블록 min/max와 시간 탐색의 근거다, §4.2). 바이트는 호출 중에만 읽는다.
     */
    public long appendRaw(byte[] record, int off, int len, long eventTimeUs) throws IOException {
        if (off < 0 || len < 0 || off > record.length - len) {
            throw new IndexOutOfBoundsException("구간 [%d, %d+%d)가 배열(%d)을 벗어난다"
                    .formatted(off, off, len, record.length));
        }
        lock.lock();
        try {
            requireOpen();
            int start = reserveLocked(len);
            System.arraycopy(record, off, blockBuf, start + SegmentFormat.RECORD_FRAME_LEN, len);
            return finishAppendLocked(start, len, eventTimeUs);
        } finally {
            lock.unlock();
        }
    }

    private long appendLocked(JournalRecordBuilder record) throws IOException {
        requireOpen();
        if (record == null) {
            throw new IllegalArgumentException("null 레코드는 append할 수 없다");
        }
        int len = record.prepare();
        int start = reserveLocked(len);
        record.encodeTo(blockBuf, start + SegmentFormat.RECORD_FRAME_LEN);
        return finishAppendLocked(start, len, record.eventTimeUs());
    }

    private void requireOpen() throws JournalWriteException {
        if (closed) {
            throw new JournalWriteException(JournalWriteException.Reason.CLOSED, "journal: 이미 닫혔다");
        }
    }

    /**
     * {@code len}바이트 레코드가 들어갈 블록 버퍼 자리를 마련하고 프레임 시작 위치를 돌려준다. 블록이 목표 크기를
     * 넘게 되면 먼저 내보낸다. 목표보다 큰 레코드는 혼자 블록을 차지한다 — 쪼개지 않는다 (§4.3).
     */
    private int reserveLocked(int len) throws IOException {
        if (len == 0) {
            throw new JournalWriteException(JournalWriteException.Reason.EMPTY_RECORD,
                    "journal: 빈 레코드는 append할 수 없다(record_len 최소 1)");
        }
        if (len > cfg.maxRecordBytes()) {
            throw new JournalWriteException(JournalWriteException.Reason.RECORD_TOO_LARGE,
                    "journal: 레코드가 max_record_bytes를 넘는다: %d바이트 > %s=%d"
                            .formatted(len, WriterConfig.KEY_MAX_RECORD_BYTES, cfg.maxRecordBytes()));
        }
        int need = SegmentFormat.RECORD_FRAME_LEN + len;
        if (blockRecords > 0 && blockLen + need > cfg.blockBytes()) {
            flushBlockLocked();
        }
        // 앞 레코드를 넣은 뒤의 commit이 실패해 지속되지 않은 양이 한도를 넘은 채다. 넣기 전에 다시 commit해 실패하면
        // offset을 주지 않고 알린다 — 그래야 sync가 계속 실패하는 동안 append가 끝없이 앞서 나가지 않는다(역압).
        if (unsyncedBytes >= cfg.commitBytes()) {
            commitLocked();
        }
        return blockLen;
    }

    private long finishAppendLocked(int start, int len, long eventTimeUs) throws IOException {
        int bodyStart = start + SegmentFormat.RECORD_FRAME_LEN;
        LittleEndian.putInt(blockBuf, start, len);
        LittleEndian.putInt(blockBuf, start + 4, FormatEncoder.crc(blockBuf, bodyStart, len, crc));
        if (blockRecords == 0) {
            blockFirstOffset = nextOffset;
        }
        int need = SegmentFormat.RECORD_FRAME_LEN + len;
        blockLen += need;
        blockRecords++;
        blockMinEventUs = Math.min(blockMinEventUs, eventTimeUs);
        blockMaxEventUs = Math.max(blockMaxEventUs, eventTimeUs);

        long offset = nextOffset++;
        statAppendedRecords++;
        statAppendedBytes += need;

        // 여기부터의 실패는 <b>이 레코드의 실패가 아니다</b>: 레코드는 이미 offset을 받아 블록 버퍼(또는 세그먼트)에 들어 있고,
        // 실패한 내보내기·commit은 상태를 그대로 두어 다음 호출이 다시 한다. 예외를 던지면 호출자는 offset을 받지 않은 것으로
        // 보고 다시 넣어 같은 레코드가 두 번 저장된다. 실패는 다음 append(넣기 전에 다시 내보낸다)·commit·close가 알린다.
        try {
            // 목표 크기를 채웠으면 바로 내보낸다. 블록이 목표보다 커지지 않게 한다.
            if (blockLen >= cfg.blockBytes()) {
                flushBlockLocked();
            }
            // 지속되지 않은 양이 한도를 넘으면 commit을 당긴다. 간격을 기다리면 commit 하나가 너무 커져 fsync가 튄다.
            if (unsyncedBytes >= cfg.commitBytes()) {
                commitLocked();
            }
        } catch (IOException e) {
            log.log(Level.WARNING, "stream=" + cfg.stream() + " 레코드를 넣은 뒤 블록 내보내기·commit이 실패했다. "
                    + "다음 append·commit이 다시 시도한다: offset " + offset, e);
        }
        return offset;
    }

    /**
     * 쓰다 만 블록을 압축해 세그먼트에 쓴다. 여기서 sync하지 않는다(group commit). 색인 항목도 파일에 쓰지 않고
     * 모은다 — {@code .idx}는 블록이 지속된 뒤에 추가해야 한다 (§5).
     */
    private void flushBlockLocked() throws IOException {
        if (blockRecords == 0) {
            return;
        }
        // 직전 세그먼트 생성이 NO_SPACE로 실패했으면 seg가 없다. 다시 시도한다 — 그 사이 소비자가 따라잡아 공간이
        // 생겼을 수 있다. 여기서 복구하지 않으면 writer가 영구히 멈추고 쓰다 만 블록도 잃는다.
        if (seg == null) {
            createSegmentLocked(blockFirstOffset);
        }

        // 1. 헤더 자리를 비워 두고 그 뒤에 압축한다. 한 버퍼 = 한 번의 쓰기.
        int codec = SegmentFormat.COMPRESSION_NONE;
        int compressedLen = blockLen;
        if (cfg.compression() == SegmentFormat.COMPRESSION_LZ4) {
            int n = lz4.compress(blockBuf, 0, blockLen, frameBuf, SegmentFormat.BLOCK_HEADER_LEN);
            // 줄지 않으면 비압축으로 둔다(Go와 같다). 형식이 블록마다 다른 코덱을 허용한다(§4.4).
            if (n > 0 && n < blockLen) {
                codec = SegmentFormat.COMPRESSION_LZ4;
                compressedLen = n;
            }
        }
        if (codec == SegmentFormat.COMPRESSION_NONE) {
            System.arraycopy(blockBuf, 0, frameBuf, SegmentFormat.BLOCK_HEADER_LEN, blockLen);
        }

        // 2. 이 블록과 꼬리까지 들어가지 않으면 세그먼트를 바꾼다.
        if (!seg.hasRoomFor(compressedLen)) {
            rollSegmentLocked();
        }

        // 3. 패딩으로 정렬 크기까지 채운다. 패딩까지 한 번에 써야 정렬된 쓰기가 된다.
        int frameLen = (int) (seg.frameEnd(compressedLen) - seg.dataEnd);
        Arrays.fill(frameBuf, SegmentFormat.BLOCK_HEADER_LEN + compressedLen, frameLen, (byte) 0);

        // 4. 공간을 확인한다. 희소 파일이라 블록을 쓸 때 실제 공간이 줄어든다.
        ensureSpaceLocked(frameLen);

        int payloadCrc = FormatEncoder.crc(frameBuf, SegmentFormat.BLOCK_HEADER_LEN, compressedLen, crc);
        FormatEncoder.blockHeader(frameBuf, 0, codec, compressedLen, blockLen, blockRecords, blockFirstOffset,
                blockMinEventUs, blockMaxEventUs, payloadCrc, crc);

        long filePos = seg.dataEnd;
        frameBuffer.clear().limit(frameLen);
        seg.writeFrame(frameBuffer, blockFirstOffset + blockRecords, blockMinEventUs, blockMaxEventUs);

        if (pendingIndexLen + SegmentFormat.INDEX_ENTRY_LEN > pendingIndex.length) {
            pendingIndex = Arrays.copyOf(pendingIndex, pendingIndex.length * 2);
        }
        FormatEncoder.indexEntry(pendingIndex, pendingIndexLen, blockFirstOffset, filePos, blockMinEventUs,
                blockMaxEventUs, blockRecords, compressedLen);
        pendingIndexLen += SegmentFormat.INDEX_ENTRY_LEN;
        unsyncedBytes += frameLen;
        statCompressedBytes += compressedLen;
        resetBlock();
    }

    /**
     * 지금 세그먼트를 seal하고 새 세그먼트를 연다. 쓰다 만 블록은 아직 버퍼에 있으므로 새 세그먼트의
     * {@code base_offset}은 그 블록의 첫 offset이다.
     */
    private void rollSegmentLocked() throws IOException {
        // 1. 지금까지 쓴 블록을 지속시키고 색인을 맞춘다. seal 전에 해야 꼬리가 가리키는 블록이 전부 디스크에 있다.
        seg.sync();
        index.append(pendingIndex, pendingIndexLen);
        pendingIndexLen = 0;
        long sealedTimeUs = nowUs();
        seg.seal(sealedTimeUs);

        // 2. head를 갱신한다. 이 세그먼트의 모든 레코드가 지속됐다.
        head = new Head(seg.nextOffset, seg.baseOffset, seg.dataEnd, sealedTimeUs);
        offsets.writeHead(head);

        // 3. 보관 판단용 요약. sealed 세그먼트는 변하지 않는다.
        summaries.put(seg.baseOffset, new Summary(seg.baseOffset, seg.nextOffset, seg.dataEnd,
                seg.minEventTimeUs, seg.maxEventTimeUs, sealedTimeUs));

        // 4. 닫는다. 쓰기 경로이므로 close 오류도 확인한다.
        index.close();
        seg.close();
        index = null;
        seg = null;

        // 5. 새 세그먼트.
        long base = blockRecords == 0 ? nextOffset : blockFirstOffset;
        unsyncedBytes = 0;
        createSegmentLocked(base);
    }

    // --- commit ----------------------------------------------------------------

    /**
     * 쓰다 만 블록을 내보내고 fdatasync로 지속시킨 뒤 {@code head}에 새 위치를 공개한다. 돌아온 뒤에는 그 전에
     * append한 모든 레코드를 reader가 볼 수 있다.
     */
    public void commit() throws IOException {
        lock.lock();
        try {
            commitLocked();
        } finally {
            lock.unlock();
        }
    }

    /** group commit 한 번. 순서가 명세로 정해져 있다: 블록 → fdatasync → .idx → head (§5, §8). */
    private void commitLocked() throws IOException {
        flushBlockLocked();
        if (seg == null) {
            return; // 쓰다 만 블록도 세그먼트도 없다. 공개할 것이 없다.
        }
        if (unsyncedBytes == 0 && pendingIndexLen == 0 && head.nextOffset() == nextOffset) {
            return; // 바뀐 것이 없다
        }
        seg.sync();
        index.append(pendingIndex, pendingIndexLen);
        pendingIndexLen = 0;
        head = new Head(seg.nextOffset, seg.baseOffset, seg.dataEnd, nowUs());
        offsets.writeHead(head);
        unsyncedBytes = 0;
    }

    /** 다음 append가 받을 offset. 지속된 위치가 아니라 <b>부여 예정 위치</b>다. */
    public long nextOffset() {
        lock.lock();
        try {
            return nextOffset;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 지금 세그먼트를 seal하고 새 세그먼트를 연다. 운영·테스트에서 "지금 닫아라"가 필요할 때 쓴다(아카이브는 닫힌
     * 세그먼트만 옮긴다). 블록이 하나도 없으면 아무것도 하지 않는다.
     */
    public void rotate() throws IOException {
        lock.lock();
        try {
            requireOpen();
            flushBlockLocked();
            if (seg == null || seg.blockCount == 0) {
                return;
            }
            rollSegmentLocked();
        } finally {
            lock.unlock();
        }
    }

    /** 지금까지의 지표 값. 어느 스레드에서나 부를 수 있다. */
    public WriterMetrics metrics() {
        lock.lock();
        try {
            return new WriterMetrics(cfg.stream(), head.nextOffset(), nextOffset, statAppendedRecords,
                    statAppendedBytes, statCompressedBytes, statSegmentsDeleted, statSegmentsForceDeleted,
                    statSpillEvents, statSpillBytes);
        } finally {
            lock.unlock();
        }
    }

    /**
     * commit한 뒤 파일을 닫고 잠금을 푼다. 두 번 불러도 안전하다. <b>오류를 반드시 확인한다</b>(클래스 주석).
     */
    @Override
    public void close() throws IOException {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            stopRequested = true;
            stopSignal.signalAll();
        } finally {
            lock.unlock();
        }
        // 배경 스레드를 먼저 끝낸다. 그러지 않으면 닫은 파일에 commit한다.
        boolean interrupted = false;
        Thread t = background;
        while (t != null && t.isAlive()) {
            try {
                t.join();
            } catch (InterruptedException e) {
                interrupted = true; // 닫기는 끝까지 한다. 인터럽트는 아래에서 되살린다.
            }
        }
        IOException failure = null;
        lock.lock();
        try {
            try {
                commitLocked(); // 마지막 commit은 반드시 돈다
            } catch (IOException e) {
                failure = e;
            }
            failure = closeQuietlyInto(failure, index == null ? null : index::close);
            failure = closeQuietlyInto(failure, seg == null ? null : seg::close);
            index = null;
            seg = null;
            failure = closeQuietlyInto(failure, fileLock::release);
            failure = closeQuietlyInto(failure, lockChannel::close);
        } finally {
            lock.unlock();
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (failure != null) {
            throw new IOException("writer 닫기 실패: " + failure.getMessage(), failure);
        }
    }

    private interface IoAction {
        void run() throws IOException;
    }

    private static IOException closeQuietlyInto(IOException failure, IoAction action) {
        if (action == null) {
            return failure;
        }
        try {
            action.run();
        } catch (IOException e) {
            if (failure == null) {
                return e;
            }
            failure.addSuppressed(e);
        }
        return failure;
    }

    // --- 배경 스레드 -------------------------------------------------------------

    private void startBackground() {
        Thread t = new Thread(this::loop, "journal-writer-" + cfg.stream());
        // 호출자가 close를 잊어도 JVM 종료를 막지 않는다. close를 부르면 join한다.
        t.setDaemon(true);
        background = t;
        t.start();
    }

    /** group commit 타이머와 보관. <b>close만 이 루프를 끝낸다</b>(stopRequested). */
    private void loop() {
        long commitEvery = cfg.commitInterval().toNanos();
        long retentionEvery = cfg.retentionInterval().toNanos();
        long nextCommit = System.nanoTime() + commitEvery;
        long nextRetention = System.nanoTime() + retentionEvery;
        while (true) {
            lock.lock();
            try {
                while (!stopRequested) {
                    long wait = Math.min(nextCommit, nextRetention) - System.nanoTime();
                    if (wait <= 0) {
                        break;
                    }
                    if (stopSignal.awaitNanos(wait) <= 0) {
                        break; // 기한이 됐다
                    }
                }
                if (stopRequested) {
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return; // 누가 이 스레드를 끊었다. close의 마지막 commit이 남은 것을 처리한다.
            } finally {
                lock.unlock();
            }
            long now = System.nanoTime();
            if (now - nextCommit >= 0) {
                // 실패를 삼키지 않는다. 다음 틱에서 다시 시도하되 운영자가 볼 수 있게 남긴다.
                try {
                    commit();
                } catch (IOException | RuntimeException e) {
                    log.log(Level.ERROR, "group commit 실패 stream=" + cfg.stream(), e);
                }
                nextCommit = now + commitEvery;
            }
            if (now - nextRetention >= 0) {
                try {
                    runRetention();
                } catch (IOException | RuntimeException e) {
                    log.log(Level.ERROR, "보관(spill·삭제) 실패 stream=" + cfg.stream(), e);
                }
                nextRetention = now + retentionEvery;
            }
        }
    }

    private void warn(String message) {
        log.log(Level.WARNING, "stream=" + cfg.stream() + " " + message);
    }

    private void info(String message) {
        log.log(Level.INFO, "stream=" + cfg.stream() + " " + message);
    }

    // --- 보관: spill, 일반 삭제, 강제 삭제 (streams.md §3) ------------------------

    /** 보관 판단에 필요한 sealed 세그먼트 요약. */
    private record Summary(
            long baseOffset, long nextOffset, long dataEnd, long minEventTimeUs, long maxEventTimeUs, long sealedTimeUs) {
        long lastOffset() {
            return nextOffset - 1;
        }
    }

    private record Candidate(StreamLayout.SegmentRef ref, Summary summary) {}

    /**
     * {@code .idx}가 가리키는 자리에서 꼬리를 읽어 요약을 만든다. 못 읽으면 {@code null} — 그 세그먼트는 sealed가
     * 아닌 것으로 다뤄 <b>삭제하지 않는다</b>(모르는 세그먼트를 지우지 않는 쪽이 안전하다).
     */
    private Summary summaryFromIndex(StreamLayout.SegmentRef ref, List<IndexEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        IndexEntry last = entries.get(entries.size() - 1);
        try (FileChannel file = FileChannel.open(ref.segmentPath(), StandardOpenOption.READ)) {
            ByteBuffer header = SegmentFormat.littleEndian(ByteBuffer.allocate(SegmentFormat.SEGMENT_HEADER_LEN));
            readFully(file, header, 0);
            int align = SegmentHeader.read(header, 0).writeAlignBytes();
            if (!SegmentFormat.validWriteAlign(align)) {
                return null;
            }
            long dataEnd = SegmentFormat.align(
                    last.filePos() + SegmentFormat.BLOCK_HEADER_LEN + last.compressedLen(), align);
            ByteBuffer footerBuf = SegmentFormat.littleEndian(ByteBuffer.allocate(SegmentFormat.SEGMENT_FOOTER_LEN));
            readFully(file, footerBuf, dataEnd);
            SegmentFooter footer = SegmentFooter.read(footerBuf, 0, new CRC32C());
            if (footer.dataEnd() != dataEnd) {
                return null;
            }
            return new Summary(ref.baseOffset(), footer.nextOffset(), dataEnd, footer.minEventTimeUs(),
                    footer.maxEventTimeUs(), footer.sealedTimeUs());
        } catch (IOException e) {
            return null;
        }
    }

    private static void readFully(FileChannel file, ByteBuffer buf, long position) throws IOException {
        long at = position;
        while (buf.hasRemaining()) {
            int n = file.read(buf, at);
            if (n < 0) {
                throw new java.io.EOFException("위치 %d에서 파일이 끝났다".formatted(at));
            }
            at += n;
        }
    }

    /**
     * spill과 삭제를 한 번 돌린다. 보통은 배경 스레드가 {@code retention_interval}마다 부른다. 여러 스레드에서
     * 불러도 안전하다.
     */
    public RetentionReport runRetention() throws IOException {
        lock.lock();
        try {
            // 예약량 0: "지금 쓴 만큼"을 기준으로 임계값을 본다.
            return runRetentionLocked(0);
        } finally {
            lock.unlock();
        }
    }

    /**
     * {@code streams.md} §3의 순서: 일반 삭제 → spill → 강제 삭제.
     *
     * <p>{@code reserveBytes}는 "곧 쓸 바이트"다. 임계값을 used가 아니라 used + reserve로 봐야, 사용률이 70%와
     * 100% 사이일 때 공간을 만들 수 있는데도 쓰기가 실패하는 일이 없다. {@link #ensureSpaceLocked}를 부르지
     * 않는다(그쪽이 이쪽을 부른다).
     */
    private RetentionReport runRetentionLocked(long reserveBytes) throws IOException {
        List<Long> spilled = new ArrayList<>();
        List<Long> deleted = new ArrayList<>();
        List<Long> forceDeleted = new ArrayList<>();

        List<Candidate> candidates = sealedCandidatesLocked();
        long floor = requiredConsumerFloorLocked();

        // 1. 일반 삭제 (§3.1)
        long nowUs = nowUs();
        List<Candidate> remaining = new ArrayList<>(candidates.size());
        for (Candidate c : candidates) {
            if (normalDeletable(c, floor, nowUs)) {
                deleteSegmentLocked(c);
                deleted.add(c.summary.baseOffset);
                statSegmentsDeleted++;
            } else {
                remaining.add(c);
            }
        }
        candidates = remaining;

        // 2. spill (§3.2 ①). performance 모드에서만 할 일이 있다.
        if (spillSpace != null) {
            candidates = spillLocked(candidates, reserveBytes, spilled);
        }

        // 3. 강제 삭제 (§3.2 ②)
        forceDeleteLocked(candidates, floor, reserveBytes, forceDeleted);

        SpaceSource.Usage primary = primarySpace.usage();
        SpaceSource.Usage spill = spillSpace == null ? new SpaceSource.Usage(0, 0) : spillSpace.usage();
        return new RetentionReport(spilled, deleted, forceDeleted, primary.used(), primary.capacity(),
                spill.used(), spill.capacity());
    }

    /** sealed 세그먼트를 오래된 것부터. 쓰고 있는 세그먼트는 삭제도 spill도 하지 않는다. */
    private List<Candidate> sealedCandidatesLocked() throws IOException {
        List<Candidate> candidates = new ArrayList<>();
        for (StreamLayout.SegmentRef ref : layout.listSegments()) {
            if (seg != null && ref.baseOffset() == seg.baseOffset) {
                continue;
            }
            Summary summary = summaries.get(ref.baseOffset());
            if (summary == null) {
                // 캐시에 없다(복구 직후나 다른 writer가 남긴 것). 꼬리를 읽어 본다.
                SegmentIndex idx = SegmentIndex.readOrNull(ref);
                if (idx == null) {
                    continue; // 요약을 못 만든다. 건드리지 않는다.
                }
                summary = summaryFromIndex(ref, idx.entries());
                if (summary == null) {
                    continue;
                }
                summaries.put(ref.baseOffset(), summary);
            }
            candidates.add(new Candidate(ref, summary));
        }
        return candidates;
    }

    /**
     * 필수 소비자들의 {@code committed_next_offset} 최솟값 (§3.1 2번). offset 파일이 없는 필수 소비자는 0으로 본다
     * — 아직 아무것도 처리하지 않았으므로 기다려 준다. 깨진 파일도 가장 보수적인 0으로 본다.
     *
     * @return 최솟값. 필수 소비자가 없으면 -1(부호 없는 최대값 = 막는 것이 없다)
     */
    private long requiredConsumerFloorLocked() {
        long floor = -1L;
        for (String consumer : cfg.requiredConsumers()) {
            ConsumerOffset offset;
            try {
                offset = offsets.readConsumer(consumer).orElse(null);
            } catch (IOException e) {
                warn("필수 소비자 offset을 읽을 수 없다. 삭제를 막는다 consumer=%s error=%s"
                        .formatted(consumer, e.getMessage()));
                return 0;
            }
            if (offset == null) {
                return 0;
            }
            if (Long.compareUnsigned(offset.committedNextOffset(), floor) < 0) {
                floor = offset.committedNextOffset();
            }
        }
        return floor;
    }

    private boolean normalDeletable(Candidate c, long floor, long nowUs) {
        // 2번: 모든 필수 소비자가 이 세그먼트의 마지막 레코드를 지나갔다.
        if (Long.compareUnsigned(floor, c.summary.lastOffset()) <= 0) {
            return false;
        }
        // 3번: 최소 보관 시간을 넘겼다.
        long ageUs = nowUs - c.summary.sealedTimeUs;
        return ageUs >= TimeUnit.NANOSECONDS.toMicros(cfg.minRetention().toNanos());
    }

    /**
     * primary 사용률이 상한을 넘으면 하한까지 sealed 세그먼트를 디스크로 옮긴다. 돌려주는 목록은 위치가 갱신된
     * 후보 전체다(강제 삭제 단계가 다시 평가한다).
     */
    private List<Candidate> spillLocked(List<Candidate> candidates, long reserveBytes, List<Long> spilled)
            throws IOException {
        SpaceSource.Usage usage = primarySpace.usage();
        if (usage.capacity() <= 0 || usage.ratio(reserveBytes) <= cfg.spillHighRatio()) {
            return candidates;
        }
        List<Candidate> out = new ArrayList<>(candidates);
        for (int i = 0; i < out.size(); i++) {
            Candidate c = out.get(i);
            if (c.ref.location() != StreamLayout.Location.PRIMARY) {
                continue;
            }
            if (usage.ratio(reserveBytes) <= cfg.spillLowRatio()) {
                break;
            }
            // spill 위치에 자리가 없으면 옮기지 않는다. 옮기면 디스크 쪽에서 강제 삭제가 돌아 더 많이 잃는다.
            if (!spillHasRoomLocked(Files.size(c.ref.segmentPath()))) {
                break;
            }
            long moved = spillSegmentLocked(c);
            spilled.add(c.summary.baseOffset);
            statSpillEvents++;
            statSpillBytes += moved;
            long base = c.summary.baseOffset;
            out.set(i, new Candidate(new StreamLayout.SegmentRef(base,
                    layout.segmentPath(StreamLayout.Location.SPILL, base),
                    layout.indexPath(StreamLayout.Location.SPILL, base),
                    StreamLayout.Location.SPILL), c.summary));
            usage = primarySpace.usage();
            if (usage.capacity() <= 0) {
                break;
            }
        }
        return out;
    }

    /**
     * 세그먼트 하나를 디스크로 옮긴다: 임시 이름으로 복사 → fdatasync → rename → 원본 삭제 (§2.1). 어느 시점에도
     * 최소 한 곳에 온전한 파일이 있다. {@code .idx}도 옮긴다(파생 파일이라 실패는 경고만).
     */
    private long spillSegmentLocked(Candidate c) throws IOException {
        long base = c.summary.baseOffset;
        Path segSrc = layout.segmentPath(StreamLayout.Location.PRIMARY, base);
        Path segDst = layout.segmentPath(StreamLayout.Location.SPILL, base);
        Path idxSrc = layout.indexPath(StreamLayout.Location.PRIMARY, base);
        Path idxDst = layout.indexPath(StreamLayout.Location.SPILL, base);
        long moved;
        try {
            moved = DurableFiles.copyAtomic(segSrc, segDst);
        } catch (IOException e) {
            throw new IOException("세그먼트 %d spill 실패: %s".formatted(base, e.getMessage()), e);
        }
        try {
            DurableFiles.copyAtomic(idxSrc, idxDst);
        } catch (IOException e) {
            warn("spill 중 색인 복사 실패. 필요할 때 재생성한다 base_offset=%d error=%s".formatted(base, e.getMessage()));
        }
        // 양쪽에 온전한 파일이 있는 지금 원본을 지운다.
        Files.deleteIfExists(segSrc);
        Files.deleteIfExists(idxSrc);
        DurableFiles.syncDir(layout.segmentsDir(StreamLayout.Location.PRIMARY));
        info("세그먼트를 디스크로 옮겼다(spill) base_offset=%d bytes=%d from=primary to=spill".formatted(base, moved));
        return moved;
    }

    /**
     * 한도를 넘은 만큼 오래된 sealed 세그먼트를 지운다. <b>소비자 통과 조건을 무시하므로 유실이 생길 수 있다.</b>
     *
     * <p>삭제는 언제나 스트림 전체에서 <b>가장 오래된 것부터</b>(앞쪽 접두사)다. 한도를 넘은 위치의 세그먼트만
     * 골라 지우면 스트림 중간에 구멍이 생겨 소비자가 유실을 조용히 건너뛴다. 그래서 판단은 "어느 위치든 한도를
     * 넘었는가"로 한다 (Go {@code forceDeleteLocked} 주석).
     */
    private void forceDeleteLocked(List<Candidate> candidates, long floor, long reserveBytes, List<Long> forceDeleted)
            throws IOException {
        for (Candidate c : candidates) {
            if (!anyOverLimitLocked(reserveBytes)) {
                break; // 뒤의 후보는 더 최신이다
            }
            boolean lagging = Long.compareUnsigned(floor, c.summary.lastOffset()) <= 0;
            deleteSegmentLocked(c);
            forceDeleted.add(c.summary.baseOffset);
            statSegmentsForceDeleted++;
            if (lagging) {
                warn(("한도 초과로 세그먼트를 강제 삭제했다(유실 발생) base_offset=%d offset_range_first=%d "
                                + "offset_range_last=%d location=%s lagging_consumers=%s")
                        .formatted(c.summary.baseOffset, c.summary.baseOffset, c.summary.lastOffset(),
                                c.ref.location(), laggingConsumersLocked(c.summary.lastOffset())));
            } else {
                info("한도 초과로 세그먼트를 강제 삭제했다(모든 필수 소비자는 통과) base_offset=%d location=%s"
                        .formatted(c.summary.baseOffset, c.ref.location()));
            }
        }
    }

    private boolean anyOverLimitLocked(long reserveBytes) throws IOException {
        // primary는 상한 비율(70%)로, spill은 설정된 한도 자체(1.0)로 본다. 곧 쓸 바이트는 primary에 쓴다.
        SpaceSource.Usage primary = primarySpace.usage();
        if (primary.capacity() > 0 && primary.ratio(reserveBytes) > cfg.spillHighRatio()) {
            return true;
        }
        if (spillSpace != null) {
            SpaceSource.Usage spill = spillSpace.usage();
            return spill.capacity() > 0 && spill.ratio(0) > 1.0;
        }
        return false;
    }

    private boolean spillHasRoomLocked(long bytes) throws IOException {
        if (spillSpace == null) {
            return false;
        }
        SpaceSource.Usage usage = spillSpace.usage();
        return usage.capacity() <= 0 || usage.used() + bytes <= usage.capacity();
    }

    private List<String> laggingConsumersLocked(long lastOffset) throws IOException {
        List<String> laggards = new ArrayList<>();
        for (String consumer : offsets.listConsumers()) {
            try {
                ConsumerOffset offset = offsets.readConsumer(consumer).orElse(null);
                if (offset != null && Long.compareUnsigned(offset.committedNextOffset(), lastOffset) <= 0) {
                    laggards.add(consumer);
                }
            } catch (IOException e) {
                // 경고 목록을 만드는 중이다. 못 읽는 소비자는 빼고 계속한다(Go와 같다).
            }
        }
        return laggards;
    }

    /** {@code .seg}와 {@code .idx}를 양쪽 위치에서 지운다(spill 중에 죽으면 둘 다 남을 수 있다). */
    private void deleteSegmentLocked(Candidate c) throws IOException {
        long base = c.summary.baseOffset;
        for (StreamLayout.Location loc : StreamLayout.Location.values()) {
            if (layout.streamDir(loc) == null) {
                continue;
            }
            for (Path path : List.of(layout.segmentPath(loc, base), layout.indexPath(loc, base))) {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    throw new IOException("세그먼트 파일 %s 삭제 실패: %s".formatted(path, e.getMessage()), e);
                }
            }
            DurableFiles.syncDir(layout.segmentsDir(loc));
        }
        summaries.remove(base);
    }

    /**
     * {@code need}바이트를 쓸 공간이 있는지 보고, 없으면 보관을 돌려 만들어 본다. 그래도 없으면 {@code NO_SPACE}다.
     * <b>조용히 버리지 않고 실패한다.</b>
     */
    private void ensureSpaceLocked(long need) throws IOException {
        if (hasSpaceLocked(need)) {
            return;
        }
        runRetentionLocked(need);
        if (hasSpaceLocked(need)) {
            return;
        }
        // 보관을 돌린 뒤의 사용량을 담는다. 운영자는 "치우고도 이만큼 차 있다"를 봐야 무엇을 늘릴지 판단한다.
        SpaceSource.Usage usage = primarySpace.usage();
        throw new JournalWriteException(JournalWriteException.Reason.NO_SPACE,
                "journal: primary와 spill 모두 공간이 없다: %s에 %d바이트가 필요하나 %d/%d 사용 중이다"
                        .formatted(primarySpace.describe(), need, usage.used(), usage.capacity()));
    }

    private boolean hasSpaceLocked(long need) throws IOException {
        SpaceSource.Usage usage = primarySpace.usage();
        return usage.capacity() <= 0 || usage.used() + need <= usage.capacity();
    }
}
