package dev.clipsplatform.data.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** 스냅샷 적용 규칙(realtime-alerting.md §2). */
class RuleSnapshotReaderTest {

    private static final String DENY = TestRecords.eq("action", "string", "deny");

    @Test
    void readsRulesAndKeyLimit() throws Exception {
        RuleSet set = RuleSnapshotReader.read(TestRecords.snapshot(7, 500,
                TestRecords.rule("fw.a", 2, DENY, "15m", 10, "[\"src_ip\",\"dst_port\"]", 900, DENY, "[1,2]")));
        assertEquals(7, set.revision());
        assertEquals(500, set.keyLimit());
        assertEquals(1, set.rules().size());
        assertEquals(900, set.rules().get(0).windowSeconds);
        assertTrue(set.errors().isEmpty());
    }

    @Test
    void digestMismatchRejectsWholeSnapshot() {
        String body = TestRecords.snapshot(1, 10, TestRecords.rule("fw.a", 1, DENY, "1m", 1, "[]", 60, "null", "null"));
        String tampered = body.replace("\"count_gte\":1", "\"count_gte\":2");
        RuleSnapshotReader.SnapshotRejected e = assertThrows(RuleSnapshotReader.SnapshotRejected.class,
                () -> RuleSnapshotReader.read(tampered));
        assertTrue(e.getMessage().contains("digest_mismatch"));
    }

    @Test
    void outOfRangeRulesBecomeErrorsOnly() throws Exception {
        RuleSet set = RuleSnapshotReader.read(TestRecords.snapshot(1, 10,
                TestRecords.rule("fw.long", 1, DENY, "16m", 1, "[]", 60, "null", "null"),
                TestRecords.rule("fw.list", 1, DENY, "1m", 1, "[\"no_such\"]", 60, "null", "null"),
                TestRecords.rule("fw.ok", 1, DENY, "1m", 1, "[]", 60, "null", "null")));
        assertEquals(1, set.rules().size());
        assertEquals("fw.ok", set.rules().get(0).ruleId);
        assertEquals(2, set.errors().size());
        assertTrue(set.errors().stream().allMatch(s -> s.state() == RuleStatus.State.ERROR));
    }

    @Test
    void windowNotation() throws Exception {
        assertEquals(30, RuleSnapshotReader.windowSeconds("30s"));
        assertEquals(300, RuleSnapshotReader.windowSeconds("5m"));
        assertThrows(FilterCompiler.RuleRejected.class, () -> RuleSnapshotReader.windowSeconds("1h"));
        assertThrows(FilterCompiler.RuleRejected.class, () -> RuleSnapshotReader.windowSeconds("05m"));
        assertThrows(FilterCompiler.RuleRejected.class, () -> RuleSnapshotReader.windowSeconds("5x"));
    }
}
