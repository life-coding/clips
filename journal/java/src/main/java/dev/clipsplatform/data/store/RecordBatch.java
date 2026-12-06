// StoreWriter 경계 타입. spec/interfaces/store-writer.md §2를 문서 그대로 옮겼다.
package dev.clipsplatform.data.store;

import java.util.List;

/** 저장할 레코드 묶음. 런너가 만들고 구현은 읽기만 한다. */
public interface RecordBatch {

    /** 스트림 이름. {@code "received"} 또는 {@code "event"}. */
    String stream();

    /**
     * 스트림의 세대 ID(spec/journal/segment-format.md §8.1) — 소문자 16진수 32자. 멱등 키
     * {@code (stream, generation, offset)}의 가운데 부분이다(store-writer.md §4). 런너는 언제나 채운다. 기본 구현(빈 문자열)은
     * 이 메서드를 더하기 전의 구현이 컴파일되게 하려는 것일 뿐이고, 저장소는 빈 값을 "세대 없음"(§4.8 이행 규칙)으로 다룬다.
     */
    default String generation() {
        return "";
    }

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
