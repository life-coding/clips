package dev.clipsplatform.data.store.clickhouse.ddl;

import java.util.Objects;

/**
 * 원본 테이블의 컬럼 하나와 그 값의 출처.
 *
 * <p>writer(F9 store-clickhouse, D1 Go, E1 Java)가 Journal 레코드의 어디를 이 컬럼에 넣는지를 이것으로 안다.
 * {@code schema/ddl/clickhouse/columns.json}이 같은 내용을 언어 중립으로 적는다.
 *
 * @param name    컬럼 이름
 * @param type    ClickHouse 타입
 * @param source  값의 출처
 * @param fieldId {@link Source#HEADER}·{@link Source#FIELD}면 공통·카테고리 field_id. 아니면 0
 * @param alias   {@link Source#ALIAS}면 상수 값. 아니면 빈 문자열
 */
public record StoredColumn(String name, String type, Source source, int fieldId, String alias) {

    /** 값의 출처. */
    public enum Source {
        /** 멱등 키 앞부분: {@code RecordBatch.stream()}. */
        JOURNAL_STREAM,
        /**
         * 멱등 키 가운데: {@code RecordBatch.generation()} — Journal 스트림의 세대 ID(segment-format.md §8.1, C7).
         * 이 변경 전 행은 빈 값이다(store-writer.md §4.8).
         */
        JOURNAL_GENERATION,
        /** 멱등 키 뒷부분: {@code StoredRecord.offset()}. */
        JOURNAL_OFFSET,
        /** {@code JournalRecord} 헤더 칸. {@code fieldId}가 그 공통 필드다. */
        HEADER,
        /** {@code JournalRecord.schema_version}. */
        SCHEMA_VERSION,
        /** {@code JournalRecord.flags}. */
        FLAGS,
        /**
         * {@code JournalRecord.expand_index}(spec/journal/expand.md §3.2, §6). 펼치지 않은 레코드는 0이다. 소비자 런너가 X2를
         * 이미 걸었다. 머리(원문이 있는 레코드)의 offset = {@code journal_offset − expand_index}(§4.2).
         */
        EXPAND_INDEX,
        /** 공통·카테고리 필드({@code Field}). 값이 없으면 NULL. */
        FIELD,
        /** {@code fieldId} 문자열 필드의 비교 키({@link EqualityKeys}). 키가 값과 다를 때만 넣고, 같거나 값이 없으면 NULL. */
        FIELD_KEY,
        /** 넣지 않는다. 테이블마다 상수인 ALIAS 컬럼이다. */
        ALIAS,
        /** 장비 고유 필드. 값 타입에 맞는 {@link DeviceMap}에 칸 이름을 키로 넣는다. */
        DEVICE_MAP,
        /**
         * 장비 고유 문자열·문자열 목록의 비교 키 Map({@link DeviceMap#STR_KEY_COLUMN}·{@link DeviceMap#STR_LIST_KEY_COLUMN}).
         * 키가 값과 다른 칸만 넣는다. 목록은 원소 하나라도 다르면 원소 전체의 키 목록을 넣는다.
         */
        DEVICE_KEY_MAP,
        /** 변환에 실패해 원래 문자열로 남긴 값(device_raw 계층). 칸의 질의 이름을 키로 넣는다. */
        DEVICE_RAW_MAP,
        /** {@code JournalRecord.raw}. 원본 바이트. */
        RAW
    }

    public StoredColumn {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(alias, "alias");
    }

    /** writer가 INSERT에 넣어야 하는 컬럼인가. ALIAS는 넣을 수 없다. */
    public boolean insertable() {
        return source != Source.ALIAS;
    }
}
