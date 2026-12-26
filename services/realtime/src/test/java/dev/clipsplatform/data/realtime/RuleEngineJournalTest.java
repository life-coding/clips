package dev.clipsplatform.data.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.journal.JournalReader;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Journal 시험 세그먼트 → 룰 발동 (작업 R1 완료 기준 2 앞부분). 레코드는 실제 writer로 쓰고 실제 reader로 읽는다. */
class RuleEngineJournalTest {

    /** 시험 기준 시각(초). */
    private static final long T0 = 1_800_000_000L;
    private static final long S = 1_000_000L;

    @TempDir
    Path base;

    private final List<Firing> firings = new ArrayList<>();
    private final MutableClock clock = new MutableClock(Instant.ofEpochSecond(T0));
    private final RealtimeMetrics metrics = new RealtimeMetrics();
    private final RuleEngine engine = new RuleEngine(firings::add, clock, new MemoryBudget(64L << 20),
            new FiringIds(0), metrics);

    private static final String DENY = TestRecords.eq("action", "string", "deny");
    private static final String END = TestRecords.eq("action", "string", "end");

    private void apply(int keyLimit, String... rules) throws Exception {
        engine.apply(RuleSnapshotReader.read(TestRecords.snapshot(1, keyLimit, rules)));
    }

    private void run(TestJournal journal) throws Exception {
        journal.commit();
        try (JournalReader reader = new JournalReader(journal.readerFromEarliest())) {
            while (reader.next()) {
                clock.set(Instant.ofEpochSecond(0, reader.record().recvTimeUs() * 1_000L));
                engine.process(reader.record());
            }
        }
    }

    @Test
    void firesOnTheMthRecordThenUpdatesThenClears() throws Exception {
        apply(10_000, TestRecords.rule("fw.mass_block", 3, DENY, "1m", 5, "[\"src_ip\"]", 60, "null",
                "[" + TestRecords.FIREWALL + "]"));
        try (TestJournal journal = new TestJournal(base)) {
            for (int i = 0; i < 4; i++) {
                journal.firewall((T0 + i) * S, 0, "deny", "10.0.0.1");
            }
            journal.firewall((T0 + 3) * S, 0, "deny", "10.0.0.2");
            // 다른 장비 유형·다른 테넌트는 세지 않는다(헤더로 먼저 거른다).
            for (int i = 0; i < 10; i++) {
                journal.firewall((T0 + 3) * S, 0, "deny", "10.0.0.1", TestRecords.OTHER_TYPE);
                journal.firewall((T0 + 3) * S, 1, "deny", "10.0.0.1");
            }
            journal.firewall((T0 + 4) * S + 123, 0, "deny", "10.0.0.1");
            for (int i = 0; i < 3; i++) {
                journal.firewall((T0 + 5) * S, 0, "deny", "10.0.0.1");
            }
            journal.firewall((T0 + 20) * S, 0, "allow", "10.0.0.3");
            journal.firewall((T0 + 70) * S, 0, "allow", "10.0.0.3");
            run(journal);
        }
        assertEquals(List.of("fire", "update", "clear"), kinds());
        Firing fire = firings.get(0);
        assertEquals(5, fire.count(), "창 안 건수");
        assertEquals((T0 + 4) * S + 123, fire.firstRecvUs(), "t0 = 조건을 참으로 만든 로그의 수신 시각(§4.2.1)");
        assertEquals("fw.mass_block", fire.ruleId());
        assertEquals(3, fire.ruleVersion());
        assertEquals("0", fire.scopeId());
        assertEquals(List.of(new GroupKey.Value("src_ip", "10.0.0.1")), fire.groupValues());
        assertFalse(fire.late());
        Firing update = firings.get(1);
        assertEquals(3, update.count(), "억제 창 동안 더 온 건수(§4.3.3)");
        assertEquals((T0 + 5) * S, update.firstRecvUs());
        assertEquals(0, firings.get(2).count());
        assertTrue(firings.get(2).memo().isEmpty(), "연속 2번 평가 해소(AL-D7)는 memo가 없다");
        assertTrue(firings.get(0).firingId().startsWith("rt-"));
        assertEquals(3, firings.stream().map(Firing::firingId).distinct().count(), "firing_id는 겹치지 않는다");
    }

    @Test
    void clearFilterClosesTheKeyWithMemo() throws Exception {
        apply(10_000, TestRecords.rule("fw.ddos", 1, DENY, "10s", 3, "[\"src_ip\"]", 900, END, "null"));
        try (TestJournal journal = new TestJournal(base)) {
            for (int i = 0; i < 3; i++) {
                journal.firewall((T0 + i) * S, 0, "deny", "10.0.0.5");
            }
            journal.firewall((T0 + 3) * S, 0, "end", "10.0.0.5");
            // 해소 뒤 창을 비웠으므로 한 건으로는 다시 발동하지 않는다.
            journal.firewall((T0 + 4) * S, 0, "deny", "10.0.0.5");
            run(journal);
        }
        assertEquals(List.of("fire", "clear"), kinds());
        assertEquals(RuleEngine.CLEAR_FILTER_MEMO, firings.get(1).memo().orElseThrow(), "AL-D24");
    }

