// StoreWriter 경계 타입. spec/interfaces/store-writer.md §2를 문서 그대로 옮겼다.
package dev.clipsplatform.data.store;

import java.util.Set;

/**
 * 구현의 이름과 성질.
 *
 * @param name 엔진 이름. {@code "clickhouse"}, {@code "lucene"}. QueryEngine의 이름과 같다.
 * @param idempotent 같은 배치를 두 번 넣어도 결과가 같은가. false면 런너가 커밋 주기를 짧게 해서
 *     중복 구간을 줄인다(§4).
 * @param readAfterWrite write()가 돌아오는 즉시 조회되는가. false면 flush() 후에 조회된다.
 * @param maxBatchRecords 한 배치에 넣을 수 있는 최대 레코드 수. 런너가 이보다 크게 만들지 않는다.
 * @param supportedStreams 다룰 수 있는 스트림. v0는 {@code "received"}만 필수다.
 */
public record StoreWriterInfo(
        /* 엔진 이름. "clickhouse", "lucene". QueryEngine의 이름과 같다. */
        String name,
        /*
         * 같은 배치를 두 번 넣어도 결과가 같은가.
         * false면 런너가 커밋 주기를 짧게 해서 중복 구간을 줄인다(§4).
         */
        boolean idempotent,
        /* write()가 돌아오는 즉시 조회되는가. false면 flush() 후에 조회된다. */
        boolean readAfterWrite,
        /* 한 배치에 넣을 수 있는 최대 레코드 수. 런너가 이보다 크게 만들지 않는다. */
        int maxBatchRecords,
        /* 다룰 수 있는 스트림. v0는 "received"만 필수다. */
        Set<String> supportedStreams) {

    /** {@code supportedStreams}를 불변 사본으로 고정한다. {@code null}은 빈 집합이다. */
    public StoreWriterInfo {
        supportedStreams = supportedStreams == null ? Set.of() : Set.copyOf(supportedStreams);
    }
}
