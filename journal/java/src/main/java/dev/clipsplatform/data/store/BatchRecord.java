// 배치 안의 레코드 슬롯 하나. 배치를 거듭해도 재사용한다.
package dev.clipsplatform.data.store;

import dev.clipsplatform.data.journal.FieldView;
import dev.clipsplatform.data.journal.JournalFormatException;
import dev.clipsplatform.data.journal.JournalRecordDecoder;
import dev.clipsplatform.data.journal.JournalRecordView;
import java.util.Arrays;

/**
 * {@link StoredRecord} 구현. arena의 레코드 바이트를 {@link JournalRecordView}로 풀어 들고 있다.
 *
 * <p><b>이 객체는 다음 배치에서 다른 레코드로 덮어쓰인다.</b> {@link StoreWriter#write}가
 * 돌아간 뒤 들고 있으면 안 된다(store-writer.md §3과 같은 규약). 스레드 안전하지 않다.
 */
final class BatchRecord implements StoredRecord {

    private final JournalRecordView view = new JournalRecordView();
    private final ViewFieldCursor cursor;

    private long offset;
    private int arenaStart;
    private int arenaLength;

    /** 값이 있는 필드의 {@code view} 인덱스를 field_id 오름차순으로. 재사용한다. */
    private int[] order = new int[8];

    private int orderSize;

    BatchRecord(BatchBuffer owner) {
        this.cursor = new ViewFieldCursor(owner, view);
    }

    /**
     * {@code buf[start, start+length)}를 풀어 이 슬롯에 담는다.
     *
     * @throws JournalFormatException 와이어 형식이 깨졌을 때
     */
    void decode(JournalRecordDecoder decoder, byte[] buf, int start, int length, long recordOffset)
            throws JournalFormatException {
        decoder.decode(buf, start, length, view);
        this.offset = recordOffset;
        this.arenaStart = start;
        this.arenaLength = length;
        sortFields();
    }

    int arenaStart() {
        return arenaStart;
    }

    int arenaLength() {
        return arenaLength;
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

    int orderSize() {
        return orderSize;
    }

    int orderAt(int position) {
        return order[position];
    }

    // --- StoredRecord -------------------------------------------------------------

    @Override
    public long offset() {
        return offset;
    }

    @Override
    public long eventTimeMicros() {
        return view.eventTimeUs();
    }

    @Override
    public long recvTimeMicros() {
        return view.recvTimeUs();
    }

    @Override
    public int tenantId() {
        return view.tenantId();
    }

    @Override
    public int siteId() {
        return view.siteId();
    }

    @Override
    public long deviceId() {
        return view.deviceId();
    }

    @Override
    public int deviceType() {
        return view.deviceType();
    }

    @Override
    public int moduleId() {
        return view.moduleId();
    }

    @Override
    public int schemaVersion() {
        return view.schemaVersion();
    }

    @Override
    public int flags() {
        return view.flags();
    }

    /**
     * 원본 바이트의 <b>복사본</b>이다. 부를 때마다 할당한다.
     *
     * <p>{@code byte[]}를 돌려주는 시그니처(store-writer.md §2)라 arena를 가리킬 수 없다. 원본을
     * 보관하지 않는 저장소는 부르지 않으므로 비용을 내지 않는다.
     */
    @Override
    public byte[] raw() {
        return view.rawBytes();
    }

    /**
     * 처음부터 훑는 커서. <b>부를 때마다 같은 커서를 처음으로 되돌려</b> 돌려준다(할당 없음).
     * 한 레코드를 두 커서로 동시에 훑을 수 없다.
     */
    @Override
    public FieldCursor fields() {
        cursor.rewind(this);
        return cursor;
    }
}
