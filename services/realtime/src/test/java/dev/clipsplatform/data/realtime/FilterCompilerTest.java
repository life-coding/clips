package dev.clipsplatform.data.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.journal.JournalRecordBuilder;
import dev.clipsplatform.data.journal.JournalRecordView;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.schema.FieldIds;
import org.junit.jupiter.api.Test;

/** IR 의미 규칙(spec/ir/README.md §3)과 realtime 범위(alerting.md §4.3.2). */
class FilterCompilerTest {

    private final TextView text = new TextView();

    private static Condition compile(String json) throws Exception {
        return FilterCompiler.compile(IrReader.readFilter(Json.parse(json), ""));
    }

    private static JournalRecordView deny(String action, String srcIp) throws Exception {
        return TestRecords.view(TestRecords.firewall(new JournalRecordBuilder(), 1_000_000L, 0, action, srcIp));
    }

    @Test
    void ciStringEqualityFoldsCase() throws Exception {
        Condition condition = compile(TestRecords.eq("action", "string", "DENY"));
        assertTrue(condition.test(deny("deny", "10.0.0.1"), text), "ci 필드는 대소문자를 접는다(§3.13)");
        assertTrue(condition.test(deny("Deny", "10.0.0.1"), text));
        assertFalse(condition.test(deny("allow", "10.0.0.1"), text));
    }

    @Test
    void nonAsciiValuesUseLocaleRootLowercase() throws Exception {
        Condition condition = compile(TestRecords.eq("action", "string", "ÄRGER"));
        assertTrue(condition.test(deny("ärger", "10.0.0.1"), text));
    }

    @Test
    void missingFieldMakesEveryComparisonFalse() throws Exception {
        JournalRecordView record = deny("deny", "10.0.0.1");
        assertFalse(compile(TestRecords.eq("user", "string", "x")).test(record, text), "§3.1");
        assertFalse(compile("{\"op\":\"ne\",\"field\":\"user\",\"value\":{\"type\":\"string\",\"value\":\"x\"}}")
                .test(record, text), "ne도 값이 없으면 거짓(§3.2)");
        assertTrue(compile("{\"op\":\"not\",\"node\":" + TestRecords.eq("user", "string", "x") + "}")
                .test(record, text), "not+eq는 없으면 참");
        assertFalse(compile("{\"op\":\"exists\",\"field\":\"user\"}").test(record, text));
        assertTrue(compile("{\"op\":\"exists\",\"field\":\"tenant_id\"}").test(record, text), "헤더 칸은 늘 있다");
    }

    @Test
    void ipEqualityRangeAndIn() throws Exception {
        JournalRecordView record = deny("deny", "10.0.0.7");
        assertTrue(compile(TestRecords.eq("src_ip", "ip", "10.0.0.7")).test(record, text));
        assertTrue(compile(TestRecords.eq("src_endpoint.ip", "ip", "10.0.0.7")).test(record, text), "OCSF 별칭");
        assertTrue(compile("{\"op\":\"range\",\"field\":\"src_ip\",\"from\":{\"type\":\"ip\",\"value\":\"10.0.0.0\"},"
                + "\"to\":{\"type\":\"ip\",\"value\":\"10.0.1.0\"}}").test(record, text));
        assertFalse(compile("{\"op\":\"in\",\"field\":\"src_ip\",\"values\":[{\"type\":\"ip\",\"value\":\"::1\"}]}")
                .test(record, text), "IPv4와 IPv6는 같지 않다(§3.7)");
    }

    @Test
    void integerHeaderAndRange() throws Exception {
        JournalRecordView record = deny("deny", "10.0.0.7");
        assertTrue(compile("{\"op\":\"eq\",\"field\":\"dst_port\",\"value\":{\"type\":\"int64\",\"value\":445}}")
                .test(record, text));
        assertTrue(compile("{\"op\":\"range\",\"field\":\"dst_port\",\"from\":{\"type\":\"int64\",\"value\":445}}")
                .test(record, text), "아래 경계 포함이 기본(§3.4)");
        assertFalse(compile("{\"op\":\"range\",\"field\":\"dst_port\",\"to\":{\"type\":\"int64\",\"value\":445}}")
                .test(record, text), "위 경계 제외가 기본");
        assertTrue(compile("{\"op\":\"in\",\"field\":\"device_type\",\"values\":[{\"type\":\"int64\",\"value\":"
                + TestRecords.FIREWALL + "}]}").test(record, text));
    }

