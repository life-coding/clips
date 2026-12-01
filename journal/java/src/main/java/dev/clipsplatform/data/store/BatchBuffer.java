// 배치 버퍼: reader가 준 레코드 바이트를 복사해 두고 StoredRecord로 풀어 RecordBatch를 만든다.
// Go 쪽 journal/go/store/batch.go와 같은 설계다.
package dev.clipsplatform.data.store;

import dev.clipsplatform.data.journal.JournalFormatException;
import dev.clipsplatform.data.journal.JournalReader;
import dev.clipsplatform.data.journal.JournalRecordDecoder;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.nio.ByteBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.AbstractList;
import java.util.Arrays;
import java.util.List;
import java.util.RandomAccess;

/**
 * {@link RecordBatch} 하나와 그 바이트를 소유한다. 런너 스레드 하나만 쓴다.
 *
 * <p>왜 복사하는가: reader의 레코드 바이트는 다음 {@code next()}에서 덮어쓰인다. 배치는 여러
 * 레코드를 모아야 하고, RETRY면 같은 배치를 그대로 다시 줘야 하므로(store-writer.md §5) 레코드
 * 바이트를 배치가 소유하는 버퍼(arena)로 옮긴다.
 *
 * <p>할당: arena, 레코드 슬롯({@link BatchRecord}와 그 안의 뷰·커서), 목록 객체는 <b>배치를
 * 거듭해도 재사용한다.</b> 가장 큰 배치만큼 커진 뒤에는 레코드마다 할당이 없다 (AGENTS.md §5.6).
 * arena가 자라 새 배열로 옮겨 가면 앞서 푼 슬롯의 참조가 낡으므로 그때만 다시 푼다.
 */
final class BatchBuffer implements RecordBatch {

    /** arena 시작 크기. 첫 배치에서 필요한 만큼 두 배씩 자란다. */
    private static final int INITIAL_ARENA_BYTES = 64 << 10;

    private final JournalRecordDecoder decoder = new JournalRecordDecoder();

