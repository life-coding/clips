package dev.clipsplatform.data.journal;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.zip.CRC32C;

/**
 * 스트림 하나를 소비자 하나의 이름으로, 자기 속도로 읽는다.
 *
 * <p>Go writer가 쓴 세그먼트를 읽는다 ({@code spec/journal/segment-format.md}). 형식은
 * 양쪽이 공유하고, 그것이 깨지지 않았는지는 언어 호환 테스트가 지킨다
 * ({@code GoWrittenSegmentCompatibilityTest}).
 *
 * <h2>전달 보장</h2>
 *
 * <b>최소 1회.</b> 소비자는 처리한 뒤 {@link #commit()}하므로 커밋 전에 죽으면 같은 레코드를
 * 다시 받는다. 중복을 거를 책임은 소비자에게 있고 멱등 키는 {@code (stream, offset)}이다.
 *
 * <h2>할당</h2>
 *
 * 레코드를 읽는 데 드는 할당이 없다. 블록 버퍼 두 개(압축된 것, 푼 것)를 재사용하고,
 * {@link #record()}가 돌려주는 뷰도 재사용한다. 그래서 <b>돌려받은 뷰는 다음
 * {@link #next()}에서 덮어쓰인다</b> — 값을 보관하려면 복사한다 (C1 §2).
 *
 * <h2>손상 처리</h2>
 *
 * <b>깨진 입력은 예외가 아니라 일상이다.</b> 블록 CRC가 틀리면 그 블록부터 끊고, 레코드
 * CRC가 틀리면 그 레코드만 건너뛴다 (§6). 둘 다 경고로 남기고 {@link #skippedRecords()}로
 * 센다. 세그먼트 헤더처럼 해석 자체가 불가능한 경우만 예외로 올라온다.
 *
 * <h2>읽기 한도</h2>
 *
 * 기본은 {@code head}(지속된 위치)까지다. {@link ReaderConfig.ReadLimit#WRITTEN}({@code realtime}만)이면 {@code written}
 * (쓰였지만 아직 지속되지 않았을 수 있는 위치)과 {@code head} 중 앞선 쪽까지 읽는다 ({@code segment-format.md} §8.2,
 * {@code streams.md} §2.1). {@code head}가 덮지 않는 구간에서 블록 검사가 실패하면 손상이 아니라 <b>아직 안 보임</b>으로
 * 보고 위치를 그대로 둔 채 다음 polling에서 다시 본다.
 *
 * <h2>범위 초과</h2>
 *
 * 다음에 읽을 offset이 현존하는 가장 오래된 세그먼트보다 과거면(강제 삭제가 추월) 기본은 {@link OffsetOutOfRangeException}
 * 이다. {@link ReaderConfig.OutOfRange#SKIP}({@code realtime}, {@code forward-*})이면 {@link #next()}가 위치를 가장 오래된
 * 곳으로 옮긴 뒤 {@link JournalGapException}으로 잃은 구간을 한 번 알린다 ({@code streams.md} §3.5).
 *
 * <h2>지속 위치를 잃은 스트림</h2>
 *
 * {@code generation}은 있는데 {@code head}가 없으면 writer가 아직 복구하기 전이다 ({@code segment-format.md} §9.2). 이때
 * reader는 열리지만 <b>시작 위치를 정하지 않는다</b>: {@link #next()}는 레코드를 주지 않고, {@code head}가 생기는 순간
 * 시작 위치(offset 파일 → 없으면 기본 시작 위치)를 정한다. 그 사이 {@link #commit()}은 아무것도 쓰지 않는다 — writer가
 * 되살릴 소비자 위치 사본을 덮지 않기 위해서다.
 *
 * <h2>동시성</h2>
 *
 * <b>하나의 reader를 여러 스레드에서 동시에 쓰면 안 된다.</b> 소비자마다 reader 하나,
 * offset 파일 하나다. 서로 다른 소비자의 reader는 동시에 돌아도 서로의 속도에 영향을 주지
 * 않는다. 같은 소비자 이름으로 둘 이상 돌릴 수 없다 — offset 파일이 하나이므로 서로의
 * 위치를 덮어쓴다 ({@code streams.md} §2).
 *
 * <h2>자원</h2>
 *
 * {@link AutoCloseable}이다. {@link #close()}는 <b>커밋하지 않는다</b> — 위치를 남기려면
 * 먼저 {@link #commit()}한다.
 */
public final class JournalReader implements AutoCloseable {

    private static final Logger LOG = System.getLogger(JournalReader.class.getName());

    private final ReaderConfig config;
    private final StreamLayout layout;
    private final OffsetStore offsets;
    private final JournalRecordDecoder decoder = new JournalRecordDecoder();
    private final JournalRecordView view = new JournalRecordView();
    private final CRC32C crc = new CRC32C();

    /** 블록 헤더·꼬리·세그먼트 헤더를 읽는 재사용 버퍼(가장 긴 것이 64바이트). 블록마다 새로 만들지 않는다. */
    private final ByteBuffer window = SegmentFormat.littleEndian(ByteBuffer.allocate(SegmentFormat.SEGMENT_HEADER_LEN));

    /** 압축된 블록 payload 버퍼. 가장 큰 블록만큼만 커진다. */
    private byte[] compressedBuf = new byte[SegmentFormat.MIN_BLOCK_BYTES];

    /** 압축 해제된 블록 payload 버퍼. 같음. */
    private byte[] plainBuf = new byte[SegmentFormat.MIN_BLOCK_BYTES];

    /** 마지막으로 온전히 읽은 {@code head}(지속된 위치). */
    private Head head = Head.EMPTY;

    /**
     * 마지막으로 온전히 읽은 {@code written}(§8.2). {@link ReaderConfig.ReadLimit#WRITTEN}이 아니거나 파일이 없으면
     * {@code null}이다 — 그러면 {@code head}로 물러선다.
     */
    private Head written;

    /** 읽기 한도: {@code head}와 {@code written} 중 {@code next_offset}이 큰 쪽(§8.2 순서). */
    private Head limit = Head.EMPTY;

    /** 다음에 읽을 레코드 offset. {@code limit.nextOffset}까지만 읽는다. */
    private long nextReadOffset;

    /** writer가 지속 위치를 되살리기 전이라 시작 위치를 아직 정하지 않았다(§9.2). */
    private boolean startPending;

    /** SKIP 소비자: 다음 {@link #next()}에서 위치가 범위 안인지 본다(열 때·seek 뒤). */
    private boolean rangeCheckPending;

    private OpenSegment segment;

    /** 지금 들고 있는 블록의 상태. */
    private long blockFirstOffset;

    private int blockRecordCount;
    private int blockRecordsRead;
    private int plainLength;
    private int framePos;

    /** 현재 세그먼트에서 다음에 읽을 블록의 파일 위치. */
    private long blockPos;

    private boolean sealedSegment;
    private long segmentDataEnd = -1;
    /** 꼬리의 {@code next_offset}. {@link #sealedSegment}일 때만 뜻이 있다. */
    private long segmentNextOffset;
    /** 블록 헤더는 온전한데 payload가 깨져 {@link #readBlockAt}이 실패했을 때 그 헤더. 아니면 {@code null}. */
    private BlockHeader corruptHeader;
    /** 건너뛸 자리를 아직 못 정해 기다리는 손상 위치(이미 경고했다). 없으면 -1. polling마다 경고를 쌓지 않는다. */
    private long corruptWarnedAt = -1;

    /** 현재 레코드. */
    private boolean hasCurrent;

    private long currentOffset;
    private int currentRecordOffset;
    private int currentRecordLength;
    private boolean currentDecoded;
    private long currentEventTimeUs;

    private long skippedRecords;
    private boolean closed;

    /**
     * 소비자의 reader를 연다.
     *
     * <p>offset 파일이 있으면 그 위치에서, 없으면 {@link ReaderConfig#start()}에서 시작한다. {@code latest}는 읽기
     * 한도(§8.2)의 {@code next_offset}이다.
     *
     * <p>{@code generation}은 있는데 {@code head}가 없으면(§9.2) 던지지 않고 시작 위치를 정하지 않은 채 연다
     * ({@link #isStartPending()}).
     *
     * @param config 설정
     * @throws OffsetOutOfRangeException {@link ReaderConfig.OutOfRange#ERROR}이고 커밋된 offset이 현존하는 가장 오래된
     *     세그먼트보다 과거일 때. 강제 삭제가 이 소비자를 추월했고 <b>유실이 있었다</b>는 뜻이다. SKIP이면 던지지 않고 첫
     *     {@link #next()}가 {@link JournalGapException}으로 알린다 ({@code streams.md} §3.5)
     * @throws IOException 디렉터리나 제어 파일을 읽을 수 없을 때
     */
    public JournalReader(ReaderConfig config) throws IOException {
        this.config = config;
        this.layout = new StreamLayout(config.primaryRoot(), config.spillRoot(), config.stream());
        this.offsets = new OffsetStore(layout);

        if (!Files.isRegularFile(layout.headPath()) && generationFileExists()) {
            // writer가 지속 위치를 잃은 스트림을 아직 열지 않았다(§9.2). 지금 offset 파일·기본 시작 위치로 정하면 writer가
            // 되살릴 사본과 어긋난다. head가 생길 때까지 미룬다.
            startPending = true;
            LOG.log(Level.INFO, () -> "스트림 %s: generation은 있는데 head가 없다. writer가 복구할 때까지 소비자 %s의 시작 위치를 정하지 않는다"
                    .formatted(config.stream(), config.consumer()));
            return;
        }
        refreshHead();
        resolveStart();
    }