    @Test
    void matchAndPrefixWildcard() throws Exception {
        JournalRecordView record = deny("Block-All-Inbound", "10.0.0.7");
        assertTrue(compile("{\"op\":\"contains\",\"field\":\"action\",\"value\":\"all-in\"}").test(record, text));
        assertFalse(compile("{\"op\":\"contains\",\"field\":\"action\",\"value\":\"all-in\",\"case_sensitive\":true}")
                .test(record, text));
        assertTrue(compile("{\"op\":\"ends_with\",\"field\":\"action\",\"value\":\"INBOUND\"}").test(record, text));
        assertTrue(compile("{\"op\":\"wildcard\",\"field\":\"action\",\"pattern\":\"block-*\"}").test(record, text));
        assertFalse(compile("{\"op\":\"wildcard\",\"field\":\"action\",\"pattern\":\"allow*\"}").test(record, text));
    }

    @Test
    void containsIsLinearOnAdversarialInput() throws Exception {
        // "aaaa…a" 안에서 "aaa…ab"를 찾는 최악 입력. KMP라 값 길이에 비례한다.
        String value = "a".repeat(TextView.MAX_TEXT_BYTES);
        JournalRecordView record = TestRecords.view(new JournalRecordBuilder().reset().recvTimeUs(1)
                .addString(FieldIds.USER, value));
        Condition condition = compile("{\"op\":\"contains\",\"field\":\"user\",\"value\":\"" + "a".repeat(1000) + "b\"}");
        long started = System.nanoTime();
        for (int i = 0; i < 100; i++) {
            assertFalse(condition.test(record, text));
        }
        long micros = (System.nanoTime() - started) / 1_000 / 100;
        assertTrue(micros < 5_000, "한 번에 5ms를 넘으면 안 된다: " + micros + "µs");
    }

    @Test
    void outOfRealtimeRangeIsRejected() {
        assertThrows(FilterCompiler.RuleRejected.class,
                () -> compile("{\"op\":\"regex\",\"field\":\"action\",\"pattern\":\"de.*\"}"), "AL-D21");
        assertThrows(FilterCompiler.RuleRejected.class,
                () -> compile("{\"op\":\"wildcard\",\"field\":\"action\",\"pattern\":\"*deny\"}"), "앞 고정만");
        assertThrows(FilterCompiler.RuleRejected.class,
                () -> compile("{\"op\":\"wildcard\",\"field\":\"action\",\"pattern\":\"de?y*\"}"));
        assertThrows(FilterCompiler.RuleRejected.class,
                () -> compile(TestRecords.eq("no_such_field", "string", "x")), "모르는 필드");
        assertThrows(FilterCompiler.RuleRejected.class,
                () -> compile("{\"op\":\"eq\",\"field\":\"dst_port\",\"value\":{\"type\":\"string\",\"value\":\"445\"}}"),
                "타입이 맞지 않는 리터럴");
    }

    @Test
    void evaluationDoesNotAllocatePerRecordForAsciiValues() throws Exception {
        Condition condition = compile("{\"op\":\"and\",\"nodes\":[" + TestRecords.eq("action", "string", "deny")
                + ",{\"op\":\"in\",\"field\":\"src_ip\",\"values\":[{\"type\":\"ip\",\"value\":\"10.0.0.7\"}]},"
                + "{\"op\":\"contains\",\"field\":\"action\",\"value\":\"EN\"}]}");
        JournalRecordView record = deny("DENY", "10.0.0.7");
        for (int i = 0; i < 10_000; i++) {
            condition.test(record, text);
        }
        com.sun.management.ThreadMXBean threads =
                (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
        long thread = Thread.currentThread().threadId();
        long before = threads.getThreadAllocatedBytes(thread);
        boolean all = true;
        for (int i = 0; i < 100_000; i++) {
            all &= condition.test(record, text);
        }
        long allocated = threads.getThreadAllocatedBytes(thread) - before;
        assertTrue(all);
        assertTrue(allocated < 64 * 1024, "레코드마다 할당하면 안 된다(AGENTS.md §5.6): " + allocated + "바이트 / 10만 번");
        assertEquals(TestRecords.FIREWALL, record.deviceType());
    }
}