    /** 문자열 필드를 {@link CharSequence}로 풀 때 슬롯들이 함께 쓴다. 스레드 하나만 쓴다. */
    final CharsetDecoder utf8 =
            StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE)
                    .onUnmappableCharacter(CodingErrorAction.REPLACE);

    private final RecordList recordList = new RecordList();

    private String stream = "";
    private long firstOffset;
    private long nextOffset;
    private int schemaVersionHint;
    private long lastEventTimeUs;

    private byte[] arena = new byte[INITIAL_ARENA_BYTES];

    /** arena 전체를 가리키는 버퍼. 문자열 디코딩이 위치만 바꿔 쓴다. arena가 바뀔 때만 다시 만든다. */
    private ByteBuffer arenaBuffer = ByteBuffer.wrap(arena);

    private int arenaLength;
    private BatchRecord[] slots = new BatchRecord[0];
    private int size;

    // --- RecordBatch -------------------------------------------------------------

    @Override
    public String stream() {
        return stream;
    }

    @Override
    public long firstOffset() {
        return firstOffset;
    }

    @Override
    public long nextOffset() {
        return nextOffset;
    }

    /** 재사용하는 읽기 전용 목록이다. 다음 배치에서 내용이 바뀐다. */
    @Override
    @SuppressFBWarnings(
            value = "EI_EXPOSE_REP",
            justification =
                    "배치마다 목록을 만들지 않으려고 슬롯 배열을 보여 주는 읽기 전용 목록을 재사용한다"
                            + "(AGENTS.md §5.6). 구현이 write 뒤에 들고 있지 않는다는 규약은 store-writer.md §3이다")
    public List<StoredRecord> records() {
        return recordList;
    }

    @Override
    public int schemaVersionHint() {
        return schemaVersionHint;
    }

    // --- 런너가 쓰는 쓰기 경로 -----------------------------------------------------

    /** 새 배치를 시작한다. {@code first}는 지금 reader가 다음에 읽을 위치다. */
    void reset(String streamName, long first) {
        this.stream = streamName;
        this.firstOffset = first;
        this.nextOffset = first;
        this.schemaVersionHint = 0;
        this.lastEventTimeUs = 0;
        this.arenaLength = 0;
        this.size = 0;
    }

    /** 아무 레코드도 지나가지 않았는가(건너뛴 것도 없다). */
    boolean isEmpty() {
        return nextOffset == firstOffset;
    }

    /** 레코드 하나가 배치를 지나갔다. 저장하든 건너뛰든 offset은 진행한다 (streams.md §2). */
    void passed(long offset, long eventTimeUs) {
        this.nextOffset = offset + 1;
        this.lastEventTimeUs = eventTimeUs;
    }

    /** 이 배치에서 마지막으로 지나간 레코드의 {@code event_time_us}. */
    long lastEventTimeUs() {
        return lastEventTimeUs;
    }

    /**
     * reader의 현재 레코드를 arena에 복사하고 슬롯에 푼다.
     *
     * @return 푼 슬롯. 다음 {@code add}까지 유효하다
     * @throws JournalFormatException 레코드를 풀 수 없을 때. 슬롯은 배치에 남지 않는다
     */
    BatchRecord add(JournalReader reader, long offset) throws JournalFormatException {
        int length = reader.recordLength();
        int start = arenaLength;
        boolean moved = ensureArena(start + length);
        reader.copyRecordTo(arena, start);
        return decodeAppended(start, length, offset, moved);
    }

    /**
     * 레코드 바이트를 직접 붙인다. {@link #add(JournalReader, long)}와 같고 원본만 배열이다.
     * reader 없이 슬롯·커서를 검증하는 테스트가 쓴다.
     */
    BatchRecord addBytes(byte[] recordBytes, long offset) throws JournalFormatException {
        int start = arenaLength;
        boolean moved = ensureArena(start + recordBytes.length);
        System.arraycopy(recordBytes, 0, arena, start, recordBytes.length);
        return decodeAppended(start, recordBytes.length, offset, moved);
    }

    /** arena[start, start+length)에 막 복사한 레코드를 다음 슬롯에 푼다. */
    private BatchRecord decodeAppended(int start, int length, long offset, boolean moved)
            throws JournalFormatException {
        arenaLength = start + length;
        try {
            if (moved) {
                redecode();
            }
            BatchRecord slot = slotAt(size);
            slot.decode(decoder, arena, start, length, offset);
            size++;
            return slot;
        } catch (JournalFormatException e) {
            arenaLength = start;
            throw e;
        }
    }

    /** 방금 {@code add}한 레코드를 뺀다. {@code FLAG_SKIP_STORE}는 디코딩해야 보이기 때문이다. */
    void dropLast() {
        size--;
        arenaLength = slots[size].arenaStart();
    }

    /** 저장할 레코드 수. 건너뛴 것은 빠진다. */
    int recordCount() {
        return size;
    }

    /** arena에 쌓인 바이트 수. 배치 메모리 상한에 쓴다. */
    int byteCount() {
        return arenaLength;
    }

    /**
     * {@code schemaVersionHint}를 채운다. 모두 같으면 그 값, 섞였거나 비었으면 0이다 — 구현은
     * 0이면 레코드마다 본다(§2 "섞여 있으면 레코드마다 보고").
     */
    void seal() {
        if (size == 0) {
            schemaVersionHint = 0;
            return;
        }
        int hint = slots[0].schemaVersion();
        for (int i = 1; i < size; i++) {
            if (slots[i].schemaVersion() != hint) {
                hint = 0;
                break;
            }
        }
        schemaVersionHint = hint;
    }

    /**
     * {@code offset} 레코드의 {@code schema_version}. 거절 레코드를 로그에 남길 때 쓴다
     * (§5 "schema_version과 함께 기록한다"). 없으면 -1이다 — 거절 로그 경로라 {@code Optional}을
     * 만들어도 되지만 Go 쪽과 모양을 맞춘다.
     */
    int schemaVersionOf(long offset) {
        int lo = 0;
        int hi = size;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (slots[mid].offset() < offset) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo < size && slots[lo].offset() == offset ? slots[lo].schemaVersion() : -1;
    }

    /** 문자열 디코딩이 쓰는 arena 버퍼. 위치·한계는 쓰는 쪽이 매번 정한다. */
    ByteBuffer arenaBuffer() {
        return arenaBuffer;
    }

    // --- 내부 ---------------------------------------------------------------------

    /** arena가 {@code needed}바이트를 담게 한다. 새 배열로 옮겼으면 {@code true}. */
    private boolean ensureArena(int needed) {
        if (needed <= arena.length) {
            return false;
        }
        int capacity = arena.length;
        while (capacity < needed) {
            // 레코드 하나는 max_record_bytes(최대 1MiB) 이하이고 배치 바이트에도 상한이 있으므로
            // 넘치지 않는다. 그래도 int 넘침을 막는다.
            capacity = capacity > Integer.MAX_VALUE / 2 ? Integer.MAX_VALUE : capacity * 2;
        }
        arena = Arrays.copyOf(arena, capacity);
        arenaBuffer = ByteBuffer.wrap(arena);
        return true;
    }

    /** arena가 옮겨 간 뒤 앞서 푼 슬롯들을 새 arena에서 다시 푼다. 이미 한 번 성공한 바이트다. */
    private void redecode() throws JournalFormatException {
        for (int i = 0; i < size; i++) {
            BatchRecord slot = slots[i];
            slot.decode(decoder, arena, slot.arenaStart(), slot.arenaLength(), slot.offset());
        }
    }

    private BatchRecord slotAt(int index) {
        if (index == slots.length) {
            int oldLength = slots.length;
            slots = Arrays.copyOf(slots, Math.max(16, oldLength * 2));
            for (int i = oldLength; i < slots.length; i++) {
                slots[i] = new BatchRecord(this);
            }
        }
        return slots[index];
    }

    /** {@link #records()}가 돌려주는 목록. 슬롯 배열을 그대로 보여 준다(할당 없음). */
    private final class RecordList extends AbstractList<StoredRecord> implements RandomAccess {
        @Override
        public StoredRecord get(int index) {
            if (index < 0 || index >= size) {
                throw new IndexOutOfBoundsException("레코드 인덱스 %d, 크기 %d".formatted(index, size));
            }
            return slots[index];
        }

        @Override
        public int size() {
            return size;
        }
    }
}
