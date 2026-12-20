// 소비자 런너가 멈춘 이유. Go 쪽 ErrRetryExhausted·ErrContractViolation에 대응한다.
package dev.clipsplatform.data.store;

/**
 * {@link ConsumerRunner#run()}이 정상 종료하지 못했다.
 *
 * <p>종료 정리(flush·커밋·close)에서 난 예외는 {@link #getSuppressed()}에 붙는다. 정리만 실패했으면
 * {@link Reason#SHUTDOWN_FAILED}다.
 */
public final class ConsumerRunnerException extends Exception {

    // 예외는 Serializable이다. 루트 빌드의 -Xlint:all -Werror가 serialVersionUID 누락을 오류로 올린다.
    private static final long serialVersionUID = 1L;

    /** 멈춘 이유. 호출자는 이것으로 분기한다. */
    public enum Reason {
        /**
         * 같은 write·flush를 {@code maxRetries}번 다시 줘도 RETRY·예외였다. offset은 마지막 지속 위치에
         * 머문다. 운영자가 저장소를 고친 뒤 다시 띄우면 커밋된 위치부터 다시 받는다 (§5).
         */
        RETRY_EXHAUSTED,
        /** {@link StoreWriter}가 store-writer.md의 규약을 어겼다. 재시도로 낫지 않으므로 바로 멈췄다. */
        CONTRACT_VIOLATION,
        /** Journal을 읽거나 offset을 커밋하지 못했다(범위를 벗어난 offset 포함). */
        JOURNAL_ERROR,
        /** 루프는 정상 종료했는데 종료 정리(flush·커밋·close)가 실패했다. */
        SHUTDOWN_FAILED
    }

    private final Reason reason;

    /**
     * 예외를 만든다.
     *
     * @param reason 멈춘 이유
     * @param message 맥락
     * @param cause 원인. 없으면 {@code null}
     */
    public ConsumerRunnerException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    /** 멈춘 이유. */
    public Reason reason() {
        return reason;
    }
}
