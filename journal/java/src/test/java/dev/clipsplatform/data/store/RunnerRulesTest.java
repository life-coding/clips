package dev.clipsplatform.data.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.journal.JournalNames;
import dev.clipsplatform.data.store.ConsumerRunnerException.Reason;
import dev.clipsplatform.data.store.ConsumerRunnerMetrics.RunnerState;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 시나리오 표 밖의 런너 규칙: 계약 위반, 보관 호출, 멱등 구현의 커밋 주기, lag, 설정 검증.
 * Go 쪽 runner_test.go와 같은 항목이다.
 */
class RunnerRulesTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    @TempDir Path tempDir;

    /** 테스트마다 동작을 갈아 끼우는 writer. */
    private static class FuncWriter implements StoreWriter {
        final StoreWriterInfo info;
        final Function<RecordBatch, WriteResult> write;
        final AtomicLong lastNext = new AtomicLong();
        final AtomicInteger retentionCalls = new AtomicInteger();
        volatile boolean closed;

        FuncWriter(boolean idempotent, Function<RecordBatch, WriteResult> write) {
            this.info = new StoreWriterInfo("func", idempotent, true, 100, Set.of(JournalNames.STREAM_RECEIVED));
            this.write = write;
        }

        static FuncWriter ok() {
            return new FuncWriter(
                    false,
                    batch -> new WriteResult(
                            WriteStatus.OK, batch.nextOffset(), batch.records().size(), List.of(), 0));
        }

        @Override
        public StoreWriterInfo info() {
            return info;
        }

        @Override
        public WriteResult write(RecordBatch batch) {
            lastNext.set(batch.nextOffset());
            return write.apply(batch);
        }

        @Override
        public WriteResult flush() {
            return new WriteResult(WriteStatus.OK, 0, 0, List.of(), 0);
        }

        @Override
        public RetentionResult applyRetention(Instant now) throws StoreWriteException {
            retentionCalls.incrementAndGet();
            return new RetentionResult(0, 0, false);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static ConsumerRunnerConfig.Builder fastConfig() {
        return ConsumerRunnerConfig.builder()
                .maxBatchWait(Duration.ofMillis(20))
                .flushInterval(Duration.ofMillis(10))
                .retryBackoffInitial(Duration.ofMillis(1))
                .retryBackoffMax(Duration.ofMillis(2));
    }

    /** 런너를 다른 스레드에서 돌리는 손잡이. */
    private record Running(ConsumerRunner runner, Thread thread, AtomicReference<ConsumerRunnerException> failure) {
        static Running start(ConsumerRunner runner) {
            AtomicReference<ConsumerRunnerException> failure = new AtomicReference<>();
            Thread thread =
                    new Thread(
                            () -> {
                                try {
                                    runner.run();
                                } catch (ConsumerRunnerException e) {
                                    failure.set(e);
                                }
                            });
            thread.start();
            return new Running(runner, thread, failure);
        }

        ConsumerRunnerException stop() throws InterruptedException {
            runner.requestStop();
            thread.join(TIMEOUT.toMillis());
            assertFalse(thread.isAlive(), "런너가 끝나지 않았다");
            return failure.get();
        }
    }

    private static void waitFor(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError(what + "를 기다리다 시간이 다 됐다");
            }
            Thread.sleep(2);
        }
    }

    /** 넘겨받지 않은 offset까지 지속됐다고 하면 멈추고 그 값으로 커밋하지 않는다. */
    @Test
    void durableBeyondBatchIsContractViolation() throws Exception {
        Path root = StoreFixture.copyJournal(tempDir);
        FuncWriter writer =
                new FuncWriter(false, batch -> new WriteResult(WriteStatus.OK, batch.nextOffset() + 5, 0, List.of(), 0));
        ConsumerRunner runner = new ConsumerRunner(StoreFixture.readerConfig(root), writer, fastConfig().build());
        ConsumerRunnerException e = assertThrows(ConsumerRunnerException.class, runner::run);
        assertEquals(Reason.CONTRACT_VIOLATION, e.reason());
        assertEquals(0, StoreFixture.committedOnDisk(root));
        assertEquals(RunnerState.STOPPED, runner.metrics().state());
        assertFalse(runner.metrics().lastError().isEmpty());
        assertTrue(writer.closed, "멈춰도 StoreWriter를 닫는다");
    }

    /** 상태가 비어 있는 결과는 재시도하지 않고 멈춘다. */
    @Test
    void nullStatusIsContractViolation() throws Exception {
        Path root = StoreFixture.copyJournal(tempDir);
        FuncWriter writer = new FuncWriter(false, batch -> new WriteResult(null, 0, 0, List.of(), 0));
        ConsumerRunner runner = new ConsumerRunner(StoreFixture.readerConfig(root), writer, fastConfig().build());
        ConsumerRunnerException e = assertThrows(ConsumerRunnerException.class, runner::run);
        assertEquals(Reason.CONTRACT_VIOLATION, e.reason());
        assertEquals(0, runner.metrics().retries());
    }

    /** 주기마다 부르고, more면 주기를 기다리지 않고 다시 부르며, 실패해도 런너는 멈추지 않는다. */
    @Test
    void retentionIsCalledAndMoreRepeats() throws Exception {
        Path root = StoreFixture.copyJournal(tempDir);
        AtomicInteger call = new AtomicInteger();
        FuncWriter writer =
                new FuncWriter(
                        false,
                        batch -> new WriteResult(
                                WriteStatus.OK, batch.nextOffset(), batch.records().size(), List.of(), 0)) {
                    @Override
                    public RetentionResult applyRetention(Instant now) throws StoreWriteException {
                        retentionCalls.incrementAndGet();
                        return switch (call.incrementAndGet()) {
                            case 1 -> new RetentionResult(3, 30, true);
                            case 2 -> throw new StoreWriteException("가짜 보관 실패", null);
                            default -> new RetentionResult(1, 10, false);
                        };
                    }
                };
        ConsumerRunner runner =
                new ConsumerRunner(
                        StoreFixture.readerConfig(root),
                        writer,
                        fastConfig().retentionInterval(Duration.ofMillis(60)).build());
        Running running = Running.start(runner);
        waitFor("보관 호출 3번", () -> writer.retentionCalls.get() >= 3);
        assertEquals(null, running.stop());
        ConsumerRunnerMetrics m = runner.metrics();
        assertTrue(m.retentionRuns() >= 3, m.toString());
        assertEquals(1, m.retentionErrors(), m.toString());
        assertTrue(m.retentionDeletedRecords() >= 4 && m.retentionDeletedBytes() >= 40, m.toString());
        assertEquals(RunnerState.CLOSED, m.state(), "보관 실패가 런너를 멈췄다");
    }

    /** 멱등 구현은 commitInterval 전에는 커밋하지 않고, 종료 때 커밋한다. */
    @Test
    void idempotentWriterCommitsOnInterval() throws Exception {
        Path root = StoreFixture.copyJournal(tempDir);
        FuncWriter writer =
                new FuncWriter(
                        true,
                        batch -> new WriteResult(
                                WriteStatus.OK, batch.nextOffset(), batch.records().size(), List.of(), 0));
        ConsumerRunner runner =
                new ConsumerRunner(
                        StoreFixture.readerConfig(root), writer, fastConfig().commitInterval(Duration.ofHours(1)).build());
        Running running = Running.start(runner);
        waitFor("끝까지 write", () -> writer.lastNext.get() == StoreFixture.RECORD_COUNT);
        assertEquals(0, StoreFixture.committedOnDisk(root), "commitInterval 전에 커밋했다");
        assertEquals(null, running.stop());
        assertEquals(StoreFixture.RECORD_COUNT, StoreFixture.committedOnDisk(root));
        ConsumerRunnerMetrics m = runner.metrics();
        assertEquals(StoreFixture.RECORD_COUNT, m.headNextOffset());
        assertEquals(0, m.lagRecords());
    }

    /** 커밋한 위치와 head로 lag을 낸다. 시간 lag은 마지막 커밋 레코드의 event_time 기준이다. */
    @Test
    void lagMetrics() throws Exception {
        Path root = StoreFixture.copyJournal(tempDir);
        // 마지막 레코드(offset 11)의 event_time + 30초를 "지금"으로 둔다.
        Instant now = Instant.EPOCH.plusNanos((StoreFixture.CLOCK_US + 11 * 1_000_000L + 30_000_000L) * 1000L);
        ConsumerRunner runner =
                new ConsumerRunner(
                        StoreFixture.readerConfig(root),
                        FuncWriter.ok(),
                        fastConfig().maxBatchRecords(4).clock(Clock.fixed(now, ZoneOffset.UTC)).build());
        Running running = Running.start(runner);
        waitFor("커밋 12", () -> runner.metrics().committedNextOffset() == StoreFixture.RECORD_COUNT);
        waitFor("lag 갱신", () -> runner.metrics().lagSeconds() > 0);
        assertEquals(null, running.stop());
        ConsumerRunnerMetrics m = runner.metrics();
        assertEquals(0, m.lagRecords());
        assertEquals(StoreFixture.RECORD_COUNT, m.headNextOffset());
        assertEquals(30.0, m.lagSeconds());
    }

    @Test
    void constructorValidates() throws Exception {
        Path root = StoreFixture.copyJournal(tempDir);
        FuncWriter otherStream =
                new FuncWriter(false, batch -> null) {
                    @Override
                    public StoreWriterInfo info() {
                        return new StoreWriterInfo("x", false, true, 10, Set.of(JournalNames.STREAM_EVENT));
                    }
                };
        assertThrows(
                IllegalArgumentException.class,
                () -> new ConsumerRunner(StoreFixture.readerConfig(root), otherStream, fastConfig().build()));
        FuncWriter zeroBatch =
                new FuncWriter(false, batch -> null) {
                    @Override
                    public StoreWriterInfo info() {
                        return new StoreWriterInfo("x", false, true, 0, Set.of(JournalNames.STREAM_RECEIVED));
                    }
                };
        assertThrows(
                IllegalArgumentException.class,
                () -> new ConsumerRunner(StoreFixture.readerConfig(root), zeroBatch, fastConfig().build()));
        assertThrows(IllegalArgumentException.class, () -> fastConfig().maxRetries(-1).build());
        assertThrows(IllegalArgumentException.class, () -> fastConfig().maxBatchWait(Duration.ZERO).build());
        assertThrows(
                IllegalArgumentException.class,
                () -> fastConfig().retryBackoffInitial(Duration.ofSeconds(5)).retryBackoffMax(Duration.ofSeconds(1)).build());
    }

    @Test
    void runOnlyOnceAndCloseWithoutRun() throws Exception {
        Path root = StoreFixture.copyJournal(tempDir);
        FuncWriter writer = FuncWriter.ok();
        ConsumerRunner runner = new ConsumerRunner(StoreFixture.readerConfig(root), writer, fastConfig().build());
        runner.close();
        assertTrue(writer.closed);
        assertThrows(IllegalStateException.class, runner::run);
    }

    @Test
    void backoff() throws Exception {
        Path root = StoreFixture.copyJournal(tempDir);
        ConsumerRunnerConfig config =
                ConsumerRunnerConfig.builder()
                        .retryBackoffInitial(Duration.ofMillis(100))
                        .retryBackoffMax(Duration.ofSeconds(1))
                        .build();
        try (ConsumerRunner runner = new ConsumerRunner(StoreFixture.readerConfig(root), FuncWriter.ok(), config)) {
            assertEquals(100, runner.backoffMillis(0, 0));
            assertEquals(200, runner.backoffMillis(1, 0));
            assertEquals(800, runner.backoffMillis(3, 0));
            assertEquals(1000, runner.backoffMillis(4, 0));
            assertEquals(1000, runner.backoffMillis(1000, 0)); // 넘침 없이 상한
            assertEquals(500, runner.backoffMillis(0, 500));
            assertEquals(1000, runner.backoffMillis(0, 3_600_000)); // 구현이 준 값도 상한을 넘지 않는다
        }
    }
}
