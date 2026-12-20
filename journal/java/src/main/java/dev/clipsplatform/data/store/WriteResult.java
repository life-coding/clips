// StoreWriter 경계 타입. spec/interfaces/store-writer.md §2를 문서 그대로 옮겼다.
package dev.clipsplatform.data.store;

import java.util.List;

/**
 * {@link StoreWriter#write}·{@link StoreWriter#flush}의 결과.
 *
 * @param status 결과 종류
 * @param durableNextOffset 이 값까지는 지속되어 조회된다. 런너는 여기까지만 커밋한다.
 * @param written 실제로 저장한 레코드 수.
 * @param rejected 영구히 저장할 수 없는 레코드. 비어 있지 않으면 런너가 격리 로그와 메트릭에 남긴다.
 * @param retryAfterMillis 다음 재시도까지 기다릴 시간(ms). {@code RETRY}일 때만 의미가 있다.
 */
public record WriteResult(
        WriteStatus status,
        /* 이 값까지는 지속되어 조회된다. 런너는 여기까지만 커밋한다. */
        long durableNextOffset,
        /* 실제로 저장한 레코드 수. */
        int written,
        /* 영구히 저장할 수 없는 레코드. 비어 있지 않으면 런너가 격리 로그와 메트릭에 남긴다. */
        List<RejectedRecord> rejected,
        /* 다음 재시도까지 기다릴 시간(ms). RETRY일 때만 의미가 있다. */
        long retryAfterMillis) {

    /**
     * {@code rejected}를 불변 사본으로 고정한다. {@code null}은 빈 목록이다.
     *
     * <p>왜: 결과를 받은 런너가 목록을 보는 동안 구현이 같은 목록을 고쳐 쓰면 거절 기록이
     * 어긋난다. 배치마다 한 번이므로 사본 비용은 무시할 만하다.
     */
    public WriteResult {
        rejected = rejected == null ? List.of() : List.copyOf(rejected);
    }
}
