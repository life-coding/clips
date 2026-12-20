// 소비자 런너: Journal을 읽어 StoreWriter에 배치로 넘기고, 지속된 위치까지만 커밋한다.
// 기준: spec/interfaces/store-writer.md §1(책임 분담), §4(멱등성), §5(실패와 offset), §6(보관)
//       spec/journal/streams.md §2(소비자), spec/journal/segment-format.md §9(offset 파일)
//
// Go 쪽 journal/go/store/runner.go와 **같은 동작**이어야 한다. 두 런너는 같은 시나리오 표
// (journal/go/store/testdata/scenarios.json)로 검증한다.
package dev.clipsplatform.data.store;

import dev.clipsplatform.data.journal.JournalFormatException;
import dev.clipsplatform.data.journal.JournalReader;
import dev.clipsplatform.data.journal.ReaderConfig;
import dev.clipsplatform.data.store.ConsumerRunnerException.Reason;
import dev.clipsplatform.data.store.ConsumerRunnerMetrics.RunnerState;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 스트림 하나를 소비자 하나의 이름으로 읽어 {@link StoreWriter}에 넣는다.
 *
 * <h2>하는 일</h2>
 *
 * <ol>
 *   <li>커밋된 offset부터 읽는다. 파일이 없으면 {@link ReaderConfig#start()}(store는 earliest)다.
 *   <li>{@code FLAG_SKIP_STORE} 레코드는 배치에 넣지 않는다. offset은 지나간다.
 *   <li>{@code maxBatchRecords}(구현의 {@code maxBatchRecords}를 넘지 않음)·{@code maxBatchBytes}를
 *       채우거나 {@code maxBatchWait}가 지나면 {@code write}를 부른다. 건너뛴 레코드만 있는 구간도
 *       레코드가 빈 배치로 넘긴다.
 *   <li>결과에 따라 store-writer.md §5 표대로 한다. OK·PARTIAL이면 {@code durableNextOffset}까지만
 *       커밋하고, RETRY·{@link StoreWriteException}이면 커밋 없이 <b>같은 배치를</b> 지수 백오프 뒤
 *       다시 준다. {@code maxRetries}를 넘으면 <b>멈춘다</b>(offset은 진행하지 않는다).
 *   <li>{@code flushInterval}마다 {@code flush}, {@code retentionInterval}마다 {@code applyRetention}.
 *   <li>비멱등 구현은 지속 위치가 나아갈 때마다, 멱등 구현은 {@code commitInterval}마다 커밋한다(§4.3).
 *   <li>끝낼 때 flush → 커밋 → {@code StoreWriter.close} → reader close. 예외는 삼키지 않는다.
 * </ol>
 *
 * <h2>동시성</h2>
 *
 * {@link #run()}은 스레드 하나에서 한 번 부른다. {@link #requestStop()}과 {@link #metrics()}는 어느
 * 스레드에서 불러도 된다. 같은 스트림·소비자 이름으로 런너를 둘 이상 띄우면 안 된다(offset 파일이
 * 하나다, streams.md §2).
 *
 * <h2>자원</h2>
 *
 * {@code run()}이 끝나면 {@link StoreWriter}와 reader는 닫혀 있다. {@code run()}을 부르지 않고 버릴
 * 때는 {@link #close()}를 부른다.
 */
@SuppressFBWarnings(
        value = {
            "AT_NONATOMIC_64BIT_PRIMITIVE",
            "AT_NONATOMIC_OPERATIONS_ON_SHARED_VARIABLE",
            "AT_STALE_THREAD_WRITE_OF_PRIMITIVE"
        },
        justification =
                "지속 위치·배치·주기 시각 같은 필드는 run() 스레드 하나만 읽고 쓴다(클래스 주석 '동시성'). "
                        + "다른 스레드가 닿는 것은 stopRequested(CountDownLatch), started(AtomicBoolean), "
                        + "metrics(자체 잠금)뿐이다. SpotBugs는 이 클래스에 동시성 도구가 있다는 이유로 모든 "
                        + "필드를 공유 변수로 본다")
public final class ConsumerRunner implements AutoCloseable {

    private static final Logger LOG = System.getLogger(ConsumerRunner.class.getName());

    /** record.proto의 {@code FLAG_SKIP_STORE}(0x0001). 번호 대조는 {@code ScenarioFixtureTest}가 한다. */
    static final int FLAG_SKIP_STORE = 0x0001;

    /** 배치 하나에서 거절 레코드를 하나씩 로그에 남기는 최대 수. 나머지는 합계 한 줄이다(로그 폭주 방지). */
    private static final int MAX_LOGGED_REJECTS = 10;

    private final ConsumerRunnerConfig config;
    private final StoreWriter writer;
    private final StoreWriterInfo info;
    private final JournalReader reader;
    /** 배치마다 넣을 스트림 세대 ID(소문자 16진수 32자). */
    private final String generation;
    private final String stream;
    private final String consumer;
    private final int maxBatchRecords;

    private final BatchBuffer batch = new BatchBuffer();
    private final CountDownLatch stopRequested = new CountDownLatch(1);
    private final AtomicBoolean started = new AtomicBoolean();

    /** write가 받았지만 지속 위치가 아직 지나가지 않은 배치의 끝과 그 event_time. 재사용한다. */
    private long[] pendingNext = new long[16];

    private long[] pendingEventTime = new long[16];
    private int pendingCount;

    // committed는 offset 파일에 적은 위치, durable은 StoreWriter가 지속됐다고 알린 위치다.
    private long committed;
    private long committedEventTimeUs;
    private long durable;
    private long durableEventTimeUs;

    /** write가 받아 간 가장 큰 nextOffset. 지속 위치가 이보다 크면 계약 위반이다. */
    private long handedOut;

    private boolean writesSinceFlush;
    private boolean retentionMore;
    private boolean interrupted;
    private long lastFlushMillis;
    private long lastCommitMillis;
    private long lastRetentionMillis;

    /** 지표. 다른 스레드가 읽는 것은 이것뿐이다. */
    private final RunnerMetricsRecorder metrics;

    /**
     * 런너를 만든다. reader를 여기서 연다.
     *
     * @param readerConfig 읽을 스트림과 소비자 이름. store 소비자면 {@code ReaderConfig.of(..., "store")}
     * @param writer 저장 구현. 이 생성자가 예외를 던지면 <b>닫지 않는다</b> — 호출자가 닫는다
     * @param config 런너 설정
     * @throws IllegalArgumentException 구현이 스트림을 지원하지 않거나 {@code maxBatchRecords}가 양수가 아닐 때
     * @throws dev.clipsplatform.data.journal.OffsetOutOfRangeException 커밋된 offset이 현존 세그먼트보다
     *     과거일 때. 자동으로 건너뛰지 않는다 (streams.md §3.2)
     * @throws IOException reader를 열 수 없을 때
     */
    @SuppressFBWarnings(
            value = "EI_EXPOSE_REP2",
            justification =
                    "StoreWriter는 런너가 부르는 대상(의존성)이다. 복사할 수 있는 값이 아니고, 런너가 "
                            + "끝날 때 닫는 소유권 이전이 계약이다")
    public ConsumerRunner(ReaderConfig readerConfig, StoreWriter writer, ConsumerRunnerConfig config)
            throws IOException {
        if (writer == null || readerConfig == null || config == null) {
            throw new IllegalArgumentException("readerConfig, writer, config가 모두 필요하다");
        }
        StoreWriterInfo writerInfo = writer.info();
        if (writerInfo == null || !writerInfo.supportedStreams().contains(readerConfig.stream())) {
            throw new IllegalArgumentException(
                    "StoreWriter가 스트림 %s를 지원하지 않는다: %s".formatted(readerConfig.stream(), writerInfo));
        }
        if (writerInfo.maxBatchRecords() <= 0) {
            throw new IllegalArgumentException(
                    "StoreWriterInfo.maxBatchRecords가 양수가 아니다: " + writerInfo.maxBatchRecords());
        }
        this.config = config;
        this.writer = writer;
        this.info = writerInfo;
        this.stream = readerConfig.stream();
        this.consumer = readerConfig.consumer();
        this.maxBatchRecords = Math.min(config.maxBatchRecords(), writerInfo.maxBatchRecords());
        this.reader = new JournalReader(readerConfig);
        // 세대를 모르는 채로 저장소에 넘기지 않는다(segment-format.md §8.1, store-writer.md §4). writer가 스트림을 연 뒤라면 늘 있다.
        java.util.Optional<dev.clipsplatform.data.journal.Generation> gen = reader.generation();
        if (gen.isEmpty()) {
            reader.close();
            throw new IOException("Journal 세대(generation) 파일이 없거나 깨졌다 — writer가 스트림을 연 뒤에 소비를 시작한다: "
                    + readerConfig.stream());
        }
        this.generation = gen.get().toString();
        long start = reader.nextReadOffset();
        this.committed = start;
        this.durable = start;
        this.handedOut = start;
        this.metrics = new RunnerMetricsRecorder(stream, consumer, start);
    }

    /**
     * 종료를 요청한다. {@link #run()}은 지금 하던 배치 대기·재시도 대기를 끊고 정리한 뒤 돌아온다.
     * 처리 중이던 배치는 커밋하지 않았으므로 다음 시작 때 다시 받는다(최소 1회). 여러 번 불러도 된다.
     */
    public void requestStop() {
        stopRequested.countDown();
    }

    /**
     * {@link #requestStop()}이 오거나 멈춰야 할 일이 생길 때까지 읽고·쓰고·커밋한다.
     *
     * <p>끝날 때는 언제나 flush → 커밋 → {@code StoreWriter.close} → reader close 순서로 정리한다.
     * 스레드가 인터럽트되면 종료 요청으로 보고, 정리한 뒤 인터럽트 상태를 되살린다.
     *
     * @throws ConsumerRunnerException 정상 종료하지 못했을 때. {@link ConsumerRunnerException#reason()}으로
     *     분기한다. 정리에서 난 예외는 {@code getSuppressed()}에 붙는다
     * @throws IllegalStateException 두 번 불렀을 때
     */
    public void run() throws ConsumerRunnerException {
        if (!started.compareAndSet(false, true)) {
            throw new IllegalStateException("run()은 한 번만 부를 수 있다");
        }
        long now = config.clock().millis();
        lastFlushMillis = now;
        lastCommitMillis = now;
        lastRetentionMillis = now;
        metrics.start(now);
        metrics.state(RunnerState.RUNNING, null);

        ConsumerRunnerException failure = null;
        try {
            loop();
        } catch (ConsumerRunnerException e) {
            failure = e;
            metrics.state(RunnerState.STOPPED, e);
            LOG.log(
                    Level.ERROR,
                    () -> "store 소비자 런너가 멈췄다. offset은 지속된 위치 %d에 머문다: %s"
                            .formatted(committed, e.getMessage()));
        }
        List<Exception> shutdownErrors = shutdown();
        try {
            if (failure != null) {
                shutdownErrors.forEach(failure::addSuppressed);
                throw failure;
            }
            if (!shutdownErrors.isEmpty()) {
                ConsumerRunnerException e =
                        new ConsumerRunnerException(
                                Reason.SHUTDOWN_FAILED, "종료 정리 실패", shutdownErrors.get(0));
                shutdownErrors.subList(1, shutdownErrors.size()).forEach(e::addSuppressed);
                metrics.state(RunnerState.STOPPED, e);
                throw e;
            }
            metrics.state(RunnerState.CLOSED, null);
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 지금 지표의 사본. 어느 스레드에서 불러도 된다. */
    public ConsumerRunnerMetrics metrics() {
        return metrics.snapshot();
    }

    /**
     * {@link #run()}을 부르지 않은 런너의 자원을 닫는다. {@code run()}을 부른 뒤에는 이미 닫혔으므로
     * 아무 일도 하지 않는다.
     *
     * @throws ConsumerRunnerException 닫다가 실패했을 때
     */
    @Override
    public void close() throws ConsumerRunnerException {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        List<Exception> errors = new ArrayList<>();
        closeResources(errors);
        if (!errors.isEmpty()) {
            ConsumerRunnerException e =
                    new ConsumerRunnerException(Reason.SHUTDOWN_FAILED, "자원 닫기 실패", errors.get(0));
            errors.subList(1, errors.size()).forEach(e::addSuppressed);
            throw e;
        }
    }

    // --- 루프 -----------------------------------------------------------------------

    private boolean stopping() {
        return stopRequested.getCount() == 0;
    }

    private void loop() throws ConsumerRunnerException {
        while (!stopping()) {
            if (!housekeeping()) {
                return;
            }
            fillBatch();
            if (stopping()) {
                // 모으던 배치는 넘기지 않는다. 커밋하지 않았으므로 다음 시작 때 다시 받는다.
                return;
            }
            if (batch.isEmpty()) {
                continue;
            }
            if (!writeBatch()) {
                return;
            }
        }
    }

    /** 배치 사이의 주기 작업: flush, 커밋, 보관, lag. 종료 요청으로 끊겼으면 {@code false}. */
    private boolean housekeeping() throws ConsumerRunnerException {
        long now = config.clock().millis();
        if (writesSinceFlush && now - lastFlushMillis >= config.flushInterval().toMillis()) {
            if (!flush()) {
                return false;
            }
        }
        maybeCommit(false);
        if (retentionMore || now - lastRetentionMillis >= config.retentionInterval().toMillis()) {
            applyRetention(now);
        }
        refreshLag();
        return true;
    }

    /**
     * {@code maxBatchRecords}·{@code maxBatchBytes}를 채우거나 {@code maxBatchWait}가 지날 때까지 읽는다.
     * 기다림이 필요할 때만 {@link Duration}을 만든다 — 레코드가 흐르는 동안에는 할당이 없다.
     */
    private void fillBatch() throws ConsumerRunnerException {
        batch.reset(stream, generation, reader.nextReadOffset());
        long deadline = System.nanoTime() + config.maxBatchWait().toNanos();
        long read = 0;
        long skipped = 0;
        long badRecords = 0;
        try {
            while (batch.recordCount() < maxBatchRecords
                    && batch.byteCount() < config.maxBatchBytes()
                    && !stopping()) {
                if (!reader.next()) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0 || !reader.next(Duration.ofNanos(remaining))) {
                        break; // 배치 시간이 다 됐다. 있는 만큼 보낸다.
                    }
                }
                long offset = reader.offset();
                read++;
                batch.passed(offset, reader.eventTimeUs());
                BatchRecord record;
                try {
                    record = batch.add(reader, offset);
                } catch (JournalFormatException e) {
                    // CRC를 통과했는데 풀 수 없다. reader가 손상 레코드를 다루는 규칙(경고 + 건너뜀 + 계수,
                    // segment-format.md §6)을 따른다. 멈추면 한 건 때문에 저장이 전부 선다.
                    badRecords++;
                    LOG.log(Level.WARNING, () -> "레코드를 풀 수 없어 건너뛴다: offset %d: %s"
                            .formatted(offset, e.getMessage()));
                    continue;
                }
                if ((record.flags() & FLAG_SKIP_STORE) != 0) {
                    batch.dropLast();
                    skipped++;
                }
            }
        } catch (InterruptedException e) {
            interrupted = true;
            requestStop();
        } catch (IOException e) {
            throw new ConsumerRunnerException(Reason.JOURNAL_ERROR, "Journal 읽기 실패", e);
        } finally {
            metrics.read(read, skipped, badRecords);
        }
        batch.seal();
    }

    /** 배치를 넘기고 결과를 §5 표대로 처리한다. 종료 요청으로 끊겼으면 {@code false}. */
    private boolean writeBatch() throws ConsumerRunnerException {
        WriteResult result = callWithRetry("write", () -> writer.write(batch));
        if (result == null) {
            return false;
        }
        handedOut = batch.nextOffset();
        addPending(batch.nextOffset(), batch.lastEventTimeUs());
        writesSinceFlush = true;
        metrics.batchWritten(result.written(), batch.recordCount(), config.clock().millis());
        applyResult(result, "write");
        return true;
    }

    /** flush를 부르고 결과의 지속 위치를 반영한다. 종료 요청으로 끊겼으면 {@code false}. */
    private boolean flush() throws ConsumerRunnerException {
        WriteResult result;
        try {
            result = callWithRetry("flush", writer::flush);
        } finally {
            lastFlushMillis = config.clock().millis();
            metrics.flush();
        }
        if (result == null) {
            return false;
        }
        writesSinceFlush = false;
        metrics.flushWritten(result.written());
        applyResult(result, "flush");
        return true;
    }

    /** {@link StoreWriter}의 write·flush 호출. */
    @FunctionalInterface
    private interface StoreCall {
        WriteResult call() throws StoreWriteException;
    }

    /**
     * RETRY·{@link StoreWriteException}이 아닐 때까지 같은 호출을 다시 준다 (§5).
     *
     * <p>기다림은 지수 백오프이고 {@code retryAfterMillis}가 더 길면 그것을 따르되 {@code retryBackoffMax}를
     * 넘지 않는다 — 구현이 준 값으로 무한정 멈추지 않게 한다.
     *
     * @return 결과. 기다리는 중에 종료 요청이 오면 {@code null}
     */
    private WriteResult callWithRetry(String what, StoreCall op) throws ConsumerRunnerException {
        for (int attempt = 0; ; attempt++) {
            WriteResult result = null;
            Exception cause;
            try {
                result = op.call();
                cause = null;
            } catch (StoreWriteException e) {
                cause = e;
            } catch (RuntimeException e) {
                // 구현의 결함이다. 재시도로 낫지 않는다.
                throw new ConsumerRunnerException(
                        Reason.CONTRACT_VIOLATION, what + "가 예상하지 못한 예외를 던졌다", e);
            }
            if (cause == null) {
                if (result == null || result.status() == null) {
                    throw new ConsumerRunnerException(
                            Reason.CONTRACT_VIOLATION, what + "가 결과나 상태를 비워 돌려줬다", null);
                }
                if (result.status() != WriteStatus.RETRY) {
                    if (attempt > 0) {
                        metrics.state(RunnerState.RUNNING, null);
                    }
                    return result;
                }
                cause = new StoreWriteException("RETRY", null);
            }
            if (stopping()) {
                return null;
            }
            if (attempt >= config.maxRetries()) {
                throw new ConsumerRunnerException(
                        Reason.RETRY_EXHAUSTED,
                        "%s가 %d번 다시 줘도 실패했다: %s".formatted(what, attempt, cause.getMessage()),
                        cause);
            }
            long waitMillis = backoffMillis(attempt, result == null ? 0 : result.retryAfterMillis());
            metrics.state(RunnerState.RETRYING, cause);
            metrics.retry();
            int attemptNumber = attempt + 1;
            String message = cause.getMessage();
            LOG.log(
                    Level.WARNING,
                    () -> "저장소가 받지 못했다. 커밋하지 않고 같은 호출을 다시 준다: %s 시도 %d, %dms 뒤: %s"
                            .formatted(what, attemptNumber, waitMillis, message));
            if (waitForStop(waitMillis)) {
                return null;
            }
        }
    }

    /** {@code attempt}번째 재시도 전에 기다릴 시간(ms). */
    long backoffMillis(int attempt, long retryAfterMillis) {
        long max = config.retryBackoffMax().toMillis();
        long wait = config.retryBackoffInitial().toMillis();
        for (int i = 0; i < attempt && wait < max; i++) {
            wait *= 2;
        }
        wait = Math.max(wait, retryAfterMillis);
        return Math.min(wait, max);
    }

    /** {@code millis}만큼 기다린다. 그 사이 종료 요청·인터럽트가 오면 {@code true}. */
    private boolean waitForStop(long millis) {
        try {
            return stopRequested.await(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
            requestStop();
            return true;
        }
    }

    /** OK·PARTIAL 결과의 지속 위치를 반영하고 거절 레코드를 남긴다. */
    private void applyResult(WriteResult result, String what) throws ConsumerRunnerException {
        if (result.status() == WriteStatus.PARTIAL || !result.rejected().isEmpty()) {
            reportRejected(result.rejected());
        }
        long durableNext = result.durableNextOffset();
        if (durableNext > handedOut) {
            throw new ConsumerRunnerException(
                    Reason.CONTRACT_VIOLATION,
                    "%s가 지속 위치 %d를 돌려줬는데 넘겨준 것은 %d까지다".formatted(what, durableNext, handedOut),
                    null);
        }
        // 지금 지속 위치보다 앞이면 새로 지속된 것이 없다는 뜻이다. 되돌리지 않는다.
        // 아무것도 받지 않은 구현의 flush는 시작 위치를 모르므로 0을 줄 수 있다(C3 결과 절 참고).
        if (durableNext <= durable) {
            return;
        }
        durable = durableNext;
        advancePending(durableNext);
        maybeCommit(false);
    }

    private void addPending(long nextOffset, long eventTimeUs) {
        if (pendingCount == pendingNext.length) {
            pendingNext = Arrays.copyOf(pendingNext, pendingCount * 2);
            pendingEventTime = Arrays.copyOf(pendingEventTime, pendingCount * 2);
        }
        pendingNext[pendingCount] = nextOffset;
        pendingEventTime[pendingCount] = eventTimeUs;
        pendingCount++;
    }

    /** 지속 위치가 지나간 배치를 pending에서 빼고 그 끝 event_time을 기억한다. */
    private void advancePending(long durableNext) {
        int n = 0;
        while (n < pendingCount && pendingNext[n] <= durableNext) {
            durableEventTimeUs = pendingEventTime[n];
            n++;
        }
        if (n > 0) {
            System.arraycopy(pendingNext, n, pendingNext, 0, pendingCount - n);
            System.arraycopy(pendingEventTime, n, pendingEventTime, 0, pendingCount - n);
            pendingCount -= n;
        }
    }

    /**
     * 지속 위치가 커밋 위치보다 앞이면 offset 파일에 적는다. 비멱등 구현이면 나아갈 때마다, 멱등 구현이면
     * {@code commitInterval}마다 적는다(§4.3). {@code force}면 주기와 무관하게 적는다(종료 때).
     */
    private void maybeCommit(boolean force) throws ConsumerRunnerException {
        if (durable <= committed) {
            return;
        }
        long now = config.clock().millis();
        if (!force && info.idempotent() && now - lastCommitMillis < config.commitInterval().toMillis()) {
            return;
        }
        try {
            reader.commit(durable, durableEventTimeUs);
        } catch (IOException e) {
            throw new ConsumerRunnerException(
                    Reason.JOURNAL_ERROR, "offset %d 커밋 실패".formatted(durable), e);
        }
        committed = durable;
        committedEventTimeUs = durableEventTimeUs;
        lastCommitMillis = now;
        metrics.committed(committed, committedEventTimeUs);
    }

    /** 거절 레코드를 경고 로그와 지표에 남긴다 (§5, W1: v0는 여기까지). */
    private void reportRejected(List<RejectedRecord> rejected) {
        for (int i = 0; i < rejected.size(); i++) {
            if (i == MAX_LOGGED_REJECTS) {
                int remaining = rejected.size() - i;
                LOG.log(Level.WARNING, () -> "거절 레코드가 %d건 더 있다. 수만 남긴다".formatted(remaining));
                break;
            }
            RejectedRecord rejectedRecord = rejected.get(i);
            int version = batch.schemaVersionOf(rejectedRecord.offset());
            LOG.log(
                    Level.WARNING,
                    () -> "저장소가 레코드를 영구히 거절했다: offset %d, schema_version %s, 이유: %s"
                            .formatted(
                                    rejectedRecord.offset(),
                                    version < 0 ? "?" : Integer.toString(version),
                                    sanitize(rejectedRecord.reason())));
        }
        metrics.rejected(rejected.size());
    }

    /**
     * 로그에 넣을 문자열의 줄바꿈·제어문자를 이스케이프한다(로그 위조 방지, coding-rules §3.2).
     * 거절 이유는 구현이 레코드 내용으로 만들 수 있다.
     */
    private static String sanitize(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isISOControl(c)) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * {@code applyRetention}을 한 번 부른다.
     *
     * <p>실패해도 런너를 멈추지 않는다: 보관 삭제가 늦어지는 것은 저장소 디스크 문제이고, 그 때문에 수신
     * 데이터 저장까지 세우면 Journal이 쌓여 유실로 번진다(streams.md §3.2). 경고 + 지표로 남기고 다음
     * 주기에 다시 부른다.
     */
    private void applyRetention(long nowMillis) throws ConsumerRunnerException {
        RetentionResult result;
        lastRetentionMillis = nowMillis;
        try {
            result = writer.applyRetention(config.clock().instant());
        } catch (StoreWriteException e) {
            retentionMore = false;
            metrics.retentionFailed();
            LOG.log(Level.WARNING, () -> "보관 삭제 실패. 다음 주기에 다시 부른다: " + e.getMessage());
            return;
        } catch (RuntimeException e) {
            throw new ConsumerRunnerException(
                    Reason.CONTRACT_VIOLATION, "applyRetention이 예상하지 못한 예외를 던졌다", e);
        }
        if (result == null) {
            throw new ConsumerRunnerException(
                    Reason.CONTRACT_VIOLATION, "applyRetention이 결과를 비워 돌려줬다", null);
        }
        retentionMore = result.more();
        metrics.retentionDone(result);
    }

    /** head를 다시 읽어 lag 지표를 갱신한다. head를 못 읽으면 직전 값을 둔다 — lag은 정보값이다. */
    private void refreshLag() {
        long head = -1;
        try {
            head = reader.headNextOffset();
        } catch (IOException e) {
            LOG.log(Level.WARNING, () -> "lag 계산용 head를 읽지 못했다: " + e.getMessage());
        }
        metrics.lag(head, config.clock().millis());
    }

    /**
     * flush 한 번 → 커밋 → {@code StoreWriter.close} → reader close. 예외를 모두 모은다.
     *
     * <p>flush는 재시도하지 않는다. 종료를 오래 붙잡지 않기 위해서이고, 실패해도 커밋하지 않은 구간은 다음
     * 시작 때 다시 받으므로 잃지 않는다(최소 1회).
     */
    private List<Exception> shutdown() {
        List<Exception> errors = new ArrayList<>();
        metrics.flush();
        try {
            WriteResult result = writer.flush();
            if (result == null || result.status() == null) {
                errors.add(new ConsumerRunnerException(
                        Reason.CONTRACT_VIOLATION, "종료 flush가 결과나 상태를 비워 돌려줬다", null));
            } else if (result.status() == WriteStatus.RETRY) {
                errors.add(new StoreWriteException(
                        "종료 flush가 RETRY를 돌려줬다. 커밋하지 않은 구간은 다음 시작 때 다시 받는다", null));
            } else {
                metrics.flushWritten(result.written());
                applyResult(result, "flush");
            }
        } catch (StoreWriteException | ConsumerRunnerException | RuntimeException e) {
            errors.add(e);
        }
        try {
            maybeCommit(true);
        } catch (ConsumerRunnerException e) {
            errors.add(e);
        }
        closeResources(errors);
        return errors;
    }

    private void closeResources(List<Exception> errors) {
        try {
            writer.close();
        } catch (StoreWriteException | RuntimeException e) {
            errors.add(e);
        }
        try {
            reader.close();
        } catch (IOException e) {
            errors.add(e);
        }
    }
}
