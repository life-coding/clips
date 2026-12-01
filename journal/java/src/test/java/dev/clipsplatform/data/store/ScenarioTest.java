package dev.clipsplatform.data.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import dev.clipsplatform.data.store.ConsumerRunnerException.Reason;
import dev.clipsplatform.data.store.ScriptedStoreWriter.Action;
import dev.clipsplatform.data.store.ScriptedStoreWriter.RecordedWrite;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/**
 * 공유 시나리오 표(journal/go/store/testdata/scenarios.json)를 Java 런너로 돌린다.
 *
 * <p>Go 쪽 TestScenarios(scenario_test.go)가 <b>같은 표</b>를 같은 가짜 writer 규칙으로 돌린다. 두 런너의
 * 동작이 갈라지면 둘 중 한쪽이 깨진다 (docs/plan/tasks/C3.md §3).
 */
class ScenarioTest {

    /** 한 run이 끝나기를 기다리는 최대 시간. 시나리오는 수십 ms면 끝난다. */
    private static final Duration RUN_TIMEOUT = Duration.ofSeconds(10);

    @TempDir Path tempDir;

    @Test
    @SuppressWarnings("unchecked")
    void tableHeaderMatchesFixture() throws IOException {
        Map<String, Object> table = StoreFixture.scenarioTable();
        assertEquals("journal-v1", table.get("fixture"));
        assertEquals("received", table.get("stream"));
        assertEquals((long) StoreFixture.RECORD_COUNT, table.get("recordCount"));
        assertEquals(List.of(2L, 3L, 11L), table.get("skipStoreOffsets"));
        assertTrue(((List<Object>) table.get("scenarios")).size() >= 7, "시나리오 7개(C3 §3)가 있어야 한다");
    }

    @TestFactory
    @SuppressWarnings("unchecked")
    Stream<DynamicTest> scenarios() throws IOException {
        Map<String, Object> table = StoreFixture.scenarioTable();
        Map<String, Object> defaults = (Map<String, Object>) table.get("defaults");
        List<DynamicTest> tests = new ArrayList<>();
        for (Object entry : (List<Object>) table.get("scenarios")) {
            Map<String, Object> scenario = (Map<String, Object>) entry;
            String name = (String) scenario.get("name");
            tests.add(DynamicTest.dynamicTest(name, () -> runScenario(name, scenario, defaults)));
        }
        return tests.stream();
    }

    @SuppressWarnings("unchecked")
    private void runScenario(String name, Map<String, Object> scenario, Map<String, Object> defaults)
            throws Exception {
        Path root = StoreFixture.copyJournal(Files.createDirectory(tempDir.resolve(name)));
        Map<String, Object> overrides = (Map<String, Object>) scenario.get("config");
        ConsumerRunnerConfig config =
                ConsumerRunnerConfig.builder()
                        .maxBatchRecords((int) number(overrides, defaults, "maxBatchRecords"))
                        .maxBatchWait(Duration.ofMillis(number(overrides, defaults, "maxBatchWaitMillis")))
                        .flushInterval(Duration.ofMillis(number(overrides, defaults, "flushIntervalMillis")))
                        .retryBackoffInitial(
                                Duration.ofMillis(number(overrides, defaults, "retryBackoffInitialMillis")))
                        .retryBackoffMax(Duration.ofMillis(number(overrides, defaults, "retryBackoffMaxMillis")))
                        .maxRetries((int) number(overrides, defaults, "maxRetries"))
                        .build();
        int runNumber = 0;
        for (Object runEntry : (List<Object>) scenario.get("runs")) {
            runNumber++;
            runOnce(name + "/run" + runNumber, root, config, (Map<String, Object>) runEntry);
        }
    }

