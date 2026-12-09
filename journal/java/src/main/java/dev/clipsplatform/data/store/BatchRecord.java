// 배치 안의 레코드 슬롯 하나. 배치를 거듭해도 재사용한다.
package dev.clipsplatform.data.store;

/**
 * {@link StoredRecord} 구현. 값을 들고 있지 않고 {@link BatchBuffer}의 헤더 배열과 arena를 인덱스로
 * 가리킨다(C6: 레코드마다 디코딩된 뷰를 두지 않는다).
 *
 * <p><b>이 객체는 다음 배치에서 다른 레코드를 가리킨다.</b> {@link StoreWriter#write}가 돌아간 뒤 들고
 * 있으면 안 된다(store-writer.md §3과 같은 규약). 스레드 안전하지 않다.
 */
final class BatchRecord implements StoredRecord {

    private final BatchBuffer owner;
    private final int index;

    /** 처음 {@link #fields()}에서 만들고 재사용한다. */
    private ViewFieldCursor cursor;

    BatchRecord(BatchBuffer owner, int index) {
        this.owner = owner;
        this.index = index;
    }

    /** 커서가 앞 배치에서 키운 큰 버퍼를 놓는다. {@link BatchBuffer#reset}이 부른다. */
    void releaseLargeBuffers() {
        if (cursor != null) {
            cursor.releaseLargeBuffers();
        }
    }

    // --- StoredRecord -------------------------------------------------------------

    @Override
    public long offset() {
        return owner.offset(index);
    }

    @Override
    public long eventTimeMicros() {
        return owner.eventTime(index);
    }

    @Override
    public long recvTimeMicros() {
        return owner.recvTime(index);
    }

    @Override
    public int tenantId() {
        return owner.tenantId(index);
    }

    @Override
    public int siteId() {
        return owner.siteId(index);
    }

    @Override
    public long deviceId() {
        return owner.deviceId(index);
    }

    @Override
    public int deviceType() {
        return owner.deviceType(index);
    }

    @Override
    public int moduleId() {
        return owner.moduleId(index);
    }

    @Override
    public int schemaVersion() {
        return owner.schemaVersion(index);
    }

    @Override
    public int flags() {
        return owner.flags(index);
    }

    @Override
    public int expandIndex() {
        return owner.expandIndex(index);
    }

    /**
     * 원본 바이트의 <b>복사본</b>이다. 부를 때마다 할당한다.
     *
     * <p>{@code byte[]}를 돌려주는 시그니처(store-writer.md §2)라 arena를 가리킬 수 없다. 원본을
     * 보관하지 않는 저장소는 부르지 않으므로 비용을 내지 않는다.
     */
    @Override
    public byte[] raw() {
        return owner.rawCopy(index);
    }

    /**
     * 처음부터 훑는 커서. <b>부를 때마다 같은 커서를 처음으로 되돌려</b> 돌려준다(할당 없음).
     * 한 레코드를 두 커서로 동시에 훑을 수 없다. 다른 레코드의 커서와 번갈아 써도 맞게 동작하지만,
     * 바꿀 때마다 레코드를 다시 풀므로 레코드를 차례로 훑는 것이 빠르다.
     */
    @Override
    public FieldCursor fields() {
        ViewFieldCursor c = cursor;
        if (c == null) {
            c = new ViewFieldCursor(owner);
            cursor = c;
        }
        c.rewind(index);
        return c;
    }

    @Override
    public String toString() {
        // 값(개인정보일 수 있다)을 넣지 않는다 (docs/coding-rules.md §3.5).
        return "BatchRecord[index=%d]".formatted(index);
    }
}