    /**
     * writer가 {@code head}를 아직 쓰지 않아 시작 위치를 정하지 않은 상태인지 ({@code segment-format.md} §9.2).
     *
     * <p>이 상태에서는 {@link #next()}가 레코드를 주지 않고, {@link #commit()}은 아무것도 쓰지 않으며, {@link #generation()}은
     * 빈 값이다. {@link #nextReadOffset()}은 의미가 없다(0).
     *
     * @return 시작 위치가 미정이면 {@code true}
     */
    public boolean isStartPending() {
        return startPending;
    }

    /**
     * 다음 레코드로 넘어간다.
     *
     * <p>writer가 아직 공개하지 않았으면 <b>기다리지 않고</b> {@code false}를 돌려준다.
     * 기다리는 쪽이 필요하면 {@link #next(java.time.Duration)}를 쓴다. 시작 위치가 미정이면(§9.2) {@code head}가 생길
     * 때까지 {@code false}다.
     *
     * @return 읽을 레코드가 있으면 {@code true}
     * @throws JournalGapException SKIP 소비자의 다음 위치가 이미 지워졌을 때. 위치는 이미 가장 오래된 곳으로 옮겨져 있어
     *     다시 부르면 거기서 읽는다. 같은 구간을 두 번 알리지 않는다
     * @throws OffsetOutOfRangeException ERROR 소비자의 다음 위치가 이미 지워졌을 때. 위치는 그대로다
     * @throws IOException 세그먼트를 읽을 수 없을 때
     */
    public boolean next() throws IOException {
        requireOpen();
        hasCurrent = false;
        if (startPending && !tryResolveStart()) {
            return false;
        }
        if (rangeCheckPending) {
            checkRangeBeforeRead();
        }
        while (true) {
            if (advanceWithinBlock()) {
                return true;
            }
            if (!loadNextBlock()) {
                return false;
            }
        }
    }

