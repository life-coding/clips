package dev.clipsplatform.data.journal;

import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32C;

/**
 * 세그먼트 스캔과 writer 시작 시 복구 ({@code spec/journal/segment-format.md} §6).
 * Go {@code journal/go/recovery.go}의 Java 번역이고 판정 규칙이 같다.
 *
 * <p>목표: <b>마지막으로 온전히 기록된 지점까지 복구하고 잘린 꼬리를 버린다.</b> 세그먼트 파일이
 * 손상·조작되었다고 가정하고 읽는다. 헤더의 길이 필드로 <b>바로 할당하지 않고</b> 상한을 먼저 본다
 * ({@code docs/coding-rules.md} §3.1).
 *
 * <p>스레드 안전하지 않다. 스캔은 writer를 여는 스레드 하나에서만 돈다.
 */
final class SegmentScanner {

    /**
     * 손상 지점 뒤에서 버려지는 양을 셀 때 조사할 정렬 위치 최대 개수. 손상된 파일이 루프 횟수를 정하게
     * 두지 않는다(Go {@code maxCorruptProbePositions}와 같은 값).
     */
    static final int MAX_CORRUPT_PROBE_POSITIONS = 1024;

    /** 한 위치에서 만난 것. 읽기 쪽 {@link SegmentFormat.Marker}와 같다. */
    enum EndMarker {
        BLOCK,
        SEALED,
        ZERO,
        CORRUPT
    }

    /** 세그먼트 하나를 앞에서부터 따라간 결과. Go {@code segmentScan}. */
    static final class Scan {
        SegmentHeader header;
        /** 마지막으로 통과한 블록 뒤, 즉 <b>논리적 끝</b>. writer는 여기부터 이어 쓴다 (§6 4번). */
        long validEnd;
        long nextOffset;
        int blockCount;
        long minEventTimeUs = Long.MAX_VALUE;
        long maxEventTimeUs = Long.MIN_VALUE;
        /** 색인 재생성용 항목 (§6 6번). */
        List<IndexEntry> entries = new ArrayList<>();
        /** 온전한 꼬리를 만났는지. SEALED 비트가 아니라 꼬리 magic이 기준이다 (§4.1). */
        boolean sealed;
        boolean corrupt;
        String corruptReason = "";
        long corruptPos;
        long discardedBytes;
        long discardedBlocks;
        /** <b>최소값</b>이다. 조사 범위를 끊으므로 실제로는 더 많을 수 있다. */
        long discardedRecords;
    }

    /** 스캔의 상한과 깊이. Go {@code scanOptions}. */
    record Options(int maxRecordBytes, boolean verifyFraming, boolean verifyRecordCrc) {}

    /** 스트림 하나를 복구한 결과. Go {@code streamRecovery}. */
    static final class StreamRecovery {
        List<StreamLayout.SegmentRef> segments = List.of();
        /** 이어 쓸 세그먼트의 스캔. sealed이거나 세그먼트가 없으면 {@code null}. */
        Scan active;
        StreamLayout.SegmentRef activeRef;
        long nextOffset;
        /** {@code .seg}로 맞춘 색인. base_offset → 항목들. */
        Map<Long, List<IndexEntry>> indexes = new HashMap<>();
    }

    /** 경고만 받는 좁은 인터페이스. 테스트에서 세기 쉽게 한다. */
    interface Warner {
        void warn(String message);
    }

    private final Options options;
    private final CRC32C crc = new CRC32C();
    private final ByteBuffer headerBuf = SegmentFormat.littleEndian(ByteBuffer.allocate(SegmentFormat.BLOCK_HEADER_LEN));
    private final ByteBuffer footerBuf =
            SegmentFormat.littleEndian(ByteBuffer.allocate(SegmentFormat.SEGMENT_FOOTER_LEN));
    private final ByteBuffer segHeaderBuf =
            SegmentFormat.littleEndian(ByteBuffer.allocate(SegmentFormat.SEGMENT_HEADER_LEN));
    private byte[] payloadBuf = new byte[0];
    private byte[] plainBuf = new byte[0];

