// StoreWriter 경계 타입. spec/interfaces/store-writer.md §2를 문서 그대로 옮겼다.
package dev.clipsplatform.data.store;

/** {@link StoreWriter#write}·{@link StoreWriter#flush}의 결과 종류. 런너가 할 일은 §5 표가 정한다. */
public enum WriteStatus {
    /** 모두 받았다. */
    OK,
    /** 지금은 안 된다. 같은 배치를 그대로 다시 주면 된다 (§5). */
    RETRY,
    /** 일부 레코드는 영구히 저장할 수 없다. {@code rejected}에 담긴다 (§5). */
    PARTIAL
}