    @Test
    void suppressWindowExpiryFiresAgain() throws Exception {
        apply(10_000, TestRecords.rule("fw.single", 1, DENY, "5m", 1, "[]", 30, "null", "null"));
        try (TestJournal journal = new TestJournal(base)) {
            journal.firewall(T0 * S, 0, "deny", "10.0.0.1");
            journal.firewall((T0 + 1) * S, 0, "deny", "10.0.0.2");
            journal.firewall((T0 + 31) * S, 0, "deny", "10.0.0.3");
            run(journal);
        }
        // 억제 창(30초) 안의 두 번째는 update, 지난 뒤 세 번째는 fire — 새 알람인지 묶을지는 server가 정한다(§3).
        assertEquals(List.of("fire", "update", "fire"), kinds());
    }

    @Test
    void keyLimitDropsNewKeysAndReportsState() throws Exception {
        apply(3, TestRecords.rule("fw.keys", 1, DENY, "1m", 100, "[\"src_ip\"]", 60, "null", "null"));
        try (TestJournal journal = new TestJournal(base)) {
            for (int i = 0; i < 5; i++) {
                journal.firewall(T0 * S, 0, "deny", "10.0.0." + (i + 1));
            }
            journal.firewall((T0 + 1) * S, 0, "deny", "10.0.0.9");
            run(journal);
        }
        // 상태는 1초 평가 때 내놓는다 — 시계를 밀어 한 번 평가시킨다.
        clock.set(Instant.ofEpochSecond(T0 + 5));
        engine.idle();
        RuleStatus status = engine.statuses().get(0);
        assertEquals(RuleStatus.State.KEY_LIMIT_EXCEEDED, status.state(), "AL-N8");
        assertEquals(3, status.keysTracked());
        assertEquals(3, status.keysDroppedTotal());
        assertEquals(3, metrics.snapshot().keysDropped());
    }

    @Test
    void changedKeyLimitAppliesToCarriedRule() throws Exception {
        // 룰 판·창이 같아 상태를 이어 써도 스냅샷의 key_limit이 바뀌면 새 상한을 쓴다.
        String rule = TestRecords.rule("fw.keys", 1, DENY, "1m", 100, "[\"src_ip\"]", 60, "null", "null");
        apply(10_000, rule);
        apply(3, rule);
        try (TestJournal journal = new TestJournal(base)) {
            for (int i = 0; i < 5; i++) {
                journal.firewall(T0 * S, 0, "deny", "10.0.0." + (i + 1));
            }
            run(journal);
        }
        clock.set(Instant.ofEpochSecond(T0 + 5));
        engine.idle();
        RuleStatus status = engine.statuses().get(0);
        assertEquals(3, status.keysTracked(), "내린 상한(3)을 따른다");
        assertEquals(RuleStatus.State.KEY_LIMIT_EXCEEDED, status.state());
    }

    @Test
    void outOfRangeRuleIsReportedAndOthersStillCount() throws Exception {
        apply(10_000, TestRecords.rule("user.1", 1, "{\"op\":\"regex\",\"field\":\"action\",\"pattern\":\"de.*\"}", "1m",
                1, "[]", 60, "null", "null"), TestRecords.rule("user.2", 1, DENY, "1m", 1, "[]", 60, "null", "null"));
        try (TestJournal journal = new TestJournal(base)) {
            journal.firewall(T0 * S, 0, "deny", "10.0.0.1");
            run(journal);
        }
        assertEquals(List.of("fire"), kinds());
        assertEquals("user.2", firings.get(0).ruleId());
        RuleStatus error = engine.statuses().stream().filter(s -> s.ruleId().equals("user.1")).findFirst().orElseThrow();
        assertEquals(RuleStatus.State.ERROR, error.state());
        assertTrue(error.error().orElseThrow().contains("AL-D21"));
    }

    @Test
    void sameVersionKeepsWindowAcrossSnapshotsNewVersionResets() throws Exception {
        String v1 = TestRecords.rule("fw.keep", 1, DENY, "1m", 3, "[]", 60, "null", "null");
        apply(10_000, v1);
        try (TestJournal journal = new TestJournal(base)) {
            journal.firewall(T0 * S, 0, "deny", "10.0.0.1");
            journal.firewall(T0 * S, 0, "deny", "10.0.0.1");
            run(journal);
        }
        // 임계만 바뀐 덮어쓰기(같은 판): 창을 이어 센다 → 세 번째에서 발동.
        engine.apply(RuleSnapshotReader.read(TestRecords.snapshot(2, 10_000,
                TestRecords.rule("fw.keep", 1, DENY, "1m", 3, "[]", 120, "null", "null"))));
        try (TestJournal journal = new TestJournal(base.resolve("b"))) {
            journal.firewall((T0 + 1) * S, 0, "deny", "10.0.0.1");
            run(journal);
        }
        assertEquals(List.of("fire"), kinds());
        // 판이 바뀌면 버리고 새로 센다(§2).
        engine.apply(RuleSnapshotReader.read(TestRecords.snapshot(3, 10_000,
                TestRecords.rule("fw.keep", 2, DENY, "1m", 3, "[]", 120, "null", "null"))));
        assertEquals(0, engine.statuses().get(0).keysTracked());
    }

    private List<String> kinds() {
        return firings.stream().map(f -> f.kind().wire).collect(Collectors.toList());
    }
}