    SegmentScanner(Options options) {
        this.options = options;
    }

    /**
     * 시작할 때 스트림 전체를 복구한다 (§6 1~6번). head·소비자 offset 되돌리기(7번)는 writer가 한다.
     *
     * @throws IOException 파일을 읽을 수 없거나 세그먼트 헤더가 깨졌을 때. 블록 영역의 손상은 오류가 아니다
     */
    StreamRecovery recoverStream(StreamLayout layout, Warner warner) throws IOException {
        StreamRecovery recovery = new StreamRecovery();
        recovery.segments = layout.listSegments();
        List<StreamLayout.SegmentRef> segments = recovery.segments;
        if (segments.isEmpty()) {
            return recovery;
        }
        for (int i = 0; i < segments.size(); i++) {
            StreamLayout.SegmentRef ref = segments.get(i);
            boolean isLast = i == segments.size() - 1;
            Scan scan = scanFile(ref, isLast);
            if (scan.corrupt) {
                // 꼬리를 잘라 버린다. 조용히 넘기면 유실을 아무도 모른다 (§6 5번).
                warner.warn(("세그먼트의 손상된 꼬리를 잘라낸다 segment=%s reason=%s corrupt_pos=%d valid_end=%d "
                                + "next_offset=%d discarded_bytes=%d discarded_blocks_at_least=%d "
                                + "discarded_records_at_least=%d")
                        .formatted(ref.segmentPath(), scan.corruptReason, scan.corruptPos, scan.validEnd,
                                scan.nextOffset, scan.discardedBytes, scan.discardedBlocks,
                                scan.discardedRecords));
            }
            recovery.nextOffset = scan.nextOffset;
            recovery.indexes.put(ref.baseOffset(), loadOrRebuildIndex(ref, scan, warner));
            if (isLast && !scan.sealed) {
                recovery.active = scan;
                recovery.activeRef = ref;
            }
        }
        return recovery;
    }

    /**
     * 세그먼트 하나를 열어 스캔한다. 마지막이 아니면 꼬리만 확인해 전체 스캔을 건너뛴다 (§6 2번).
     */
    Scan scanFile(StreamLayout.SegmentRef ref, boolean isLast) throws IOException {
        try (FileChannel file = FileChannel.open(ref.segmentPath(), StandardOpenOption.READ)) {
            if (!isLast) {
                Scan quick = quickFooterScan(file, ref);
                if (quick != null) {
                    return quick;
                }
            }
            return scan(file, ref.segmentPath(), ref.baseOffset());
        } catch (IOException e) {
            throw new IOException("세그먼트 %s 스캔 실패: %s".formatted(ref.segmentPath(), e.getMessage()), e);
        }
    }

