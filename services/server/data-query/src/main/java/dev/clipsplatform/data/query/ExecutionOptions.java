package dev.clipsplatform.data.query;

import java.time.Duration;
import java.util.Optional;

/**
 * 실행 방식의 선택지. 상한을 <b>낮추는</b> 것만 할 수 있다.
 *
 * @param engine 쓸 엔진 이름. 비어 있으면 기본 엔진
 * @param timeoutAtMost 이 요청에만 적용할 더 짧은 시간 상한.
 *     {@code POST /api/v1/query/compare}의 {@code timeout_ms}가 쓴다. 설정값보다 길게 줄 수는 없다
 */
public record ExecutionOptions(Optional<String> engine, Optional<Duration> timeoutAtMost) {

    private static final ExecutionOptions DEFAULTS = new ExecutionOptions(Optional.empty(), Optional.empty());

    public static ExecutionOptions defaults() {
        return DEFAULTS;
    }

    public static ExecutionOptions ofEngine(Optional<String> engine) {
        return new ExecutionOptions(engine, Optional.empty());
    }

    public ExecutionOptions withTimeoutAtMost(Duration timeout) {
        return new ExecutionOptions(engine, Optional.of(timeout));
    }
}
