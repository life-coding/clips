package dev.clipsplatform.data.ingest.recv;

/**
 * 수신 시각(epoch µs). 메시지마다 부르므로 {@code Instant.now()}처럼 객체를 만들지 않는다: 기동 시 벽시계와
 * {@code System.nanoTime()}을 한 번 맞춰 두고 그 뒤로는 단조 시계로 더한다. 벽시계가 나중에 조정돼도 따라가지
 * 않는다(프로세스 수명 동안의 표류는 수신 시각 용도에 충분히 작다). 상태가 불변이라 스레드 안전하다.
 */
final class Clock {

    private static final long BASE_MICROS = System.currentTimeMillis() * 1000L;
    private static final long BASE_NANOS = System.nanoTime();

    private Clock() {
    }

    static long nowMicros() {
        return BASE_MICROS + (System.nanoTime() - BASE_NANOS) / 1000L;
    }
}