    /**
     * {@code .seg}를 앞에서부터 따라가며 논리적 끝을 찾는다 (§6 3번).
     *
     * @param nameBase 파일 이름의 {@code base_offset}. 헤더와 다르면 거부한다 — 이어 쓸 offset을 정할 수 없다(§6 3번)
     * @throws IOException 읽기 실패, 세그먼트 헤더 손상, 헤더 {@code base_offset}이 파일 이름과 다름. 블록 손상은
     *     {@link Scan#corrupt}로 보고한다
     */
    Scan scan(FileChannel file, Path path, long nameBase) throws IOException {
        long fileSize = file.size();
        segHeaderBuf.clear();
        readFully(file, segHeaderBuf, 0);
        Scan scan = new Scan();
        scan.header = SegmentHeader.read(segHeaderBuf, 0);
        if (!SegmentFormat.validWriteAlign(scan.header.writeAlignBytes())) {
            throw new JournalFormatException(
                    "세그먼트 %s: write_align_bytes=%d가 유효하지 않다".formatted(path, scan.header.writeAlignBytes()));
        }
        if (scan.header.baseOffset() != nameBase) {
            throw new JournalFormatException("세그먼트 %s: 헤더 base_offset %s가 파일 이름의 %s와 다르다".formatted(
                    path, Long.toUnsignedString(scan.header.baseOffset()), Long.toUnsignedString(nameBase)));
        }
        scan.nextOffset = scan.header.baseOffset();
        scan.validEnd = SegmentFormat.SEGMENT_HEADER_LEN;

        long payloadLimit = payloadLimit(scan.header);
        int align = scan.header.writeAlignBytes();

        long pos = SegmentFormat.SEGMENT_HEADER_LEN;
        while (true) {
            Step step = at(file, fileSize, pos, align, payloadLimit);
            if (step.marker == EndMarker.BLOCK && step.header.firstOffset() != scan.nextOffset) {
                // 블록 자체는 온전한데 offset이 이어지지 않는다. 꼬리를 잘라 이어 쓴 뒤 다시 죽으면 잘라낸 뒤의 옛 블록이 다시
                // 보일 수 있다. 받아들이면 offset이 겹치거나 빈다 — 손상으로 보고 여기서 끊는다(§6 3번).
                step = Step.corrupt("위치 %d 블록의 first_offset %s가 기대한 %s와 이어지지 않는다".formatted(pos,
                        Long.toUnsignedString(step.header.firstOffset()), Long.toUnsignedString(scan.nextOffset)));
            }
            if (step.marker != EndMarker.BLOCK) {
                if (step.marker == EndMarker.SEALED) {
                    scan.sealed = true;
                } else if (step.marker == EndMarker.CORRUPT) {
                    scan.corrupt = true;
                    scan.corruptReason = step.reason;
                    scan.corruptPos = pos;
                }
                break;
            }
            BlockHeader h = step.header;
            scan.entries.add(new IndexEntry(h.firstOffset(), pos, h.minEventTimeUs(), h.maxEventTimeUs(),
                    h.recordCount(), h.compressedLen()));
            scan.blockCount++;
            scan.nextOffset = h.nextOffset();
            scan.minEventTimeUs = Math.min(scan.minEventTimeUs, h.minEventTimeUs());
            scan.maxEventTimeUs = Math.max(scan.maxEventTimeUs, h.maxEventTimeUs());
            pos = step.next;
            scan.validEnd = pos;
        }
        if (scan.corrupt) {
            measureDiscarded(scan, file, fileSize, align, payloadLimit);
        }
        if (scan.blockCount == 0) {
            // 빈 세그먼트다. 센티넬을 0으로 돌려놔야 꼬리에 MAX가 들어가지 않는다.
            scan.minEventTimeUs = 0;
            scan.maxEventTimeUs = 0;
        }
        return scan;
    }

    /**
     * 압축 해제 상한. 블록은 목표 크기만큼 담거나 목표보다 큰 레코드 하나를 혼자 담는다(§4.3). 형식이
     * 허용하는 절대 상한으로 한 번 더 자른다 — 압축 폭탄 방어선이다.
     */
    private long payloadLimit(SegmentHeader header) {
        long limit = SegmentFormat.u32(header.blockBytesTarget()) + options.maxRecordBytes()
                + SegmentFormat.RECORD_FRAME_LEN;
        long absoluteMax = (long) SegmentFormat.MAX_BLOCK_BYTES + SegmentFormat.DEFAULT_MAX_RECORD_BYTES
                + SegmentFormat.RECORD_FRAME_LEN;
        return Math.min(limit, absoluteMax);
    }

