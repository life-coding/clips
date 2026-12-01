// StoreWriter 경계 타입. spec/interfaces/store-writer.md §2를 문서 그대로 옮겼다.
package dev.clipsplatform.data.store;

import java.util.List;

/** 저장할 레코드 묶음. 런너가 만들고 구현은 읽기만 한다. */
public interface RecordBatch {

    /** 스트림 이름. {@code "received"} 또는 {@code "event"}. */
    String stream();

    /** 이 배치 첫 레코드의 Journal offset. */
    long firstOffset();

    /** 이 배치 마지막 레코드의 offset + 1 (배타적). */
    long nextOffset();

    /**
     * 레코드. {@code FLAG_SKIP_STORE}가 걸러진 뒤의 목록이므로
     * {@code records().size()}는 {@code nextOffset() - firstOffset()}보다 작을 수 있다.
     */
    List<StoredRecord> records();

    /** 콘텐츠 버전. 섞여 있으면 레코드마다 보고, 같으면 이 값으로 빠르게 분기한다. */
    int schemaVersionHint();
}
