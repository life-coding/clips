// 소비자 런너의 지표 저장소. 런너 스레드가 쓰고 아무 스레드나 읽는다.
package dev.clipsplatform.data.store;

import dev.clipsplatform.data.store.ConsumerRunnerMetrics.RunnerState;

/**
 * {@link ConsumerRunner}의 지표를 모은다.
 *
 * <p>왜 따로 두는가: 지표만 여러 스레드가 보고, 런너의 나머지 상태(지속 위치, 배치, 주기 시각)는 런너
 * 스레드 하나만 쓴다. 둘을 한 클래스에 두면 잠금이 어디까지 지키는지 흐려진다. 여기의 모든 메서드는
 * 같은 잠금(this)을 잡는다.
 */
final class RunnerMetricsRecorder {

    /** EPS를 다시 계산하는 최소 구간. */
    private static final long EPS_WINDOW_MILLIS = 1000;

    private final String stream;
    private final String consumer;

    private RunnerState state = RunnerState.IDLE;
    private String lastError = "";
    private long recordsRead;
    private long recordsSkipped;
    private long recordsWritten;
    private long recordsRejected;
    private long decodeErrors;
    private long batches;
    private int lastBatchRecords;
    private double writeEps;
    private long retries;
    private long flushes;
    private long retentionRuns;
    private long retentionErrors;
    private long retentionDeletedRecords;
    private long retentionDeletedBytes;
    private boolean retentionActive;
    private long committedNextOffset;
    private long committedEventTimeUs;
    private long headNextOffset;
    private long lagRecords;
    private double lagSeconds;
    private long epsWindowStartMillis;
    private long epsWindowRecords;

    RunnerMetricsRecorder(String stream, String consumer, long committedNextOffset) {
        this.stream = stream;
        this.consumer = consumer;
        this.committedNextOffset = committedNextOffset;
    }

    synchronized ConsumerRunnerMetrics snapshot() {
        return new ConsumerRunnerMetrics(
                stream,
                consumer,
                state,
                lastError,
                recordsRead,
                recordsSkipped,
                recordsWritten,
                recordsRejected,
                decodeErrors,
                batches,
                lastBatchRecords,
                writeEps,
                retries,
                flushes,
                retentionRuns,
                retentionErrors,
                retentionDeletedRecords,
                retentionDeletedBytes,
                retentionActive,
                committedNextOffset,
                headNextOffset,
                lagRecords,
                lagSeconds);
    }

    synchronized void start(long nowMillis) {
        epsWindowStartMillis = nowMillis;
    }

    /** 상태를 바꾼다. {@code cause}가 있으면 {@code lastError}를 그 메시지로 바꾼다. */
    synchronized void state(RunnerState newState, Exception cause) {
        state = newState;
        if (cause != null) {
            lastError = String.valueOf(cause.getMessage());
        }
    }

    synchronized void read(long read, long skipped, long badRecords) {
        recordsRead += read;
        recordsSkipped += skipped;
        decodeErrors += badRecords;
    }

    synchronized void batchWritten(int written, int records, long nowMillis) {
        batches++;
        lastBatchRecords = records;
        addWrittenLocked(written);
        updateEpsLocked(nowMillis);
    }

    /** flush가 지속시킨 레코드 수를 더한다. 버퍼형 구현은 write에서 0, flush에서 실제 수를 준다. */
    synchronized void flushWritten(int written) {
        addWrittenLocked(written);
    }

    synchronized void rejected(int count) {
        recordsRejected += count;
    }

    synchronized void retry() {
        retries++;
    }

    synchronized void flush() {
        flushes++;
    }

    synchronized void retentionFailed() {
        retentionRuns++;
        retentionErrors++;
        retentionActive = false;
    }

    synchronized void retentionDone(RetentionResult result) {
        retentionRuns++;
        retentionActive = result.more();
        retentionDeletedRecords += result.deletedRecords();
        retentionDeletedBytes += result.deletedBytes();
    }

    synchronized void committed(long nextOffset, long eventTimeUs) {
        committedNextOffset = nextOffset;
        committedEventTimeUs = eventTimeUs;
        lagRecords = Math.max(0, headNextOffset - committedNextOffset);
    }

    /**
     * lag과 EPS를 갱신한다.
     *
     * @param head 새로 읽은 head. 못 읽었으면 음수이고 직전 값을 둔다 — lag은 정보값이다
     */
    synchronized void lag(long head, long nowMillis) {
        if (head >= 0) {
            headNextOffset = head;
        }
        lagRecords = Math.max(0, headNextOffset - committedNextOffset);
        lagSeconds = 0;
        if (committedEventTimeUs > 0) {
            long deltaUs = nowMillis * 1000L - committedEventTimeUs;
            if (deltaUs > 0) {
                lagSeconds = deltaUs / 1e6;
            }
        }
        updateEpsLocked(nowMillis);
    }

    private void addWrittenLocked(int written) {
        long count = Math.max(written, 0);
        recordsWritten += count;
        epsWindowRecords += count;
    }

    private void updateEpsLocked(long nowMillis) {
        long elapsed = nowMillis - epsWindowStartMillis;
        if (elapsed < EPS_WINDOW_MILLIS) {
            return;
        }
        writeEps = epsWindowRecords * 1000.0 / elapsed;
        epsWindowRecords = 0;
        epsWindowStartMillis = nowMillis;
    }
}