    /** 손상 지점 뒤에 무엇이 버려지는지 센다(경고용). 조사 범위를 끊으므로 레코드 수는 최소값이다. */
    private void measureDiscarded(Scan scan, FileChannel file, long fileSize, int align, long payloadLimit) {
        scan.discardedBytes = fileSize - scan.validEnd;
        long pos = scan.validEnd;
        for (int probes = 0; probes < MAX_CORRUPT_PROBE_POSITIONS; probes++) {
            Step step;
            try {
                step = at(file, fileSize, pos, align, payloadLimit);
            } catch (IOException e) {
                return; // 읽기 실패. 세어 본 것까지만 보고한다.
            }
            switch (step.marker) {
                case BLOCK -> {
                    scan.discardedBlocks++;
                    scan.discardedRecords += step.header.recordCount();
                    pos = step.next;
                }
                case SEALED, ZERO -> {
                    return;
                }
                case CORRUPT -> {
                    // 정렬 단위만큼 밀어 다음 자리를 본다. 찢어진 쓰기 하나를 건너뛰는 용도다.
                    pos = SegmentFormat.align(pos + 1, align);
                    if (pos >= fileSize) {
                        return;
                    }
                }
            }
        }
    }

    /** 한 위치에서 무엇을 만났는지. */
    private record Step(EndMarker marker, BlockHeader header, long next, String reason) {
        static Step of(EndMarker marker) {
            return new Step(marker, null, 0, "");
        }

        static Step corrupt(String reason) {
            return new Step(EndMarker.CORRUPT, null, 0, reason);
        }
    }

    /** {@code pos}를 분류한다. 예외는 <b>읽기 실패일 때만</b>이고 형식 위반은 CORRUPT다. */
    private Step at(FileChannel file, long fileSize, long pos, int align, long payloadLimit) throws IOException {
        if (pos < 0 || pos >= fileSize) {
            return Step.of(EndMarker.ZERO);
        }
        long remaining = fileSize - pos;
        int readLen = (int) Math.min(SegmentFormat.BLOCK_HEADER_LEN, remaining);
        headerBuf.clear().limit(readLen);
        readFully(file, headerBuf, pos);
        switch (SegmentFormat.classifyMarker(headerBuf, 0)) {
            case ZERO -> {
                return Step.of(EndMarker.ZERO);
            }
            case SEALED -> {
                return readFooter(file, pos, remaining);
            }
            case CORRUPT -> {
                return Step.corrupt("위치 %d의 4바이트가 BLK1·SGE1·0 중 어느 것도 아니다(%08x)"
                        .formatted(pos, Integer.reverseBytes(headerBuf.getInt(0))));
            }
            default -> {
                return readBlock(file, pos, remaining, readLen, align, payloadLimit);
            }
        }
    }

    private Step readFooter(FileChannel file, long pos, long remaining) throws IOException {
        if (remaining < SegmentFormat.SEGMENT_FOOTER_LEN) {
            return Step.corrupt("위치 %d의 꼬리가 %d바이트만 남아 잘렸다".formatted(pos, remaining));
        }
        footerBuf.clear();
        readFully(file, footerBuf, pos);
        try {
            SegmentFooter.read(footerBuf, 0, crc); // magic·CRC 검사. 값은 복구에 쓰지 않는다
            return Step.of(EndMarker.SEALED);
        } catch (JournalFormatException e) {
            return Step.corrupt("위치 %d의 꼬리 해석 실패: %s".formatted(pos, e.getMessage()));
        }
    }

