// 배치 버퍼: reader가 준 레코드 바이트를 복사해 두고 StoredRecord로 보여 주는 RecordBatch를 만든다.
// Go 쪽 journal/go/store/batch.go와 바이트를 다루는 방식(arena 복사)은 같고, 필드를 미리 풀어 두지 않는 점이 다르다(C6).
package dev.clipsplatform.data.store;

import dev.clipsplatform.data.journal.FieldView;
import dev.clipsplatform.data.journal.JournalFormatException;
import dev.clipsplatform.data.journal.JournalReader;
import dev.clipsplatform.data.journal.JournalRecordDecoder;
import dev.clipsplatform.data.journal.JournalRecordView;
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
 * <p><b>메모리(C6):</b> 배치가 잡는 것은 arena(레코드 바이트 그대로)와 레코드마다 헤더 값 몇 개를 담은
 * 원시 배열({@link #RECORD_INDEX_BYTES})뿐이다. <b>필드는 미리 풀어 두지 않는다.</b> {@code fields()}를
 * 부르면 그 레코드를 arena에서 배치가 하나 가진 뷰({@link #fieldsView})로 다시 푼다. 예전처럼 슬롯마다
 * {@link JournalRecordView}를 두면 필드마다 {@link FieldView}(배열 셋을 가진 객체)가 생겨, 필드 98개짜리
 * 레코드 1만 건에 힙 약 400MB가 들었고 바이트 상한(32MiB)이 그것을 묶지 못했다(E1 #66 남은 문제 2).
 * 대가는 디코딩을 두 번 하는 것이다(추가할 때 검증·헤더용, {@code fields()} 때 필드용). 디코더는 할당이
 * 없고 저장소 쓰기보다 훨씬 싸다.
 *
 * <p>{@link #byteCount()}는 arena 바이트에 레코드당 색인 바이트를 더한 값이다 — 런너가 이것을
 * {@code maxBatchBytes}와 견주므로 상한이 <b>배치가 실제로 잡는 메모리</b>를 묶는다(레코드 하나만큼
 * 넘칠 수 있다). 배열은 배치를 거듭해도 재사용하고 가장 큰 배치만큼만 자란다.
 *
 * <p>할당: arena, 헤더 배열, 슬롯({@link BatchRecord})과 그 커서, 목록 객체는 배치를 거듭해도 재사용한다.
 * 가장 큰 배치만큼 커진 뒤에는 레코드마다 할당이 없다 (AGENTS.md §5.6).
 */
final class BatchBuffer implements RecordBatch {

    /** arena 시작 크기. 첫 배치에서 필요한 만큼 두 배씩 자란다. */
    private static final int INITIAL_ARENA_BYTES = 64 << 10;

    /** 헤더 배열 시작 크기(레코드 수). */
    private static final int INITIAL_RECORDS = 16;

    /**
     * 레코드 하나가 배치에 더하는 색인 바이트: long 4개(offset·event_time·recv_time·device_id)와 int 9개
     * (arena 시작·길이, tenant·site·device_type·module·schema_version·flags, 그리고 슬롯 참조 자리).
     * {@link #byteCount()}가 상한 계산에 쓴다. 슬롯·커서 객체는 재사용하므로 넣지 않는다.
     */
    static final int RECORD_INDEX_BYTES = 4 * Long.BYTES + 9 * Integer.BYTES;

    private final JournalRecordDecoder decoder = new JournalRecordDecoder();

    /**
     * 배치에 하나뿐인 디코딩 뷰. 추가할 때(검증·헤더)와 {@code fields()} 때(필드) 함께 쓴다.
     * 지금 어느 레코드가 풀려 있는지는 {@link #decodedIndex}가 말한다.
     */
    private final JournalRecordView fieldsView = new JournalRecordView();

    /** {@link #fieldsView}에 풀려 있는 레코드의 인덱스. 없거나 낡았으면 -1. */
    private int decodedIndex = -1;

    /** {@link #fieldsView}의 값 있는 필드 인덱스를 field_id 오름차순으로. 재사용한다. */
    private int[] order = new int[8];

    private int orderSize;

    /** 문자열 필드를 {@link CharSequence}로 풀 때 커서들이 함께 쓴다. 스레드 하나만 쓴다. */
    final CharsetDecoder utf8 =
            StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE)
                    .onUnmappableCharacter(CodingErrorAction.REPLACE);

    private final RecordList recordList = new RecordList();

    private String stream = "";
    private String generation = "";
    private long firstOffset;
    private long nextOffset;
    private int schemaVersionHint;
    private long lastEventTimeUs;

    private byte[] arena = new byte[INITIAL_ARENA_BYTES];

    /** arena 전체를 가리키는 버퍼. 문자열 디코딩이 위치만 바꿔 쓴다. arena가 바뀔 때만 다시 만든다. */
    private ByteBuffer arenaBuffer = ByteBuffer.wrap(arena);

    private int arenaLength;

    // 레코드별 헤더 값(struct of arrays). 객체를 레코드마다 두지 않으려는 것이다.
    private long[] recOffset = new long[INITIAL_RECORDS];
    private long[] recEventTime = new long[INITIAL_RECORDS];
    private long[] recRecvTime = new long[INITIAL_RECORDS];
    private long[] recDeviceId = new long[INITIAL_RECORDS];
    private int[] recStart = new int[INITIAL_RECORDS];
    private int[] recLength = new int[INITIAL_RECORDS];
    private int[] recTenant = new int[INITIAL_RECORDS];
    private int[] recSite = new int[INITIAL_RECORDS];
    private int[] recDeviceType = new int[INITIAL_RECORDS];
    private int[] recModule = new int[INITIAL_RECORDS];
    private int[] recSchemaVersion = new int[INITIAL_RECORDS];
    private int[] recFlags = new int[INITIAL_RECORDS];
    private int[] recExpandIndex = new int[INITIAL_RECORDS];

    /** 레코드 슬롯. 처음 쓰일 때 만들고 배치를 거듭해도 재사용한다. */
    private BatchRecord[] slots = new BatchRecord[INITIAL_RECORDS];

    private int size;

    /** 이 배치에서 쓰인 슬롯 수(건너뛴 것 포함). 다음 {@link #reset}에서 커서의 큰 버퍼를 놓을 범위다. */
    private int touchedSize;

    // --- RecordBatch -------------------------------------------------------------

    @Override
    public String stream() {
        return stream;
    }

    @Override
    public String generation() {
        return generation;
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
    void reset(String streamName, String generationId, long first) {
        this.generation = generationId;
        // 커서가 앞 배치의 긴 문자열 때문에 키운 버퍼를 놓는다. 슬롯마다 가장 긴 값만큼 버퍼를 계속 들고
        // 있으면 슬롯 수 × 가장 긴 문자열만큼 힙이 붙잡힌다.
        for (int i = 0; i < touchedSize; i++) {
            slots[i].releaseLargeBuffers();
        }
        this.stream = streamName;
        this.firstOffset = first;
        this.nextOffset = first;
        this.schemaVersionHint = 0;
        this.lastEventTimeUs = 0;
        this.arenaLength = 0;
        this.size = 0;
        this.touchedSize = 0;
        this.decodedIndex = -1;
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
     * reader의 현재 레코드를 arena에 복사하고 풀어 검증한 뒤 헤더를 적는다.
     *
     * @return 그 레코드의 슬롯. 다음 {@code add}까지 유효하다
     * @throws JournalFormatException 레코드를 풀 수 없을 때. 레코드는 배치에 남지 않는다
     */
    BatchRecord add(JournalReader reader, long offset) throws JournalFormatException {
        int length = reader.recordLength();
        int start = arenaLength;
        ensureArena(start + length);
        reader.copyRecordTo(arena, start);
        return decodeAppended(start, length, offset);
    }

    /**
     * 레코드 바이트를 직접 붙인다. {@link #add(JournalReader, long)}와 같고 원본만 배열이다.
     * reader 없이 슬롯·커서를 검증하는 테스트가 쓴다.
     */
    BatchRecord addBytes(byte[] recordBytes, long offset) throws JournalFormatException {
        int start = arenaLength;
        ensureArena(start + recordBytes.length);
        System.arraycopy(recordBytes, 0, arena, start, recordBytes.length);
        return decodeAppended(start, recordBytes.length, offset);
    }

    /**
     * arena[start, start+length)에 막 복사한 레코드를 풀어 검증하고 헤더 배열에 적는다.
     *
     * <p>왜 여기서 전부 푸는가: 깨진 레코드는 배치에 넣기 전에 걸러야 한다(런너가 경고 + 건너뜀). 저장소가
     * {@code fields()}를 부를 때 처음 깨진 것을 알면 그 배치 전체가 멈춘다. 그래서 {@code fields()} 때의
     * 두 번째 디코딩은 실패할 수 없다.
     */
    private BatchRecord decodeAppended(int start, int length, long offset) throws JournalFormatException {
        int index = size;
        ensureRecords(index + 1);
        decodedIndex = -1;
        decoder.decode(arena, start, length, fieldsView); // 실패하면 arenaLength를 올리기 전이라 되돌릴 것이 없다
        arenaLength = start + length;
        recOffset[index] = offset;
        recStart[index] = start;
        recLength[index] = length;
        recEventTime[index] = fieldsView.eventTimeUs();
        recRecvTime[index] = fieldsView.recvTimeUs();
        recTenant[index] = fieldsView.tenantId();
        recSite[index] = fieldsView.siteId();
        recDeviceId[index] = fieldsView.deviceId();
        recDeviceType[index] = fieldsView.deviceType();
        recModule[index] = fieldsView.moduleId();
        recSchemaVersion[index] = fieldsView.schemaVersion();
        recFlags[index] = fieldsView.flags();
        recExpandIndex[index] = expandIndexOf(fieldsView);
        sortFields();
        decodedIndex = index;
        size = index + 1;
        if (size > touchedSize) {
            touchedSize = size;
        }
        return slotAt(index);
    }

    /** 방금 {@code add}한 레코드를 뺀다. {@code FLAG_SKIP_STORE}는 디코딩해야 보이기 때문이다. */
    void dropLast() {
        size--;
        arenaLength = recStart[size];
        if (decodedIndex == size) {
            decodedIndex = -1;
        }
    }

    /** 저장할 레코드 수. 건너뛴 것은 빠진다. */
    int recordCount() {
        return size;
    }

    /**
     * 배치가 잡는 바이트 수: arena에 쌓인 레코드 바이트 + 레코드당 색인({@link #RECORD_INDEX_BYTES}).
     * 런너가 {@code maxBatchBytes}와 견준다.
     */
    long byteCount() {
        return arenaLength + (long) size * RECORD_INDEX_BYTES;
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
        int hint = recSchemaVersion[0];
        for (int i = 1; i < size; i++) {
            if (recSchemaVersion[i] != hint) {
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
            if (recOffset[mid] < offset) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo < size && recOffset[lo] == offset ? recSchemaVersion[lo] : -1;
    }

    // --- 슬롯·커서가 읽는 경로 ------------------------------------------------------

    long offset(int index) {
        return recOffset[index];
    }

    long eventTime(int index) {
        return recEventTime[index];
    }

    long recvTime(int index) {
        return recRecvTime[index];
    }

    int tenantId(int index) {
        return recTenant[index];
    }

    int siteId(int index) {
        return recSite[index];
    }

    long deviceId(int index) {
        return recDeviceId[index];
    }

    int deviceType(int index) {
        return recDeviceType[index];
    }

    int moduleId(int index) {
        return recModule[index];
    }

    int schemaVersion(int index) {
        return recSchemaVersion[index];
    }

    int flags(int index) {
        return recFlags[index];
    }

    int expandIndex(int index) {
        return recExpandIndex[index];
    }

    /** 펼치기 묶음 크기 상한(spec/journal/expand.md §5: rows 상한 64). 넘는 값은 형식 위반이다(X2). */
    static final int EXPAND_MAX_COUNT = 64;

    /**
     * X2(spec/journal/expand.md §4.4)를 건 묶음 안 순번. 순번 ≥ 크기이거나 크기가 상한을 넘으면 0(펼치지 않은 레코드)으로
     * 본다 — 저장소가 손상 값으로 원문 줄 키({@code offset − expand_index}, §4.2)를 엉뚱하게 만들지 않게. 레코드는 버리지
     * 않는다(X1). 값은 부호 없는 32비트라 {@link Integer#compareUnsigned}로 비교한다. Go 런너(journal/go/store)와 같은 규칙이다.
     */
    static int expandIndexOf(JournalRecordView view) {
        int index = view.expandIndex();
        int count = view.expandCount();
        if (Integer.compareUnsigned(count, EXPAND_MAX_COUNT) > 0 || Integer.compareUnsigned(index, count) >= 0) {
            return 0;
        }
        return index;
    }

    /**
     * {@code index} 레코드의 {@code raw} 복사본. 부를 때마다 할당한다({@code byte[]}를 돌려주는
     * 시그니처라 arena를 가리킬 수 없다, store-writer.md §2).
     */
    byte[] rawCopy(int index) {
        JournalRecordView view = decoded(index);
        return view.rawBytes();
    }

    /** {@code index} 레코드의 값 있는 필드 수. */
    int fieldCount(int index) {
        decoded(index);
        return orderSize;
    }

    /**
     * {@code index} 레코드의 {@code position}번째 필드(field_id 오름차순). 돌려준 뷰는 이 배치의 다른
     * 레코드 필드를 읽으면 덮어쓰인다 — 커서는 들고 있지 않고 매번 이것을 부른다.
     */
    FieldView field(int index, int position) {
        JournalRecordView view = decoded(index);
        return view.field(order[position]);
    }

    /** 문자열 디코딩이 쓰는 arena 버퍼. 위치·한계는 쓰는 쪽이 매번 정한다. */
    ByteBuffer arenaBuffer() {
        return arenaBuffer;
    }

    /**
     * {@link #fieldsView}에 {@code index} 레코드가 풀려 있게 한다. 레코드를 차례로 훑으면 레코드마다 한 번
     * 푼다. 두 레코드의 커서를 번갈아 쓰면 바꿀 때마다 다시 푼다(맞게 동작하되 느리다).
     */
    private JournalRecordView decoded(int index) {
        if (index < 0 || index >= size) {
            throw new IllegalStateException(
                    "배치에 없는 레코드다(write가 돌아간 뒤 붙잡은 슬롯?): 인덱스 %d, 크기 %d".formatted(index, size));
        }
        if (decodedIndex != index) {
            decodedIndex = -1;
            try {
                decoder.decode(arena, recStart[index], recLength[index], fieldsView);
            } catch (JournalFormatException e) {
                // 추가할 때 한 번 성공한 바이트다. 여기 오면 arena가 깨졌다는 뜻이므로 구현 결함이다.
                throw new IllegalStateException("검증한 레코드를 다시 풀지 못했다: offset " + recOffset[index], e);
            }
            sortFields();
            decodedIndex = index;
        }
        return fieldsView;
    }

    /**
     * 값이 있는 필드만 골라 field_id 오름차순으로 줄 세운다.
     *
     * <p>왜 런너가 정렬하는가: store-writer.md §2는 {@code fields()}가 오름차순이라고 <b>보장</b>하지만
     * record.proto는 오름차순을 <b>권고</b>만 한다. 그 차이를 경계에서 메운다. ingest가 이미 정렬해서
     * 쓰면 한 번 훑고 끝난다(삽입 정렬, 할당 없음). 같은 id는 원래 순서를 지킨다. 값이 없는 필드
     * ({@link FieldView.Kind#NONE})는 담지 않는다("값이 없는 필드는 들어 있지 않다").
     */
    private void sortFields() {
        JournalRecordView view = fieldsView;
        int count = view.fieldCount();
        if (order.length < count) {
            order = Arrays.copyOf(order, Math.max(count, order.length * 2));
        }
        orderSize = 0;
        for (int i = 0; i < count; i++) {
            if (view.field(i).kind() == FieldView.Kind.NONE) {
                continue;
            }
            int id = view.field(i).fieldId();
            int j = orderSize;
            while (j > 0 && view.field(order[j - 1]).fieldId() > id) {
                order[j] = order[j - 1];
                j--;
            }
            order[j] = i;
            orderSize++;
        }
    }

    // --- 내부 ---------------------------------------------------------------------

    /** arena가 {@code needed}바이트를 담게 한다. 옮겨 가면 풀어 둔 뷰가 옛 배열을 가리키므로 버린다. */
    private void ensureArena(int needed) {
        if (needed <= arena.length) {
            return;
        }
        int capacity = arena.length;
        while (capacity < needed) {
            // 레코드 하나는 max_record_bytes(최대 1MiB) 이하이고 배치 바이트에도 상한이 있으므로
            // 넘치지 않는다. 그래도 int 넘침을 막는다.
            capacity = capacity > Integer.MAX_VALUE / 2 ? Integer.MAX_VALUE : capacity * 2;
        }
        arena = Arrays.copyOf(arena, capacity);
        arenaBuffer = ByteBuffer.wrap(arena);
        decodedIndex = -1;
    }

    /** 헤더 배열이 {@code needed}개 레코드를 담게 한다. */
    private void ensureRecords(int needed) {
        if (needed <= recOffset.length) {
            return;
        }
        int capacity = Math.max(needed, recOffset.length * 2);
        recOffset = Arrays.copyOf(recOffset, capacity);
        recEventTime = Arrays.copyOf(recEventTime, capacity);
        recRecvTime = Arrays.copyOf(recRecvTime, capacity);
        recDeviceId = Arrays.copyOf(recDeviceId, capacity);
        recStart = Arrays.copyOf(recStart, capacity);
        recLength = Arrays.copyOf(recLength, capacity);
        recTenant = Arrays.copyOf(recTenant, capacity);
        recSite = Arrays.copyOf(recSite, capacity);
        recDeviceType = Arrays.copyOf(recDeviceType, capacity);
        recModule = Arrays.copyOf(recModule, capacity);
        recSchemaVersion = Arrays.copyOf(recSchemaVersion, capacity);
        recFlags = Arrays.copyOf(recFlags, capacity);
        recExpandIndex = Arrays.copyOf(recExpandIndex, capacity);
        slots = Arrays.copyOf(slots, capacity);
    }

    private BatchRecord slotAt(int index) {
        BatchRecord slot = slots[index];
        if (slot == null) {
            slot = new BatchRecord(this, index);
            slots[index] = slot;
        }
        return slot;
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