    @SuppressWarnings("unchecked")
    private static void runOnce(String label, Path root, ConsumerRunnerConfig config, Map<String, Object> run)
            throws Exception {
        Map<String, Object> writerSpec = (Map<String, Object>) run.get("writer");
        List<Action> script = new ArrayList<>();
        for (Object action : (List<Object>) writerSpec.get("script")) {
            script.add(Action.of(action));
        }
        ScriptedStoreWriter writer =
                new ScriptedStoreWriter(
                        script, Action.of(writerSpec.get("defaultAction")), Action.of(writerSpec.get("flushAction")));
        Map<String, Object> expect = (Map<String, Object>) run.get("expect");
        long expectedCommitted = (Long) expect.get("committed");

        ConsumerRunner runner = new ConsumerRunner(StoreFixture.readerConfig(root), writer, config);
        AtomicReference<ConsumerRunnerException> failure = new AtomicReference<>();
        Thread thread =
                new Thread(
                        () -> {
                            try {
                                runner.run();
                            } catch (ConsumerRunnerException e) {
                                failure.set(e);
                            }
                        },
                        "consumer-runner-" + label);
        thread.start();

        String until = (String) run.get("until");
        switch (until) {
            case "committed" -> {
                long deadline = System.nanoTime() + RUN_TIMEOUT.toNanos();
                while (runner.metrics().committedNextOffset() < expectedCommitted) {
                    if (System.nanoTime() > deadline) {
                        runner.requestStop();
                        thread.join(RUN_TIMEOUT.toMillis());
                        fail(label + ": 커밋 위치가 " + expectedCommitted + "에 닿지 않았다. 지표: " + runner.metrics());
                    }
                    Thread.sleep(2);
                }
                runner.requestStop();
                thread.join(RUN_TIMEOUT.toMillis());
            }
            case "stopped" -> thread.join(RUN_TIMEOUT.toMillis());
            default -> fail("모르는 until " + until);
        }
        if (thread.isAlive()) {
            runner.requestStop();
            thread.join(RUN_TIMEOUT.toMillis());
            fail(label + ": 런너가 끝나지 않았다. 지표: " + runner.metrics());
        }

        switch ((String) expect.get("result")) {
            case "ok" -> assertNull(failure.get(), label + ": run() 예외");
            case "retryExhausted" -> {
                assertNotNull(failure.get(), label + ": run()이 멈추지 않았다");
                assertEquals(Reason.RETRY_EXHAUSTED, failure.get().reason(), label);
            }
            default -> fail("모르는 result " + expect.get("result"));
        }
        ConsumerRunnerMetrics metrics = runner.metrics();
        assertEquals(expect.get("state"), metrics.state().name().toLowerCase(Locale.ROOT), label + ": 상태");
        assertEquals(expectedCommitted, StoreFixture.committedOnDisk(root), label + ": offset 파일의 커밋 위치");
        assertEquals(expectedCommitted, metrics.committedNextOffset(), label + ": 지표의 커밋 위치");
        assertEquals(expectedWrites((List<Object>) expect.get("writes")), writer.writes(), label + ": Write 호출");
        assertEquals(expect.get("retries"), metrics.retries(), label + ": retries");
        assertEquals(expect.get("rejected"), metrics.recordsRejected(), label + ": rejected");
        assertEquals(expect.get("skipped"), metrics.recordsSkipped(), label + ": skipped");
        assertEquals(expect.get("written"), metrics.recordsWritten(), label + ": written");
        assertTrue(writer.isClosed(), label + ": 런너가 끝났는데 StoreWriter가 닫히지 않았다");
    }

    @SuppressWarnings("unchecked")
    private static List<RecordedWrite> expectedWrites(List<Object> json) {
        List<RecordedWrite> out = new ArrayList<>();
        for (Object entry : json) {
            Map<String, Object> write = (Map<String, Object>) entry;
            List<Long> offsets = new ArrayList<>();
            for (Object offset : (List<Object>) write.get("offsets")) {
                offsets.add((Long) offset);
            }
            out.add(
                    new RecordedWrite(
                            (Long) write.get("first"),
                            (Long) write.get("next"),
                            List.copyOf(offsets),
                            ((Long) write.get("hint")).intValue()));
        }
        return out;
    }

    private static long number(Map<String, Object> overrides, Map<String, Object> defaults, String key) {
        Object value = overrides.containsKey(key) ? overrides.get(key) : defaults.get(key);
        if (value == null) {
            throw new IllegalArgumentException("시나리오 설정에 " + key + "가 없다");
        }
        return (Long) value;
    }
}