    /** 블록 하나를 검사한다. 검사 순서(길이 → 범위 → CRC → 프레이밍)가 안전의 핵심이다. */
    private Step readBlock(FileChannel file, long pos, long remaining, int readLen, int align, long payloadLimit)
            throws IOException {
        if (readLen < SegmentFormat.BLOCK_HEADER_LEN) {
            return Step.corrupt("위치 %d의 블록 헤더가 %d바이트만 남아 잘렸다".formatted(pos, readLen));
        }
        BlockHeader header;
        try {
            header = BlockHeader.read(headerBuf, 0, crc);
        } catch (JournalFormatException e) {
            return Step.corrupt("위치 %d의 블록 헤더: %s".formatted(pos, e.getMessage()));
        }
        if (header.recordCount() == 0) {
            return Step.corrupt("위치 %d의 record_count가 0이다(최소 1)".formatted(pos));
        }
        long compressedLen = header.compressedLen();
        long uncompressedLen = header.uncompressedLen();
        if (compressedLen <= 0 || uncompressedLen <= 0) {
            return Step.corrupt("위치 %d의 길이가 0 이하다(compressed=%d uncompressed=%d)"
                    .formatted(pos, compressedLen, uncompressedLen));
        }
        if (uncompressedLen > payloadLimit) {
            return Step.corrupt("위치 %d의 uncompressed_len=%d이 상한 %d을 넘는다"
                    .formatted(pos, uncompressedLen, payloadLimit));
        }
        if (compressedLen > payloadLimit) {
            return Step.corrupt("위치 %d의 compressed_len=%d이 상한 %d을 넘는다"
                    .formatted(pos, compressedLen, payloadLimit));
        }
        if (SegmentFormat.BLOCK_HEADER_LEN + compressedLen > remaining) {
            return Step.corrupt("위치 %d의 블록이 파일 끝을 넘는다(필요 %d, 남음 %d)"
                    .formatted(pos, SegmentFormat.BLOCK_HEADER_LEN + compressedLen, remaining));
        }

        // 위에서 상한 이내임을 확인했다. 그래서 이 할당은 상한이 걸린 안전한 할당이다.
        int clen = (int) compressedLen;
        if (payloadBuf.length < clen) {
            payloadBuf = new byte[clen];
        }
        readFully(file, ByteBuffer.wrap(payloadBuf, 0, clen), pos + SegmentFormat.BLOCK_HEADER_LEN);
        int got = FormatEncoder.crc(payloadBuf, 0, clen, crc);
        if (got != header.payloadCrc32c()) {
            return Step.corrupt("위치 %d의 payload_crc32c 불일치(기대 0x%08x, 실제 0x%08x)"
                    .formatted(pos, header.payloadCrc32c(), got));
        }
        if (options.verifyFraming()) {
            String reason = verifyFraming(pos, clen, header, (int) uncompressedLen);
            if (reason != null) {
                return Step.corrupt(reason);
            }
        }
        long next = SegmentFormat.align(pos + SegmentFormat.BLOCK_HEADER_LEN + compressedLen, align);
        return new Step(EndMarker.BLOCK, header, next, "");
    }

    /** payload를 풀어 레코드 프레이밍과 {@code record_count}를 확인한다. 문제가 없으면 {@code null}. */
    private String verifyFraming(long pos, int compressedLen, BlockHeader header, int uncompressedLen) {
        if (plainBuf.length < uncompressedLen) {
            plainBuf = new byte[uncompressedLen];
        }
        try {
            BlockCodec.decompress(header.compression(), payloadBuf, 0, compressedLen, plainBuf, uncompressedLen);
        } catch (JournalFormatException e) {
            return "위치 %d의 블록 압축 해제 실패: %s".formatted(pos, e.getMessage());
        }
        int framePos = 0;
        long seen = 0;
        int maxRecord = options.maxRecordBytes();
        while (framePos < uncompressedLen) {
            if ((long) framePos + SegmentFormat.RECORD_FRAME_LEN > uncompressedLen) {
                return "위치 %d의 블록 프레이밍: %d 위치의 프레임 머리가 payload(%d바이트)를 넘는다"
                        .formatted(pos, framePos, uncompressedLen);
            }
            long recordLen = SegmentFormat.u32(LittleEndian.getInt(plainBuf, framePos));
            int wantCrc = LittleEndian.getInt(plainBuf, framePos + 4);
            if (recordLen == 0) {
                return "위치 %d의 블록 프레이밍: %d 위치의 record_len이 0이다(최소 1)".formatted(pos, framePos);
            }
            if (recordLen > maxRecord) {
                return "위치 %d의 블록 프레이밍: %d 위치 record_len=%d 상한=%d"
                        .formatted(pos, framePos, recordLen, maxRecord);
            }
            long end = framePos + SegmentFormat.RECORD_FRAME_LEN + recordLen;
            if (end > uncompressedLen) {
                return "위치 %d의 블록 프레이밍: %d 위치의 %d바이트 레코드가 payload(%d바이트)를 넘는다"
                        .formatted(pos, framePos, recordLen, uncompressedLen);
            }
            if (options.verifyRecordCrc()
                    && FormatEncoder.crc(plainBuf, framePos + SegmentFormat.RECORD_FRAME_LEN, (int) recordLen, crc)
                            != wantCrc) {
                return "위치 %d의 블록: offset %d 레코드의 record_crc32c 불일치"
                        .formatted(pos, header.firstOffset() + seen);
            }
            seen++;
            framePos = (int) end;
            // record_count보다 많으면 즉시 끊는다. 외부 입력이 루프 횟수를 정하게 두지 않는다.
            if (seen > header.recordCount()) {
                break;
            }
        }
        if (seen != header.recordCount() || framePos != uncompressedLen) {
            return "위치 %d의 블록: 레코드 %d건을 읽었으나 record_count=%d, payload %d/%d바이트 소비"
                    .formatted(pos, seen, header.recordCount(), framePos, uncompressedLen);
        }
        return null;
    }