    /**
     * 다음 레코드가 공개될 때까지 최대 {@code timeout}만큼 기다린다.
     *
     * <p>{@code head}를 {@link ReaderConfig#pollInterval()} 간격으로 다시 읽는다
     * (§8의 짧은 polling).
     *
     * @param timeout 최대 대기 시간
     * @return 읽을 레코드가 있으면 {@code true}. 시간이 다 되면 {@code false}
     * @throws IOException 세그먼트를 읽을 수 없을 때
     * @throws InterruptedException 기다리는 동안 인터럽트되었을 때
     */
    public boolean next(java.time.Duration timeout) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            if (next()) {
                return true;
            }
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            long sleepNanos = Math.min(remaining, config.pollInterval().toNanos());
            Thread.sleep(java.time.Duration.ofNanos(sleepNanos));
            if (!startPending) {
                refreshHead();
            }
        }
    }

    /**
     * 현재 레코드를 디코딩해서 돌려준다.
     *
     * <p>디코딩을 <b>필요할 때만</b> 한다. {@link #recordBytes()}만 쓰는 소비자는 디코딩
     * 비용을 내지 않는다. 같은 레코드에 두 번 불러도 한 번만 디코딩한다.
     *
     * <p><b>돌려주는 뷰는 다음 {@link #next()}에서 덮어쓰인다.</b>
     *
     * @return 현재 레코드의 뷰
     * @throws IllegalStateException 현재 레코드가 없을 때
     * @throws JournalFormatException protobuf 바이트가 깨졌을 때
     */
    @SuppressFBWarnings(
            value = "EI_EXPOSE_REP",
            justification =
                    "재사용하는 뷰를 돌려주는 것이 이 reader의 계약이다. 레코드마다 객체를 "
                            + "만들지 않기 위한 설계이고(C1 §2), 유효 기간은 메서드 주석이 "
                            + "명시한다. 복사본이 필요한 호출자는 recordBytes()를 쓴다")
    public JournalRecordView record() throws JournalFormatException {
        requireCurrent();
        if (!currentDecoded) {
            decoder.decode(plainBuf, currentRecordOffset, currentRecordLength, view);
            currentDecoded = true;
        }
        return view;
    }

    /**
     * 현재 레코드의 디코딩하지 않은 protobuf 바이트를 새 배열로 복사해 돌려준다.
     *
     * <p>핫 패스에서는 {@link #recordBuffer()}로 구간을 직접 본다.
     *
     * @return 레코드 바이트 복사본
     * @throws IllegalStateException 현재 레코드가 없을 때
     */
    public byte[] recordBytes() {
        requireCurrent();
        return java.util.Arrays.copyOfRange(
                plainBuf, currentRecordOffset, currentRecordOffset + currentRecordLength);
    }

    /**
     * 현재 레코드의 protobuf 바이트를 가리키는 읽기 전용 버퍼.
     *
     * <p>reader의 블록 버퍼를 <b>가리키므로 다음 {@link #next()}까지만 유효하다.</b>
     * 소비자가 자기 쪽 재사용 구조체로 바로 디코딩해서 복사를 없앨 수 있게 열어 둔다.
     *
     * @return 레코드 바이트를 가리키는 버퍼
     * @throws IllegalStateException 현재 레코드가 없을 때
     */
    public ByteBuffer recordBuffer() {
        requireCurrent();
        return ByteBuffer.wrap(plainBuf, currentRecordOffset, currentRecordLength)
                .asReadOnlyBuffer();
    }

    /**
     * 현재 레코드의 offset.
     *
     * @throws IllegalStateException 현재 레코드가 없을 때
     */
    public long offset() {
        requireCurrent();
        return currentOffset;
    }

    /**
     * 현재 레코드의 {@code event_time_us}.
     *
     * <p>전체 디코딩 없이 필드 1만 훑어 얻는다. 못 찾으면 0이다 (§9 "모르면 0").
     *
     * @throws IllegalStateException 현재 레코드가 없을 때
     */
    public long eventTimeUs() {
        requireCurrent();
        return currentEventTimeUs;
    }

    /**
     * "현재 레코드까지 처리했다"를 지속시킨다.
     *
     * <p>임시 파일 + rename이므로 부분 갱신이 보이지 않는다 (§9). 재시작 후에는
     * {@code offset() + 1}부터 읽는다. performance 모드면 그 뒤 spill에 사본도 쓴다(§9.1, {@code written}까지 읽는
     * 소비자는 빼고). 시작 위치가 미정이면(§9.2) 아무것도 쓰지 않는다.
     *
     * @throws IOException 원본이나 사본을 쓸 수 없을 때
     */
    public void commit() throws IOException {
        requireOpen();
        if (startPending) {
            return;
        }
        writeCommitted(new ConsumerOffset(
                nextReadOffset,
                Instant.now().toEpochMilli() * 1000L,
                hasCurrent ? currentEventTimeUs : 0));
    }

    /**
     * "{@code committedNextOffset} 앞까지 처리했다"를 지속시킨다. 재시작 후에는
     * {@code committedNextOffset}부터 읽는다.
     *
     * <p>{@link #commit()}과 다른 점: {@code commit()}은 <b>읽은 위치</b>를 커밋하지만, 소비자
     * 런너({@code dev.clipsplatform.data.store.ConsumerRunner})는 읽은 것보다 <b>뒤처진 위치</b>를
     * 커밋해야 한다. 저장소가 버퍼에 들고 있는 구간은 아직 지속되지 않았기 때문이다
     * ({@code spec/interfaces/store-writer.md} §5).
     *
     * @param committedNextOffset 다음에 읽을 offset. 지금 읽은 위치({@link #nextReadOffset()})를
     *     넘을 수 없다 — 읽지도 않은 레코드를 처리했다고 적으면 재시작 때 그 구간을 조용히 잃는다
     * @param lastEventTimeUs {@code committedNextOffset - 1} 레코드의 {@code event_time_us}. lag을
     *     시간으로 보여주기 위한 정보값이고 모르면 0이다 (§9)
     * <p>{@link #commit()}과 같이 performance 모드면 사본도 쓰고(§9.1), 시작 위치가 미정이면(§9.2) 아무것도 쓰지 않는다.
     *
     * @throws IllegalArgumentException {@code committedNextOffset}이 음수이거나 읽은 위치보다 클 때
     * @throws IOException 원본이나 사본을 쓸 수 없을 때
     */
    public void commit(long committedNextOffset, long lastEventTimeUs) throws IOException {
        requireOpen();
        if (startPending) {
            // writer가 되살릴 사본을 덮지 않는다(§9.2 "그 사이에 커밋하지 않는다"). 예외로 거부하지 않는 이유: 소비자 루프가
            // 주기적으로 커밋하므로 던지면 소비자가 멈춘다. 읽은 것이 없으니 잃을 것도 없다.
            return;
        }
        if (committedNextOffset < 0 || Long.compareUnsigned(committedNextOffset, nextReadOffset) > 0) {
            throw new IllegalArgumentException(
                    "소비자 %s: 커밋할 offset %d이 읽은 위치 %d보다 크다"
                            .formatted(config.consumer(), committedNextOffset, nextReadOffset));
        }
        writeCommitted(new ConsumerOffset(
                committedNextOffset, Instant.now().toEpochMilli() * 1000L, lastEventTimeUs));
    }

    /**
     * 원본을 교체한 <b>뒤</b> 사본을 쓴다(§9.1 순서). {@code written}까지 읽는 소비자는 사본을 쓰지 않는다 — 기본 시작이
     * {@code latest}라 위치를 잃어도 손해가 없고, 실시간 경로를 디스크 fsync 멈춤에 묶지 않기 위해서다.
     */
    private void writeCommitted(ConsumerOffset offset) throws IOException {
        offsets.writeConsumer(config.consumer(), offset);
        if (config.readLimit() != ReaderConfig.ReadLimit.WRITTEN) {
            offsets.writeConsumerCopy(config.consumer(), offset);
        }
    }

    /**
     * {@code head}를 다시 읽고 writer가 공개한 {@code next_offset}을 돌려준다.
     *
     * <p>소비자 lag({@code spec/openapi/ops-metrics.yaml}의 {@code ConsumerLag.head_next_offset})에
     * 쓴다. {@code head}를 못 읽으면 직전 값을 돌려준다.
     *
     * @return {@code head}의 {@code next_offset}
     * @throws IOException {@code head} 파일을 열 수 없을 때
     */
    public long headNextOffset() throws IOException {
        requireOpen();
        refreshHead();
        return head.nextOffset();
    }

    /**
     * 읽기 한도를 다시 읽고 그 {@code next_offset}을 돌려준다: {@link ReaderConfig.ReadLimit#HEAD}면
     * {@link #headNextOffset()}과 같고, {@code WRITTEN}이면 {@code head}와 {@code written} 중 큰 값이다(§8.2).
     *
     * @return 이 reader가 지금 읽을 수 있는 끝(배타적)
     * @throws IOException {@code head} 파일을 열 수 없을 때
     */
    public long readLimitNextOffset() throws IOException {
        requireOpen();
        refreshHead();
        return limit.nextOffset();
    }

    /**
     * 현재 레코드의 protobuf 바이트 수.
     *
     * @throws IllegalStateException 현재 레코드가 없을 때
     */
    public int recordLength() {
        requireCurrent();
        return currentRecordLength;
    }

    /**
     * 현재 레코드의 protobuf 바이트를 {@code dst[dstOffset..]}로 복사한다.
     *
     * <p>{@link #recordBytes()}와 달리 <b>할당하지 않는다.</b> 소비자 런너가 배치 버퍼에 레코드를
     * 모을 때 쓴다 — 레코드마다 배열이나 {@link ByteBuffer}를 만들지 않기 위한 것이다.
     *
     * @param dst 받을 배열. {@code dstOffset + recordLength()}만큼 자리가 있어야 한다
     * @param dstOffset 받을 위치
     * @throws IllegalStateException 현재 레코드가 없을 때
     * @throws IndexOutOfBoundsException 자리가 모자랄 때
     */
    public void copyRecordTo(byte[] dst, int dstOffset) {
        requireCurrent();
        System.arraycopy(plainBuf, currentRecordOffset, dst, dstOffset, currentRecordLength);
    }

    /**
     * 지금 적체: 아직 읽지 않은 레코드 수.
     *
     * <p>{@code head}를 다시 읽는다. 지표 이름은 {@code data.journal.consumer.lag_records}다.
     *
     * @return 적체 레코드 수
     * @throws IOException {@code head}를 읽을 수 없을 때
     */
    public long lagRecords() throws IOException {
        if (startPending) {
            return 0;
        }
        refreshHead();
        return Math.max(0, head.nextOffset() - nextReadOffset);
    }

    /**
     * {@code record_crc32c} 불일치나 프레이밍 손상으로 건너뛴 레코드 수.
     *
     * <p>0이 아니면 <b>유실이 있었다.</b> 운영자가 알아야 하는 값이다.
     */
    public long skippedRecords() {
        return skippedRecords;
    }

    /** 다음에 읽을 레코드 offset. 커밋된 위치가 아니라 reader의 현재 위치다. */
    public long nextReadOffset() {
        return nextReadOffset;
    }

    /**
     * 위치를 {@code offset}으로 옮긴다.
     *
     * <p>SKIP 소비자는 범위 밖이어도 던지지 않는다. 다음 {@link #next()}가 잃은 구간을 알린다 — 알림 경로를 하나로 두어
     * 소비자가 seek 중의 예외를 따로 다루지 않게 한다.
     *
     * @param offset 다음에 읽을 offset
     * @throws OffsetOutOfRangeException ERROR 소비자이고 현존하는 세그먼트보다 과거일 때
     * @throws IllegalStateException 시작 위치가 미정일 때(§9.2). writer가 복구하기 전에는 옮길 기준이 없다
     * @throws IOException 디렉터리를 읽을 수 없을 때
     */
    public void seek(long offset) throws IOException {
        requireOpen();
        requireStartResolved();
        if (config.onOutOfRange() == ReaderConfig.OutOfRange.SKIP) {
            rangeCheckPending = true;
        } else {
            checkOffsetInRange(offset);
        }
        nextReadOffset = offset;
        closeSegment();
        hasCurrent = false;
    }

    /**
     * {@code timeUs} 이후 첫 레코드가 들어 있을 수 있는 위치로 옮긴다.
     *
     * <p>{@code .idx}의 {@code max_event_time_us >= t}인 <b>첫</b> 항목으로 간다.
     * {@code min/max}가 겹칠 수 있으므로 요청한 시각보다 <b>이른</b> 레코드가 섞여 들어올 수
     * 있다. 최종 판정은 읽은 레코드의 {@code event_time_us}로 한다 (§5.1).
     *
     * @param timeUS epoch 마이크로초(UTC)
     * @throws IOException 디렉터리나 색인을 읽을 수 없을 때
     */
    public void seekToTime(long timeUS) throws IOException {
        requireOpen();
        requireStartResolved();
        List<StreamLayout.SegmentRef> segments = layout.listSegments();
        for (StreamLayout.SegmentRef ref : segments) {
            SegmentIndex index = SegmentIndex.readOrNull(ref);
            if (index == null) {
                // 색인이 없다. 이 세그먼트는 시간으로 좁힐 수 없으므로 처음부터 읽게 한다.
                // 넉넉한 쪽으로 틀리는 편이 안전하다(놓치는 것보다 더 읽는 것이 낫다).
                seek(ref.baseOffset());
                return;
            }
            long found = index.findFirstOffsetAtOrAfter(timeUS);
            if (found >= 0) {
                seek(found);
                return;
            }
        }
        // timeUS보다 새로운 레코드가 없다. 읽기 한도로 간다.
        refreshHead();
        seek(limit.nextOffset());
    }

    /** 현존하는 가장 오래된 레코드로 옮긴다. */
    public void seekToEarliest() throws IOException {
        requireStartResolved();
        seek(earliestOffset());
    }

    /** 지금 읽기 한도(§8.2, 기본은 head)로 옮긴다. 그 뒤에 들어오는 레코드만 읽는다. */
    public void seekToLatest() throws IOException {
        requireStartResolved();
        refreshHead();
        seek(limit.nextOffset());
    }

    /**
     * reader의 파일을 닫는다. <b>커밋하지 않는다.</b>
     *
     * <p>두 번 불러도 안전하다.
     */
    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        closeSegment();
    }

    // --- 내부 ------------------------------------------------------------------

    /**
     * 지금 들고 있는 블록에서 다음 레코드를 꺼낸다.
     *
     * <p>레코드 CRC가 틀리면 <b>그 레코드만 건너뛰고 블록의 나머지는 계속 읽는다</b>
     * (§6 마지막 단락). 한 건이 깨져도 블록 전체를 버리지 않는다.
     */
    private boolean advanceWithinBlock() {
        while (blockRecordsRead < blockRecordCount && framePos < plainLength) {
            long peek = blockFirstOffset + blockRecordsRead;
            // 읽기 한도를 넘는 레코드는 전달하지 않는다 (§8 읽기 한도). 프레임을 **소비하기 전에** 멈춘다 — 소비한 뒤
            // 멈추면 한도가 늘어난 다음 호출에서 이 레코드를 건너뛴다.
            if (Long.compareUnsigned(peek, nextReadOffset) >= 0
                    && Long.compareUnsigned(peek, limit.nextOffset()) >= 0) {
                return false;
            }
            RecordFrame frame;
            try {
                frame = readRecordFrame(framePos);
            } catch (JournalFormatException e) {
                // payload CRC는 통과했는데 프레이밍이 깨졌다. 블록의 남은 부분을
                // 신뢰할 수 없으므로 버리고 다음 블록으로 간다. 죽지는 않는다.
                LOG.log(
                        Level.WARNING,
                        () ->
                                "블록 프레이밍이 깨졌다. 블록의 나머지를 건너뛴다: 세그먼트 %s, 블록 첫 offset %d: %s"
                                        .formatted(
                                                segment == null ? "-" : segment.ref.segmentPath(),
                                                blockFirstOffset,
                                                e.getMessage()));
                skippedRecords += blockRecordCount - blockRecordsRead;
                blockRecordsRead = blockRecordCount;
                // 버린 레코드도 지나간 것으로 둔다(Go reader와 같다). 그래야 커밋한 위치가 이 블록을 다시 읽게 하지 않는다.
                long end = blockFirstOffset + blockRecordCount;
                if (Long.compareUnsigned(end, nextReadOffset) > 0) {
                    nextReadOffset = end;
                }
                return false;
            }
            long offset = blockFirstOffset + blockRecordsRead;
            blockRecordsRead++;
            framePos = frame.next();

            // 탐색 중이면 목표 offset 전의 레코드를 버린다.
            if (Long.compareUnsigned(offset, nextReadOffset) < 0) {
                continue;
            }
            if (!frame.crcOk()) {
                skippedRecords++;
                long reportedOffset = offset;
                LOG.log(
                        Level.WARNING,
                        () -> "레코드 CRC 불일치. 이 레코드만 건너뛴다: offset %d".formatted(reportedOffset));
                nextReadOffset = offset + 1;
                continue;
            }
            currentOffset = offset;
            currentRecordOffset = frame.bodyOffset();
            currentRecordLength = frame.bodyLength();
            currentEventTimeUs = peekEventTimeUs(plainBuf, frame.bodyOffset(), frame.bodyLength());
            currentDecoded = false;
            hasCurrent = true;
            nextReadOffset = offset + 1;
            return true;
        }
        return false;
    }

    /**
     * 다음 블록을 읽어 {@link #plainBuf}에 푼다.
     *
     * @return 다시 {@link #advanceWithinBlock()}을 해 볼 것이 있으면 {@code true}(새 블록을 읽었거나, 한도가 늘어 지금
     *     블록의 남은 레코드를 읽을 수 있다)
     */
    private boolean loadNextBlock() throws IOException {
        refreshHead();
        if (Long.compareUnsigned(nextReadOffset, limit.nextOffset()) >= 0) {
            return false;
        }
        if (blockRecordsRead < blockRecordCount
                && framePos < plainLength
                && Long.compareUnsigned(blockFirstOffset + blockRecordsRead, limit.nextOffset()) < 0) {
            // 한도에서 멈춰 둔 레코드가 지금 블록에 남아 있고 이제 한도 안이다. 다음 블록으로 가면 그것을 건너뛴다.
            // 한도 안인지까지 보는 이유: 아니면 advanceWithinBlock이 또 멈추고 여기로 돌아와 끝없이 돈다.
            return true;
        }
        if (segment == null && !openSegmentFor(nextReadOffset)) {
            return false;
        }
        while (true) {
            if (segment == null) {
                return false;
            }
            long wanted = readLimitForSegment();
            long limitPos = Math.min(wanted, segment.size);
            boolean tentative = tentative(segment.ref.baseOffset(), blockPos);
            if (blockPos + SegmentFormat.BLOCK_HEADER_LEN > limitPos) {
                if (tentative && wanted > segment.size) {
                    // written은 연 때 잰 파일 크기보다 뒤를 가리킨다. 파일이 그 뒤 자랐다 — 다음 polling에서 다시 연다.
                    return notYetVisible("파일 크기보다 뒤를 가리킨다", blockPos);
                }
                // 이 세그먼트에서 더 읽을 것이 없다. 다음 세그먼트로 넘어간다.
                if (!advanceToNextSegment()) {
                    return false;
                }
                continue;
            }
            SegmentFormat.Marker marker = SegmentFormat.classifyMarker(readWindow(blockPos, 4), 0);
            if (marker != SegmentFormat.Marker.BLOCK) {
                if (tentative && (marker == SegmentFormat.Marker.CORRUPT || writtenSegment())) {
                    // head가 덮지 않는 구간이다. writer가 새로 열기 전의 옛 written이 사라진 블록을 가리킬 수 있으므로
                    // 손상으로 끊지 않는다(§8.2 쓰인 구간의 검증). written이 가리키는 세그먼트 안의 0 영역도 같다 — 거기까지
                    // 쓰였다고 했으니 아직 안 보이는 것이다. 그보다 앞 세그먼트의 0 영역은 그 세그먼트의 끝이다(§8.2 세그먼트 넘김).
                    return notYetVisible("블록 자리가 " + marker, blockPos);
                }
                if (marker == SegmentFormat.Marker.CORRUPT) {
                    // 손상이다. 블록 길이를 모르므로 .idx로 그 블록만 건너뛴다(§6 5번 reader 규칙).
                    if (!skipCorruptBlock(blockPos, null, "블록 자리의 4바이트가 블록이 아니다")) {
                        return false;
                    }
                    continue;
                }
                if (!advanceToNextSegment()) {
                    return false;
                }
                continue;
            }
            long at = blockPos;
            if (readBlockAt(blockPos, limitPos, tentative)) {
                return true;
            }
            if (tentative) {
                return notYetVisible("블록 검사 실패", at);
            }
            // 블록이 손상됐다. 그 블록만 건너뛴다(§6 5번 reader 규칙). 건너뛸 자리를 아직 모르면 기다린다.
            if (!skipCorruptBlock(at, corruptHeader, "블록 검사 실패")) {
                return false;
            }
        }
    }

    /**
     * {@code pos}의 손상 블록을 <b>그 블록만</b> 건너뛴다(§6 5번 reader 규칙, Go {@code onCorruptBlock}과 같다). 순서: 블록 헤더가
     * 온전하면({@code known}) 그 블록의 끝 → {@code .idx}(다시 읽는다)에서 {@code pos} 뒤의 첫 항목 → 닫힌 세그먼트면 꼬리의
     * {@code next_offset} → 다음 세그먼트가 있으면 그 {@code base_offset}. 건너뛴 레코드는 {@link #skippedRecords}로 센다.
     *
     * <p>아무것도 없으면(쓰는 중인 세그먼트의 마지막 블록) 위치를 그대로 두고 {@code false}다 — 다음 polling에서 같은 자리를 다시
     * 본다. writer가 commit하면 {@code .idx}에 뒤 항목이 생기고, writer가 다시 열어 복구했으면 그 자리에 새 블록이 있다. 세그먼트
     * 끝까지 기다리지 않는다: 저조량 현장에서는 256MiB가 찰 때까지 하루 가까이 걸린다.
     *
     * @return 위치를 옮겼으면 {@code true}(이어서 읽는다)
     */
    private boolean skipCorruptBlock(long pos, BlockHeader known, String why) throws IOException {
        if (known != null) {
            long end = SegmentFormat.align(pos + SegmentFormat.BLOCK_HEADER_LEN + known.compressedLen(),
                    segment.header.writeAlignBytes());
            moveOverCorrupt(pos, end, known.nextOffset(), why);
            return true;
        }
        SegmentIndex index = SegmentIndex.readOrNull(segment.ref);
        if (index != null) {
            for (IndexEntry entry : index.entries()) {
                if (Long.compareUnsigned(entry.filePos(), pos) > 0) {
                    moveOverCorrupt(pos, entry.filePos(), entry.firstOffset(), why);
                    return true;
                }
            }
        }
        if (sealedSegment && segmentDataEnd >= 0) {
            moveOverCorrupt(pos, segmentDataEnd, segmentNextOffset, why);
            return true;
        }
        long currentBase = segment.ref.baseOffset();
        for (StreamLayout.SegmentRef ref : layout.listSegments()) {
            if (Long.compareUnsigned(ref.baseOffset(), currentBase) > 0) {
                // 다음 세그먼트로 넘어간다. 건너뛴 수는 advanceToNextSegment(skipTo)가 센다.
                LOG.log(Level.WARNING, () -> "손상된 블록을 건너뛰어 다음 세그먼트로 넘어간다: %s 위치 %d: %s"
                        .formatted(segment.ref.segmentPath(), pos, why));
                advanceToNextSegment();
                return true;
            }
        }
        if (corruptWarnedAt != pos) {
            corruptWarnedAt = pos;
            LOG.log(Level.WARNING, () -> "손상된 블록을 만났다. 건너뛸 자리(.idx의 다음 블록·다음 세그먼트)가 생길 때까지 기다린다: "
                    + "%s 위치 %d: %s".formatted(segment.ref.segmentPath(), pos, why));
        }
        blockPos = pos;
        blockRecordCount = 0;
        blockRecordsRead = 0;
        return false;
    }

    /** 손상 블록을 건너뛰어 {@code to}(파일 위치)·{@code toOffset}(그 자리의 첫 offset)으로 옮기고 건너뛴 수를 센다. */
    private void moveOverCorrupt(long pos, long to, long toOffset, String why) {
        long lost = 0;
        if (Long.compareUnsigned(toOffset, nextReadOffset) > 0) {
            lost = toOffset - nextReadOffset;
            skippedRecords += lost;
        }
        long from = nextReadOffset;
        long counted = lost;
        LOG.log(Level.WARNING, () -> "손상된 블록을 건너뛴다: %s 위치 %d → %d, offset %d..%d (%d건): %s"
                .formatted(segment.ref.segmentPath(), pos, to, from, toOffset, counted, why));
        if (Long.compareUnsigned(toOffset, nextReadOffset) > 0) {
            nextReadOffset = toOffset;
        }
        blockPos = to;
        blockRecordCount = 0;
        blockRecordsRead = 0;
        plainLength = 0;
        framePos = 0;
        corruptWarnedAt = -1;
    }

    /**
     * {@code head}가 덮지 않는 구간의 실패를 "아직 안 보임"으로 처리한다(§8.2). 위치({@link #nextReadOffset})는 옮기지 않고
     * 세그먼트만 닫는다 — 다음 polling에서 {@link #openSegmentFor}가 같은 블록부터 다시 열어 본다. 드문 경우라(장애 뒤의
     * 옛 {@code written}, 찢어진 쓰기) 다시 여는 비용보다 연 때 잰 파일 크기가 낡았을 가능성을 지우는 편이 낫다.
     *
     * @return 언제나 {@code false}(지금은 읽을 것이 없다)
     */
    private boolean notYetVisible(String why, long pos) {
        if (segment != null) {
            Path path = segment.ref.segmentPath();
            LOG.log(Level.DEBUG, () -> "written 구간이 아직 안 보인다(%s): %s 위치 %d. 다음 polling에서 다시 본다"
                    .formatted(why, path, pos));
        }
        closeSegment();
        return false;
    }

    /**
     * {@code segBase} 세그먼트의 {@code pos}가 {@code head}가 덮지 않고 {@code written}만 덮는 구간인지(§8.2). 그 구간의
     * 검사 실패는 손상이 아니라 아직 안 보임이다. 읽기 한도가 {@code head}면 언제나 {@code false}다.
     */
    private boolean tentative(long segBase, long pos) {
        if (limit == head) {
            return false;
        }
        int c = Long.compareUnsigned(segBase, head.segmentBaseOffset());
        return c > 0 || (c == 0 && Long.compareUnsigned(pos, head.dataEnd()) >= 0);
    }

    /** 지금 세그먼트가 읽기 한도({@code written})가 가리키는 세그먼트인지. */
    private boolean writtenSegment() {
        return segment != null && segment.ref.baseOffset() == limit.segmentBaseOffset();
    }

    /**
     * {@code pos}의 블록을 읽어 푼다.
     *
     * <p><b>여기가 압축 폭탄·역직렬화 폭탄 방어선이다.</b> 블록 헤더의 길이 필드를 믿고
     * 할당하지 않는다: 상한과 파일 범위를 먼저 검사한 뒤에만 버퍼를 키운다
     * ({@code docs/coding-rules.md} §3.1).
     *
     * @param tentative {@code head}가 덮지 않는 구간이라 실패가 손상이 아니라 "아직 안 보임"일 수 있다(§8.2). 그러면
     *     경고 대신 디버그로 남긴다 — 장애 뒤 옛 {@code written}이면 매 polling마다 경고가 쌓인다
     * @return 블록을 읽었으면 {@code true}. 손상(또는 아직 안 보임)이면 {@code false}
     */
    private boolean readBlockAt(long pos, long limit, boolean tentative) throws IOException {
        // 이미 경고하고 기다리는 손상 자리는 polling마다 다시 보므로 디버그로 낮춘다(skipCorruptBlock).
        Level level = tentative || pos == corruptWarnedAt ? Level.DEBUG : Level.WARNING;
        corruptHeader = null;
        BlockHeader header;
        try {
            header = BlockHeader.read(readWindow(pos, SegmentFormat.BLOCK_HEADER_LEN), 0, crc);
        } catch (JournalFormatException e) {
            LOG.log(level, () -> "블록 헤더가 손상됐다: %s 위치 %d: %s"
                    .formatted(segment.ref.segmentPath(), pos, e.getMessage()));
            return false;
        }

        long payloadLimit = payloadLimit();
        if (header.compressedLen() > payloadLimit || header.uncompressedLen() > payloadLimit) {
            // 길이가 형식이 허용하는 절대 상한을 넘는다. 이 값으로 버퍼를 잡으면
            // 조작된 헤더 하나로 임의 크기 메모리를 요구할 수 있다.
            LOG.log(level, () ->
                    "블록 길이가 상한을 넘는다. 손상으로 본다: %s 위치 %d compressed=%d uncompressed=%d 상한=%d"
                            .formatted(segment.ref.segmentPath(), pos, header.compressedLen(),
                                    header.uncompressedLen(), payloadLimit));
            return false;
        }
        if (header.recordCount() <= 0) {
            LOG.log(level, () -> "블록 record_count가 0이다. 손상으로 본다: %s 위치 %d"
                    .formatted(segment.ref.segmentPath(), pos));
            return false;
        }
        long payloadStart = pos + SegmentFormat.BLOCK_HEADER_LEN;
        if (payloadStart + header.compressedLen() > limit) {
            // 잘린 꼬리다. 손상과 구분해서 조용히 끊는다 (§6 3번).
            return false;
        }

        int compressedLen = (int) header.compressedLen();
        int uncompressedLen = (int) header.uncompressedLen();
        compressedBuf = ensureCapacity(compressedBuf, compressedLen);
        plainBuf = ensureCapacity(plainBuf, uncompressedLen);

        if (!readFully(ByteBuffer.wrap(compressedBuf, 0, compressedLen), payloadStart)) {
            return false; // 연 뒤 파일이 줄었다(지워지고 다시 만들어졌다). 잘린 꼬리처럼 끊는다
        }

        int gotCrc = SegmentFormat.crc32c(compressedBuf, 0, compressedLen);
        if (gotCrc != header.payloadCrc32c()) {
            LOG.log(level, () ->
                    "블록 payload_crc32c 불일치. 손상으로 본다: %s 위치 %d"
                            .formatted(segment.ref.segmentPath(), pos));
            corruptHeader = header; // 헤더는 온전하다: 이 블록의 끝을 안다
            return false;
        }
        try {
            BlockCodec.decompress(
                    header.compression(), compressedBuf, 0, compressedLen, plainBuf, uncompressedLen);
        } catch (JournalFormatException e) {
            LOG.log(level, () -> "블록 압축 해제 실패. 손상으로 본다: %s 위치 %d: %s"
                    .formatted(segment.ref.segmentPath(), pos, e.getMessage()));
            corruptHeader = header;
            return false;
        }

        blockFirstOffset = header.firstOffset();
        blockRecordCount = (int) header.recordCount();
        blockRecordsRead = 0;
        plainLength = uncompressedLen;
        framePos = 0;
        blockPos = SegmentFormat.align(payloadStart + compressedLen, segment.header.writeAlignBytes());
        return true;
    }

    /**
     * 블록 payload 길이 필드의 절대 상한.
     *
     * <p>블록은 목표 크기만큼 담거나, 목표보다 큰 레코드 하나를 혼자 담는다 (§4.3).
     * 세그먼트 헤더는 CRC로 보호되지만 그래도 형식이 허용하는 상한으로 한 번 더 자른다.
     */
    private long payloadLimit() {
        long fromHeader =
                SegmentFormat.u32(segment.header.blockBytesTarget())
                        + config.maxRecordBytes()
                        + SegmentFormat.RECORD_FRAME_LEN;
        long absolute =
                (long) SegmentFormat.MAX_BLOCK_BYTES
                        + SegmentFormat.DEFAULT_MAX_RECORD_BYTES
                        + SegmentFormat.RECORD_FRAME_LEN;
        return Math.min(fromHeader, absolute);
    }

    /**
     * 이 세그먼트에서 읽어도 되는 끝 위치. sealed면 꼬리까지, 쓰는 중이면 읽기 한도({@code head} 또는 {@code written})까지다.
     */
    private long readLimitForSegment() {
        if (sealedSegment && segmentDataEnd >= 0) {
            return segmentDataEnd;
        }
        if (limit.segmentBaseOffset() == segment.ref.baseOffset()) {
            // 쓰는 중인 세그먼트다. 한도가 보장한 지점까지만 읽는다 (§8, §8.2).
            return limit.dataEnd();
        }
        // sealed인데 꼬리를 못 읽었거나, written이 더 뒤 세그먼트를 가리킨다(끝까지 쓰였다, §8.2 세그먼트 넘김).
        // 파일 전체를 한도로 두고 marker로 끊는다 — 블록을 끝까지 따라간다.
        return segment.size;
    }

    /**
     * 다음 세그먼트로 넘어간다. 없으면 {@code false}.
     *
     * <p>다음에 읽을 offset이 가장 오래된 세그먼트보다 과거면 읽던 사이에 강제 삭제가 추월했다 — 다음 세그먼트로 조용히
     * 넘어가지 않고 범위 초과로 알린다(§3.5 "읽는 도중"). 지우기는 오래된 것부터라 읽던 세그먼트가 남아 있으면 이 조건은
     * 성립하지 않는다.
     */
    private boolean advanceToNextSegment() throws IOException {
        long currentBase = segment.ref.baseOffset();
        closeSegment();
        List<StreamLayout.SegmentRef> segments = layout.listSegments();
        if (!segments.isEmpty() && Long.compareUnsigned(nextReadOffset, segments.get(0).baseOffset()) < 0) {
            outOfRange(nextReadOffset, segments.get(0).baseOffset());
        }
        for (StreamLayout.SegmentRef ref : segments) {
            if (Long.compareUnsigned(ref.baseOffset(), currentBase) > 0) {
                skipTo(ref.baseOffset(), currentBase);
                return openSegmentTentatively(ref);
            }
        }
        return false;
    }

    /**
     * 다음 세그먼트로 넘어가기 전에, 지금 세그먼트에서 읽지 못하고 버린 구간 [{@link #nextReadOffset}, {@code nextBase})를
     * {@link #skippedRecords}로 세고 위치를 옮긴다. 손상 지점에서 세그먼트를 끊었을 때만 0보다 크다(§6 5번) — 온전히 읽고
     * 넘어가면 다음 세그먼트의 {@code base_offset}이 이미 읽은 위치다. Go reader의 {@code skipCutSegment}와 같은 규칙이다.
     */
    private void skipTo(long nextBase, long currentBase) {
        if (Long.compareUnsigned(nextBase, nextReadOffset) <= 0) {
            return;
        }
        long from = nextReadOffset;
        long lost = nextBase - from;
        skippedRecords += lost;
        nextReadOffset = nextBase;
        LOG.log(Level.WARNING, () -> "끊은 세그먼트의 나머지를 버리고 다음 세그먼트로 넘어간다: base %d, offset %d..%d (%d건)"
                .formatted(currentBase, from, nextBase, lost));
    }

    /**
     * {@link #openSegment}과 같지만 {@code head}가 덮지 않는 세그먼트의 헤더 읽기·해석 실패는 "아직 안 보임"으로 본다
     * (§8.2). writer가 막 만든 세그먼트일 수 있다.
     */
    private boolean openSegmentTentatively(StreamLayout.SegmentRef ref) throws IOException {
        try {
            return openSegment(ref);
        } catch (JournalFormatException e) {
            if (!tentative(ref.baseOffset(), 0)) {
                throw e;
            }
            LOG.log(Level.DEBUG, () -> "written 구간의 세그먼트 헤더가 아직 안 보인다: %s: %s"
                    .formatted(ref.segmentPath(), e.getMessage()));
            closeSegment();
            return false;
        }
    }

    /** {@code offset}을 담은 세그먼트를 연다. */
    private boolean openSegmentFor(long offset) throws IOException {
        List<StreamLayout.SegmentRef> segments = layout.listSegments();
        if (segments.isEmpty()) {
            return false;
        }
        if (Long.compareUnsigned(offset, segments.get(0).baseOffset()) < 0) {
            // 강제 삭제가 이 소비자를 추월했다 ({@code streams.md} §3.2, §3.5).
            outOfRange(offset, segments.get(0).baseOffset());
        }
        StreamLayout.SegmentRef chosen = null;
        for (StreamLayout.SegmentRef ref : segments) {
            if (Long.compareUnsigned(ref.baseOffset(), offset) <= 0) {
                chosen = ref;
            } else {
                break;
            }
        }
        if (chosen == null) {
            return false;
        }
        if (!openSegmentTentatively(chosen)) {
            return false;
        }
        // 색인이 있으면 시작 블록을 바로 찾는다 (§5.1).
        SegmentIndex index = SegmentIndex.readOrNull(chosen);
        if (index != null) {
            long filePos = index.findBlockFilePosFor(offset);
            if (filePos >= 0) {
                blockPos = filePos;
            }
        }
        return true;
    }

    /**
     * 세그먼트 하나를 연다. 채널은 {@link #closeSegment}까지 열어 두고 위치 지정 읽기로 읽는다.
     *
     * <p>메모리 맵을 쓰지 않는 이유: 맵은 공개 API로 풀 수 없어 GC가 풀 때까지 남는다. tmpfs에서 지운 세그먼트의 RAM이 그만큼 늦게
     * 돌아와 spill·강제 삭제가 더 돌고, Windows에서는 맵이 남은 파일의 크기를 바꾸지 못한다. 어차피 payload는 압축을 풀려고 힙
     * 버퍼로 복사하므로 맵이 아껴 주던 복사가 없다. 채널은 닫는 즉시 놓인다. 열어 두는 fd는 reader마다 하나다.
     *
     * @return 열었으면 {@code true}. 방금 사라졌으면 {@code false}
     */
    private boolean openSegment(StreamLayout.SegmentRef ref) throws IOException {
        StreamLayout.SegmentRef target = ref;
        FileChannel channel;
        try {
            channel = FileChannel.open(target.segmentPath(), StandardOpenOption.READ);
        } catch (NoSuchFileException e) {
            // 방금 spill되었거나 지워졌다. 같은 base_offset을 다른 위치에서 다시 찾는다 (§2.1).
            StreamLayout.SegmentRef moved = layout.findSegment(target.baseOffset());
            if (moved == null) {
                return false;
            }
            target = moved;
            channel = FileChannel.open(target.segmentPath(), StandardOpenOption.READ);
        }

        SegmentHeader header;
        long size;
        try {
            size = channel.size();
            if (size < SegmentFormat.SEGMENT_HEADER_LEN) {
                throw new JournalFormatException(
                        "세그먼트 %s가 헤더보다 짧다(%d바이트)".formatted(target.segmentPath(), size));
            }
            window.clear();
            if (!readFully(channel, window, 0)) {
                throw new JournalFormatException("세그먼트 %s 헤더를 끝까지 읽지 못했다".formatted(target.segmentPath()));
            }
            header = SegmentHeader.read(window.flip(), 0);
            if (!SegmentFormat.validWriteAlign(header.writeAlignBytes())) {
                throw new JournalFormatException(
                        "세그먼트 %s: write_align_bytes=%d가 유효하지 않다"
                                .formatted(target.segmentPath(), header.writeAlignBytes()));
            }
        } catch (IOException | RuntimeException e) {
            closeQuietly(channel);
            throw e;
        }

        segment = new OpenSegment(target, channel, size, header);
        blockPos = SegmentFormat.SEGMENT_HEADER_LEN;
        blockRecordCount = 0;
        blockRecordsRead = 0;
        plainLength = 0;
        framePos = 0;
        resolveSealed();
        return true;
    }

    /**
     * 꼬리를 찾아 sealed인지 판단한다.
     *
     * <p><b>헤더의 SEALED 비트가 아니라 꼬리 magic으로 판단한다</b> (§4.1). 비트는 꼬리를
     * 쓴 뒤 세우므로 그 사이에 죽으면 0으로 남는다.
     */
    private void resolveSealed() throws IOException {
        sealedSegment = false;
        segmentDataEnd = -1;
        SegmentIndex index = SegmentIndex.readOrNull(segment.ref);
        if (index == null) {
            return;
        }
        long dataEnd = index.dataEnd(segment.header.writeAlignBytes());
        if (dataEnd < 0 || dataEnd + SegmentFormat.SEGMENT_FOOTER_LEN > segment.size) {
            return;
        }
        ByteBuffer at = readWindow(dataEnd, SegmentFormat.SEGMENT_FOOTER_LEN);
        if (SegmentFormat.classifyMarker(at, 0) != SegmentFormat.Marker.SEALED) {
            return;
        }
        try {
            SegmentFooter footer = SegmentFooter.read(at, 0, crc);
            if (footer.dataEnd() == dataEnd) {
                sealedSegment = true;
                segmentDataEnd = dataEnd;
                segmentNextOffset = footer.nextOffset();
            }
        } catch (JournalFormatException e) {
            // 꼬리를 못 읽으면 sealed가 아닌 것으로 다룬다. marker가 끊어 준다.
            LOG.log(Level.DEBUG, () -> "꼬리를 읽을 수 없다: %s: %s"
                    .formatted(segment.ref.segmentPath(), e.getMessage()));
        }
    }

    private void closeSegment() {
        corruptWarnedAt = -1;
        // 채널을 바로 닫는다. 지운 세그먼트의 공간(tmpfs면 RAM)이 이때 돌아온다.
        if (segment != null) {
            closeQuietly(segment.channel);
        }
        segment = null;
        sealedSegment = false;
        segmentDataEnd = -1;
        // 들고 있던 블록도 버린다. 남겨 두면 seek 뒤 다음 next()가 옛 블록의 나머지를 새 위치의 레코드처럼 내준다.
        blockRecordCount = 0;
        blockRecordsRead = 0;
        plainLength = 0;
        framePos = 0;
    }

    private void refreshHead() throws IOException {
        try {
            Optional<Head> read = offsets.readHead();
            if (read.isPresent()) {
                head = read.get();
            }
        } catch (JournalFormatException e) {
            // CRC 불일치나 해석 실패는 오류로 올리지 않는다. **직전에 읽은 값을 유지하고
            // 다음 polling에서 다시 읽는다** (§8). head 하나 때문에 소비를 멈추면 안 된다.
            LOG.log(Level.WARNING, () -> "head를 읽을 수 없다. 직전 값을 유지한다: " + e.getMessage());
        }
        if (config.readLimit() == ReaderConfig.ReadLimit.WRITTEN) {
            refreshWritten();
        }
        // 둘 중 앞선 쪽까지 읽는다. written이 head보다 뒤면(갱신 경쟁, 옛 writer) head를 쓴다 (§8.2 순서).
        limit = written != null && Long.compareUnsigned(written.nextOffset(), head.nextOffset()) > 0 ? written : head;
    }

    /**
     * {@code written}을 다시 읽는다(§8.2). 없으면 {@code head}로 물러서고, 찢어졌거나 못 읽으면 직전 값을 유지한다.
     * 어느 경우도 오류로 올리지 않는다 — 선택적인 위치 하나 때문에 실시간 소비를 멈추면 안 된다.
     */
    private void refreshWritten() {
        try {
            written = offsets.readWritten().orElse(null);
        } catch (IOException e) {
            // 제자리 덮어쓰기라 찢어진 읽기는 일상이다. 경고를 쌓지 않는다.
            LOG.log(Level.DEBUG, () -> "written을 읽을 수 없다. 직전 값을 유지한다: " + e.getMessage());
        }
    }

    /** 이 스트림에 {@code generation} 파일이 어느 자리든 있는지(§9.2 알아채는 법). 깨졌어도 있으면 있다. */
    private boolean generationFileExists() {
        for (Path p : Generation.paths(layout)) {
            if (Files.exists(p)) {
                return true;
            }
        }
        return false;
    }

    /** offset 파일 → 없으면 설정의 시작 위치로 정한다. ERROR면 범위를 바로 확인하고, SKIP이면 첫 {@link #next()}로 미룬다. */
    private void resolveStart() throws IOException {
        Optional<ConsumerOffset> committed = offsets.readConsumer(config.consumer());
        if (committed.isPresent()) {
            this.nextReadOffset = committed.get().committedNextOffset();
        } else {
            this.nextReadOffset =
                    switch (config.start()) {
                        case EARLIEST -> earliestOffset();
                        case LATEST -> limit.nextOffset();
                    };
        }
        if (config.onOutOfRange() == ReaderConfig.OutOfRange.SKIP) {
            // 열 때 던지지 않는다. 알림은 레코드 대신 next()가 넘긴다(§3.5 동작).
            rangeCheckPending = true;
        } else {
            checkOffsetInRange(nextReadOffset);
        }
    }

    /** 미정 상태(§9.2)에서 head가 생겼으면 시작 위치를 정한다. 정했으면 {@code true}. */
    private boolean tryResolveStart() throws IOException {
        Optional<Head> h;
        try {
            h = offsets.readHead();
        } catch (JournalFormatException e) {
            return false; // 다음 polling에서 다시 본다
        }
        if (h.isEmpty()) {
            return false;
        }
        startPending = false;
        refreshHead();
        LOG.log(Level.INFO, () -> "스트림 %s에 head가 생겼다. 소비자 %s의 시작 위치를 정한다"
                .formatted(config.stream(), config.consumer()));
        resolveStart();
        return true;
    }

    /** SKIP 소비자가 열 때·seek 뒤 한 번, 읽기 전에 위치가 아직 있는지 본다. */
    private void checkRangeBeforeRead() throws IOException {
        List<StreamLayout.SegmentRef> segments = layout.listSegments();
        rangeCheckPending = false;
        if (!segments.isEmpty() && Long.compareUnsigned(nextReadOffset, segments.get(0).baseOffset()) < 0) {
            outOfRange(nextReadOffset, segments.get(0).baseOffset());
        }
    }

    /**
     * {@code from}이 이미 지워졌다. ERROR면 위치를 그대로 두고 {@link OffsetOutOfRangeException}을, SKIP이면 위치를
     * {@code to}로 옮긴 <b>뒤</b> {@link JournalGapException}을 던진다(§3.5). 위치를 먼저 옮기므로 같은 구간을 두 번 알리지
     * 않는다. 커밋은 하지 않는다 — 소비자가 구간을 기록한 뒤 커밋한다.
     */
    private void outOfRange(long from, long to) throws IOException {
        if (config.onOutOfRange() != ReaderConfig.OutOfRange.SKIP) {
            throw new OffsetOutOfRangeException(config.consumer(), from, to);
        }
        JournalGap gap = new JournalGap(
                config.stream(),
                config.consumer(),
                Generation.read(layout),
                from,
                to,
                to - from,
                committedLastEventTimeUs(),
                firstEventTimeUs(to),
                nowUs());
        nextReadOffset = to;
        closeSegment();
        hasCurrent = false;
        LOG.log(Level.WARNING, () -> "소비자 %s가 따라잡기 전에 지워진 구간을 건너뛴다: 스트림 %s offset %d..%d (%d건)"
                .formatted(gap.consumer(), gap.stream(), gap.fromOffset(), gap.toOffset(), gap.recordCount()));
        throw new JournalGapException(gap);
    }

    /** 잃은 구간의 {@code from_time_us}: 이 소비자 offset 파일의 {@code last_event_time_us}. 못 읽으면 0(모른다). */
    private long committedLastEventTimeUs() {
        try {
            return offsets.readConsumer(config.consumer()).map(ConsumerOffset::lastEventTimeUs).orElse(0L);
        } catch (IOException e) {
            return 0;
        }
    }

    /**
     * 잃은 구간의 {@code to_time_us}: {@code baseOffset} 세그먼트 첫 블록의 {@code min_event_time_us}. {@code .idx} 첫
     * 항목을 먼저 보고, 없으면 세그먼트의 첫 블록 헤더를 읽는다. 못 읽으면 0(모른다). 근사값이라 실패해도 알림을 막지 않는다.
     */
    private long firstEventTimeUs(long baseOffset) {
        StreamLayout.SegmentRef ref = layout.findSegment(baseOffset);
        if (ref == null) {
            return 0;
        }
        SegmentIndex index = SegmentIndex.readOrNull(ref);
        if (index != null && index.size() > 0) {
            return index.entries().get(0).minEventTimeUs();
        }
        try (FileChannel ch = FileChannel.open(ref.segmentPath(), StandardOpenOption.READ)) {
            ByteBuffer buf = SegmentFormat.littleEndian(ByteBuffer.allocate(SegmentFormat.BLOCK_HEADER_LEN));
            long pos = SegmentFormat.SEGMENT_HEADER_LEN;
            while (buf.hasRemaining()) {
                int n = ch.read(buf, pos);
                if (n < 0) {
                    return 0;
                }
                pos += n;
            }
            return BlockHeader.read(buf.clear(), 0, crc).minEventTimeUs();
        } catch (IOException e) {
            return 0;
        }
    }

    private static long nowUs() {
        Instant now = Instant.now();
        return now.getEpochSecond() * 1_000_000L + now.getNano() / 1000;
    }

    private void requireStartResolved() {
        if (startPending) {
            throw new IllegalStateException("writer가 스트림을 복구하기 전이라 시작 위치가 미정이다(segment-format.md §9.2)");
        }
    }

    private long earliestOffset() throws IOException {
        List<StreamLayout.SegmentRef> segments = layout.listSegments();
        if (segments.isEmpty()) {
            return head.nextOffset();
        }
        return segments.get(0).baseOffset();
    }

    private void checkOffsetInRange(long offset) throws IOException {
        List<StreamLayout.SegmentRef> segments = layout.listSegments();
        if (segments.isEmpty()) {
            return;
        }
        long earliest = segments.get(0).baseOffset();
        if (Long.compareUnsigned(offset, earliest) < 0) {
            throw new OffsetOutOfRangeException(config.consumer(), offset, earliest);
        }
    }

    /**
     * payload의 {@code pos}에서 프레임 하나를 읽는다 (§4.3).
     *
     * <p>검사 순서가 안전의 핵심이다: 프레임 머리 8바이트가 들어오는지 → {@code record_len}이
     * 양수인지 → <b>상한 이내인지</b> → 그 길이가 payload 안에 들어오는지.
     */
    private RecordFrame readRecordFrame(int pos) throws JournalFormatException {
        if (pos < 0 || (long) pos + SegmentFormat.RECORD_FRAME_LEN > plainLength) {
            throw new JournalFormatException(
                    "%d 위치의 프레임 머리가 payload(%d바이트)를 넘는다".formatted(pos, plainLength));
        }
        ByteBuffer buf = ByteBuffer.wrap(plainBuf);
        SegmentFormat.littleEndian(buf);
        long recordLen = SegmentFormat.u32(buf.getInt(pos));
        int wantCrc = buf.getInt(pos + 4);
        if (recordLen == 0) {
            throw new JournalFormatException("%d 위치의 record_len이 0이다(최소 1)".formatted(pos));
        }
        if (recordLen > config.maxRecordBytes()) {
            throw new JournalFormatException(
                    "%d 위치 record_len=%d 상한=%d".formatted(pos, recordLen, config.maxRecordBytes()));
        }
        long end = (long) pos + SegmentFormat.RECORD_FRAME_LEN + recordLen;
        if (end > plainLength) {
            throw new JournalFormatException(
                    "%d 위치의 %d바이트 레코드가 payload(%d바이트)를 넘는다"
                            .formatted(pos, recordLen, plainLength));
        }
        int bodyOffset = pos + SegmentFormat.RECORD_FRAME_LEN;
        int bodyLength = (int) recordLen;
        int gotCrc = SegmentFormat.crc32c(plainBuf, bodyOffset, bodyLength);
        return new RecordFrame(bodyOffset, bodyLength, gotCrc == wantCrc, (int) end);
    }

    /**
     * 직렬화된 {@code JournalRecord}에서 {@code event_time_us}(필드 1)만 읽는다.
     *
     * <p>전체 디코딩을 피하기 위한 것이다. lag을 시간으로 보여주고 시간 필터를 거는
     * <b>정보값</b>이므로 못 찾으면 0을 돌려준다 (§9 "모르면 0"). 손상된 바이트를 만나도
     * 예외를 내지 않는다 — 레코드 자체의 유효성은 {@code record_crc32c}가 판정한다.
     */
    private static long peekEventTimeUs(byte[] buf, int offset, int length) {
        ProtoWire wire = new ProtoWire();
        wire.reset(buf, offset, length);
        try {
            int tag;
            while ((tag = wire.readTag()) != 0) {
                if ((tag >>> 3) == 1 && (tag & 7) == ProtoWire.WIRETYPE_VARINT) {
                    return wire.readVarint();
                }
                wire.skipField(tag);
            }
        } catch (JournalFormatException e) {
            return 0;
        }
        return 0;
    }

    private static byte[] ensureCapacity(byte[] buf, int need) {
        if (buf.length >= need) {
            return buf;
        }
        // 필요한 만큼만 키운다. need는 이미 상한 검사를 통과한 값이다.
        return new byte[need];
    }

    private void requireOpen() {
        if (closed) {
            throw new IllegalStateException("reader가 이미 닫혔다");
        }
    }

    private void requireCurrent() {
        if (!hasCurrent) {
            throw new IllegalStateException("현재 레코드가 없다. next()가 true를 돌려준 뒤에 부른다");
        }
    }

    /**
     * 열어 둔 세그먼트 하나.
     *
     * @param size 연 때 잰 파일 크기. 세그먼트는 사전 할당이라 보통 바뀌지 않는다(바뀌면 다음 polling에서 다시 연다)
     */
    private record OpenSegment(StreamLayout.SegmentRef ref, FileChannel channel, long size, SegmentHeader header) {}

    /**
     * 지금 세그먼트의 {@code pos}부터 {@code len}바이트(최대 64)를 {@link #window}에 읽어 0부터 보이게 돌려준다. 파일 끝을
     * 넘는 부분은 읽지 않으므로 돌려준 버퍼의 {@code limit}이 짧을 수 있다 — 형식 해석기가 범위를 검사한다.
     */
    private ByteBuffer readWindow(long pos, int len) throws IOException {
        window.clear();
        long available = Math.max(0, segment.size - pos);
        window.limit((int) Math.min(len, available));
        readFully(segment.channel, window, pos);
        return window.flip();
    }

    /** {@code dst}가 찰 때까지 지금 세그먼트의 {@code pos}부터 읽는다. 파일 끝에 먼저 닿으면 {@code false}. */
    private boolean readFully(ByteBuffer dst, long pos) throws IOException {
        return readFully(segment.channel, dst, pos);
    }

    private static boolean readFully(FileChannel channel, ByteBuffer dst, long pos) throws IOException {
        long at = pos;
        while (dst.hasRemaining()) {
            int n = channel.read(dst, at);
            if (n < 0) {
                return false;
            }
            at += n;
        }
        return true;
    }

    /** 읽기 전용 채널을 닫는다. 내보낼 버퍼가 없어 닫기 오류가 알려줄 것이 없다(원인 오류를 덮지 않는다). */
    private static void closeQuietly(FileChannel channel) {
        try {
            channel.close();
        } catch (IOException e) {
            LOG.log(Level.DEBUG, () -> "세그먼트 채널 닫기 실패: " + e.getMessage());
        }
    }

    /**
     * 압축 해제된 payload 안 레코드 하나의 위치.
     *
     * @param bodyOffset protobuf 바이트의 시작
     * @param bodyLength protobuf 바이트 수
     * @param crcOk {@code record_crc32c}가 맞았는지. {@code false}는 오류가 아니라 그 레코드만
     *     건너뛰라는 뜻이다 (§6)
     * @param next 이 레코드 다음 payload 인덱스
     */
    private record RecordFrame(int bodyOffset, int bodyLength, boolean crcOk, int next) {}

    /**
     * 이 reader가 읽는 스트림의 세대 ID(segment-format.md §8.1)를 디스크에서 읽는다. 없거나 깨졌으면 빈 값이다. 시작 위치가 미정이면(§9.2) 파일이 있어도 빈 값이다 — 런너는
     * 세대를 모르는 채로 저장소에 넘기지 않는다. 열 때 읽지 않는 이유: 세대 파일이 없는 옛 Journal도 reader로는 그대로 읽을 수
     * 있어야 한다.
     */
    public java.util.Optional<Generation> generation() {
        if (startPending) {
            // writer가 새 세대로 바꾸기 전의 값을 읽으면 새 레코드를 옛 세대로 저장한다(§9.2 세대).
            return java.util.Optional.empty();
        }
        return Generation.read(layout);
    }
}
