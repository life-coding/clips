// StoreWriter 경계 타입. spec/interfaces/store-writer.md §2를 문서 그대로 옮겼다.
package dev.clipsplatform.data.store;

/**
 * {@link StoreWriter#applyRetention} 한 번의 결과.
 *
 * @param deletedRecords 지운 레코드 수
 * @param deletedBytes 지운 바이트 수
 * @param more 아직 지울 것이 남았으면 true. 런너가 곧 다시 부른다.
 */
public record RetentionResult(
        long deletedRecords,
        long deletedBytes,
        /* 아직 지울 것이 남았으면 true. 런너가 곧 다시 부른다. */
        boolean more) {}