    /**
     * {@code .idx}가 가리키는 자리에서 꼬리를 찾아 전체 스캔을 건너뛴다. 하나라도 어긋나면 {@code null}을
     * 돌려 전체 스캔으로 내린다.
     */
    private Scan quickFooterScan(FileChannel file, StreamLayout.SegmentRef ref) {
        try {
            segHeaderBuf.clear();
            readFully(file, segHeaderBuf, 0);
            SegmentHeader header = SegmentHeader.read(segHeaderBuf, 0);
            if (!SegmentFormat.validWriteAlign(header.writeAlignBytes())) {
                return null;
            }
            SegmentIndex index = SegmentIndex.readOrNull(ref);
            if (index == null || index.size() == 0) {
                return null;
            }
            long dataEnd = index.dataEnd(header.writeAlignBytes());
            footerBuf.clear();
            readFully(file, footerBuf, dataEnd);
            SegmentFooter footer = SegmentFooter.read(footerBuf, 0, crc);
            if (footer.dataEnd() != dataEnd || footer.nextOffset() != index.nextOffset()) {
                return null;
            }
            Scan scan = new Scan();
            scan.header = header;
            scan.validEnd = dataEnd;
            scan.nextOffset = footer.nextOffset();
            scan.blockCount = (int) footer.blockCount();
            scan.minEventTimeUs = footer.minEventTimeUs();
            scan.maxEventTimeUs = footer.maxEventTimeUs();
            scan.entries = new ArrayList<>(index.entries());
            scan.sealed = true;
            return scan;
        } catch (IOException e) {
            // 빠른 길이 실패했을 뿐이다. 전체 스캔이 판단한다.
            return null;
        }
    }

    /**
     * {@code .idx}를 읽고, 못 읽거나 {@code .seg}와 어긋나면 스캔 결과로 다시 만든다 (§5, §6 6번).
     * 파일이 아예 없는 것은 경고하지 않는다(파생 파일이다).
     */
    private static List<IndexEntry> loadOrRebuildIndex(StreamLayout.SegmentRef ref, Scan scan, Warner warner) {
        SegmentIndex index = SegmentIndex.readOrNull(ref);
        if (index != null && index.nextOffset() == scan.nextOffset) {
            return index.entries();
        }
        if (index == null && Files.exists(ref.indexPath())) {
            warner.warn("색인을 다시 만든다 segment=%s reason=읽을 수 없다".formatted(ref.segmentPath()));
        }
        return scan.entries;
    }

    private static void readFully(FileChannel file, ByteBuffer buf, long position) throws IOException {
        long at = position;
        while (buf.hasRemaining()) {
            int n = file.read(buf, at);
            if (n < 0) {
                throw new EOFException("위치 %d에서 파일이 끝났다".formatted(at));
            }
            at += n;
        }
    }
}
