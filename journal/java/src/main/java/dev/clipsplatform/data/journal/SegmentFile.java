package dev.clipsplatform.data.journal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.zip.CRC32C;

/**
 * 쓰고 있는(또는 막 닫은) 세그먼트 하나: 생성(사전 할당), 블록 추가, seal
 * ({@code spec/journal/segment-format.md} §4, §4.5). Go {@code segmentfile.go}의 번역이다.
 *
 * <p>동시성 보호가 없다. 소유자인 {@link JournalWriter}가 자기 잠금 안에서만 쓴다.
 */
final class SegmentFile {

    final Path path;
    private final FileChannel channel;
    private final CRC32C crc = new CRC32C();

    final long baseOffset;
    final int writeAlignBytes;
    final long fileSizeTarget;

    /** 인코딩된 헤더. seal의 마지막 단계가 SEALED 비트만 바꿔 다시 쓴다. */
    private final byte[] headerBytes = new byte[SegmentFormat.SEGMENT_HEADER_LEN];

    private final byte[] footerBytes = new byte[SegmentFormat.SEGMENT_FOOTER_LEN];

    /** 다음 블록을 쓸 위치. 사전 할당 때문에 파일 크기로는 데이터 끝을 알 수 없다 (§4). */
    long dataEnd;

    long nextOffset;
    int blockCount;
    long minEventTimeUs = Long.MAX_VALUE;
    long maxEventTimeUs = Long.MIN_VALUE;
    boolean sealed;

    private SegmentFile(Path path, FileChannel channel, long baseOffset, int writeAlignBytes, long fileSizeTarget) {
        this.path = path;
        this.channel = channel;
        this.baseOffset = baseOffset;
        this.writeAlignBytes = writeAlignBytes;
        this.fileSizeTarget = fileSizeTarget;
    }

    /**
     * 세그먼트를 새로 만든다: 생성(CREATE_NEW) → 사전 할당 → 헤더 → datasync → 디렉터리 fsync.
     *
     * <p>CREATE_NEW인 이유: 같은 base_offset을 덮어쓰는 것은 writer가 둘 돌거나 복구가 잘못된 경우뿐이고,
     * 조용히 덮어쓰면 데이터를 잃는다.
     *
     * <p><b>사전 할당:</b> Java에는 {@code fallocate}가 없다(FFM은 바이트코드 release 21에서 preview다).
     * 마지막 바이트를 써서 크기만 늘린다({@code ftruncate}와 같은 희소 파일). Go writer가 Linux가 아닌 OS에서
     * 쓰는 길과 같다. 구멍을 읽으면 0이므로 "쓰지 않은 영역은 0"을 그대로 만족한다. 다만 쓰는 중에 ENOSPC를
     * 만날 수 있고, 그때는 쓰기가 실패한다(조용히 버리지 않는다). 차이는 C4 결과 절에 적었다.
     */
    static SegmentFile create(
            Path path,
            int blockBytesTarget,
            long baseOffset,
            long createdTimeUs,
            int compressionDefault,
            int writeAlignBytes,
            long fileSizeTarget)
            throws IOException {
        FileChannel channel;
        try {
            channel = DurableFiles.open(
                    path, Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.READ, StandardOpenOption.WRITE));
        } catch (IOException e) {
            throw new IOException("세그먼트 %s 생성 실패: %s".formatted(path, e.getMessage()), e);
        }
        SegmentFile seg = new SegmentFile(path, channel, baseOffset, writeAlignBytes, fileSizeTarget);
        seg.dataEnd = SegmentFormat.SEGMENT_HEADER_LEN;
        seg.nextOffset = baseOffset;
        try {
            DurableFiles.writeFully(channel, ByteBuffer.wrap(new byte[1]), fileSizeTarget - 1);
            FormatEncoder.segmentHeader(seg.headerBytes, blockBytesTarget, baseOffset, createdTimeUs,
                    compressionDefault, 0, writeAlignBytes, fileSizeTarget, seg.crc);
            DurableFiles.writeFully(channel, ByteBuffer.wrap(seg.headerBytes), 0);
            DurableFiles.datasync(channel);
            DurableFiles.syncDir(DurableFiles.parentOf(path));
        } catch (IOException e) {
            // 반쯤 만든 세그먼트를 남기지 않는다. 남으면 다음 복구가 유령 세그먼트로 읽는다.
            // 치우다 난 오류로 원인을 덮지 않는다. 지우지 못해 남아도 헤더가 없으면 복구가 거절한다.
            try {
                channel.close();
                Files.deleteIfExists(path);
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw new IOException("세그먼트 %s 만들기 실패: %s".formatted(path, e.getMessage()), e);
        }
        return seg;
    }

