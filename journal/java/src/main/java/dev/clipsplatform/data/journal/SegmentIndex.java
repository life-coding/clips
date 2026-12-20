package dev.clipsplatform.data.journal;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code .idx} 파일의 블록 색인 ({@code spec/journal/segment-format.md} §5).
 *
 * <p><b>파생 파일이다.</b> {@code .seg}를 스캔하면 언제든 다시 만들 수 있으므로 손상이나
 * 부재는 오류가 아니다. 그래서 {@link #readOrNull}은 예외를 던지지 않고 {@code null}을
 * 돌려준다 — 색인 하나 때문에 소비를 멈추면 안 된다.
 *
 * <p>Java reader는 색인을 <b>재생성하지 않는다.</b> 재생성은 writer의 일이고(writer는
 * 하나뿐이다) reader가 쓰면 writer와 경쟁한다. 색인이 없으면 블록을 순차로 따라간다.
 */
final class SegmentIndex {

    /**
     * 색인 파일 크기 상한.
     *
     * <p>왜 상한을 두는가: 항목 수를 파일 크기가 정하므로 이 파일이 신뢰 경계다
     * ({@code docs/coding-rules.md} §3.1 자원 고갈). 기본 세그먼트(256MiB)를 최소 블록
     * (64KiB)으로 채워도 항목은 4096개(약 160KiB)다. 32MiB는 그보다 200배 넉넉하면서도
     * 조작된 파일로 힙을 고갈시킬 수는 없는 값이다.
     */
    private static final long MAX_INDEX_BYTES = 32L << 20;

    private final long baseOffset;
    private final List<IndexEntry> entries;

    private SegmentIndex(long baseOffset, List<IndexEntry> entries) {
        this.baseOffset = baseOffset;
        this.entries = entries;
    }

    /**
     * 세그먼트의 {@code .idx}를 읽는다.
     *
     * @param ref 짝이 되는 세그먼트
     * @return 읽은 색인. 파일이 없거나 해석할 수 없으면 {@code null}
     */
    static SegmentIndex readOrNull(StreamLayout.SegmentRef ref) {
        try {
            if (!Files.isRegularFile(ref.indexPath())) {
                return null;
            }
            long size = Files.size(ref.indexPath());
            if (size > MAX_INDEX_BYTES) {
                // 조작되었거나 다른 형식이다. 이 길이로 항목 목록을 만들지 않는다.
                return null;
            }
            byte[] raw = Files.readAllBytes(ref.indexPath());
            return parse(raw, ref.baseOffset());
        } catch (IOException e) {
            // JournalFormatException도 IOException이다. 파생 파일이므로 조용히 포기하고,
            // 호출자는 블록을 순차로 따라간다 (§5).
            return null;
        }
    }

    private static SegmentIndex parse(byte[] raw, long wantBaseOffset) throws JournalFormatException {
        if (raw.length < SegmentFormat.INDEX_HEADER_LEN) {
            throw new JournalFormatException("색인이 헤더보다 짧다(%d바이트)".formatted(raw.length));
        }
        ByteBuffer buf = SegmentFormat.littleEndian(ByteBuffer.wrap(raw));
        if (buf.getLong(0) != SegmentFormat.INDEX_MAGIC) {
            throw new JournalFormatException("색인 magic이 JRNLIDX1이 아니다");
        }
        int wantCrc = buf.getInt(28);
        int gotCrc = SegmentFormat.crc32c(raw, 0, 28);
        if (wantCrc != gotCrc) {
            throw new JournalFormatException("색인 header_crc32c 불일치");
        }
        int version = SegmentFormat.u16(buf.getShort(8));
        if (version != SegmentFormat.FORMAT_VERSION) {
            throw new JournalFormatException("지원하지 않는 색인 format_version=%d".formatted(version));
        }
        int entryLen = SegmentFormat.u16(buf.getShort(10));
        if (entryLen != SegmentFormat.INDEX_ENTRY_LEN) {
            throw new JournalFormatException("지원하지 않는 색인 entry_len=%d".formatted(entryLen));
        }
        long baseOffset = buf.getLong(16);
        if (baseOffset != wantBaseOffset) {
            // 다른 세그먼트의 색인이 흘러든 것이다. 거절한다.
            throw new JournalFormatException(
                    "색인의 base_offset=%d, 세그먼트는 %d".formatted(baseOffset, wantBaseOffset));
        }

        int available = raw.length - SegmentFormat.INDEX_HEADER_LEN;
        int count = available / SegmentFormat.INDEX_ENTRY_LEN;
        // 나머지 바이트는 찢어진 항목이다. 버린다 — .idx가 .seg보다 뒤처지는 것은
        // 허용된다 (§5).
        List<IndexEntry> entries = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            entries.add(IndexEntry.read(buf, SegmentFormat.INDEX_HEADER_LEN + i * SegmentFormat.INDEX_ENTRY_LEN));
        }
        return new SegmentIndex(baseOffset, entries);
    }

    /** 색인된 블록 수. */
    int size() {
        return entries.size();
    }

    /** 항목들(블록 순서). 수정할 수 없는 목록이다. writer 복구가 재사용한다. */
    List<IndexEntry> entries() {
        return java.util.Collections.unmodifiableList(entries);
    }

    /** 색인이 아는 마지막 블록 다음 offset. 항목이 없으면 {@code base_offset}이다. */
    long nextOffset() {
        return entries.isEmpty() ? baseOffset : entries.get(entries.size() - 1).nextOffset();
    }

    /**
     * 색인이 아는 블록 영역의 끝.
     *
     * <p>마지막 항목의 블록이 끝나는 위치를 정렬해서 구한다. sealed 세그먼트라면 여기에
     * 꼬리가 있다 (§4.5).
     *
     * @param writeAlignBytes 세그먼트 헤더의 정렬 단위
     * @return 블록 영역의 끝. 항목이 없으면 {@code -1}
     */
    long dataEnd(int writeAlignBytes) {
        if (entries.isEmpty()) {
            return -1;
        }
        IndexEntry last = entries.get(entries.size() - 1);
        return SegmentFormat.align(
                last.filePos() + SegmentFormat.BLOCK_HEADER_LEN + last.compressedLen(),
                writeAlignBytes);
    }

    /**
     * {@code offset}을 담은 블록의 파일 위치를 찾는다.
     *
     * <p>{@code first_offset}에 대해 이진 탐색한다 (§5.1).
     *
     * @param offset 찾을 레코드 offset
     * @return 블록 헤더가 시작하는 파일 위치. 색인에 없으면 {@code -1}
     */
    long findBlockFilePosFor(long offset) {
        int low = 0;
        int high = entries.size() - 1;
        int found = -1;
        while (low <= high) {
            int mid = (low + high) >>> 1;
            IndexEntry entry = entries.get(mid);
            if (Long.compareUnsigned(entry.firstOffset(), offset) <= 0) {
                found = mid;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }
        if (found < 0) {
            return -1;
        }
        return entries.get(found).filePos();
    }

    /**
     * {@code timeUS} 이후 레코드가 들어 있을 수 있는 첫 블록의 {@code first_offset}.
     *
     * <p>{@code max_event_time_us >= t}인 <b>첫</b> 항목을 고른다. {@code min/max}가 겹칠 수
     * 있으므로 순차로 본다 — 시간으로는 이진 탐색을 할 수 없다. 레코드가 시간순으로
     * 정렬되어 있다고 가정하지 않기 때문이다 (§4.2, §5.1).
     *
     * @param timeUS epoch 마이크로초(UTC)
     * @return 첫 블록의 {@code first_offset}. 그런 블록이 없으면 {@code -1}
     */
    long findFirstOffsetAtOrAfter(long timeUS) {
        for (IndexEntry entry : entries) {
            if (entry.maxEventTimeUs() >= timeUS) {
                return entry.firstOffset();
            }
        }
        return -1;
    }

    /** 짝이 되는 세그먼트의 {@code base_offset}. */
    long baseOffset() {
        return baseOffset;
    }
}