    /**
     * 복구된 위치에서 이어 쓰기 위해 기존 세그먼트를 연다. 파일을 줄이지 않는다(§6 4번).
     *
     * <p>이어 쓰기 전에 {@code validEnd}부터 정렬된 다음 블록 자리(+ 블록 헤더 56B)까지를 0으로 덮어쓴다.
     * 거기 남은 쓰레기가 나중에 {@code BLK1}처럼 보이면 복구가 없는 블록을 읽는다.
     */
    static SegmentFile openForAppend(Path path, SegmentScanner.Scan scan) throws IOException {
        FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE);
        SegmentHeader h = scan.header;
        SegmentFile seg = new SegmentFile(path, channel, h.baseOffset(), h.writeAlignBytes(), h.fileSizeTarget());
        seg.dataEnd = scan.validEnd;
        seg.nextOffset = scan.nextOffset;
        seg.blockCount = scan.blockCount;
        if (scan.blockCount > 0) {
            seg.minEventTimeUs = scan.minEventTimeUs;
            seg.maxEventTimeUs = scan.maxEventTimeUs;
        }
        try {
            FormatEncoder.segmentHeader(seg.headerBytes, h.blockBytesTarget(), h.baseOffset(), h.createdTimeUs(),
                    h.compressionDefault(), h.segmentFlags(), h.writeAlignBytes(), h.fileSizeTarget(), seg.crc);
            seg.zeroResumeGap();
        } catch (IOException e) {
            // 기존 파일이므로 지우지 않는다. 이미 지속된 블록이 들어 있다.
            try {
                channel.close();
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
        return seg;
    }

    private void zeroResumeGap() throws IOException {
        long gapEnd = SegmentFormat.align(dataEnd, writeAlignBytes) + SegmentFormat.BLOCK_HEADER_LEN;
        gapEnd = Math.min(gapEnd, fileSizeTarget);
        if (gapEnd <= dataEnd) {
            return;
        }
        try {
            DurableFiles.writeFully(channel, ByteBuffer.wrap(new byte[(int) (gapEnd - dataEnd)]), dataEnd);
            DurableFiles.datasync(channel);
        } catch (IOException e) {
            throw new IOException("세그먼트 %s 이어쓰기 틈(%d~%d) 0 채우기 실패: %s"
                    .formatted(path, dataEnd, gapEnd, e.getMessage()), e);
        }
    }

    /** payload가 {@code compressedLen}바이트인 블록을 쓴 뒤의 {@code dataEnd}(패딩 포함, §4.2). */
    long frameEnd(int compressedLen) {
        return SegmentFormat.align(dataEnd + SegmentFormat.BLOCK_HEADER_LEN + compressedLen, writeAlignBytes);
    }

    /** 블록과 그 뒤의 꼬리까지 들어가는지. 꼬리 자리를 비워 두지 않으면 seal을 못 한다. */
    boolean hasRoomFor(int compressedLen) {
        return frameEnd(compressedLen) + SegmentFormat.SEGMENT_FOOTER_LEN <= fileSizeTarget;
    }

    /**
     * 블록 하나(헤더 + payload + 패딩)를 <b>한 번의 위치 쓰기</b>로 {@code dataEnd}에 쓴다. 정렬된 크기의
     * 한 번 쓰기여야 RAID 5의 read-modify-write 패널티를 피한다 (docs/architecture.md §4.3).
     *
     * <p>여기서 sync하지 않는다. group commit이 묶어서 처리한다.
     */
    void writeFrame(ByteBuffer frame, long blockNextOffset, long blockMinEventUs, long blockMaxEventUs)
            throws IOException {
        int len = frame.remaining();
        try {
            DurableFiles.writeFully(channel, frame, dataEnd);
        } catch (IOException e) {
            throw new IOException("세그먼트 %s 블록 쓰기(위치 %d, %d바이트) 실패: %s"
                    .formatted(path, dataEnd, len, e.getMessage()), e);
        }
        dataEnd += len;
        blockCount++;
        nextOffset = blockNextOffset;
        minEventTimeUs = Math.min(minEventTimeUs, blockMinEventUs);
        maxEventTimeUs = Math.max(maxEventTimeUs, blockMaxEventUs);
    }

    /** 지금까지 쓴 블록을 지속시킨다(fdatasync). */
    void sync() throws IOException {
        try {
            DurableFiles.datasync(channel);
        } catch (IOException e) {
            throw new IOException("세그먼트 %s sync 실패: %s".formatted(path, e.getMessage()), e);
        }
    }

    /**
     * seal한다. 순서는 명세가 못 박았다 (§4.5): 마지막 블록 fdatasync → 꼬리 → fdatasync → 헤더 SEALED
     * 비트 → fdatasync. 어느 지점에서 죽어도 꼬리 magic으로 상태를 판단할 수 있다.
     */
    void seal(long sealedTimeUs) throws IOException {
        if (sealed) {
            return;
        }
        if (blockCount == 0) {
            // 빈 세그먼트는 꼬리의 min/max가 정의되지 않는다. writer는 빈 세그먼트를 닫지 않는다.
            throw new IllegalStateException("세그먼트 %s: 블록이 없는 세그먼트는 seal하지 않는다".formatted(path));
        }
        sync();
        FormatEncoder.segmentFooter(footerBytes, blockCount, nextOffset, minEventTimeUs, maxEventTimeUs,
                dataEnd, sealedTimeUs, crc);
        try {
            DurableFiles.writeFully(channel, ByteBuffer.wrap(footerBytes), dataEnd);
        } catch (IOException e) {
            throw new IOException("세그먼트 %s 꼬리 쓰기(위치 %d) 실패: %s".formatted(path, dataEnd, e.getMessage()), e);
        }
        sync();
        FormatEncoder.setSealedBit(headerBytes, crc);
        try {
            DurableFiles.writeFully(channel, ByteBuffer.wrap(headerBytes), 0);
        } catch (IOException e) {
            throw new IOException("세그먼트 %s 헤더 갱신 실패: %s".formatted(path, e.getMessage()), e);
        }
        sync();
        sealed = true;
    }

    /** 닫는다. sync하지 않으므로 호출자가 먼저 commit한다. 쓰기 경로라 close 오류를 올린다. */
    void close() throws IOException {
        try {
            channel.close();
        } catch (IOException e) {
            throw new IOException("세그먼트 %s 닫기 실패: %s".formatted(path, e.getMessage()), e);
        }
    }
}
