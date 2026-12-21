package dev.clipsplatform.data.alerting;

// 발동 묶음 읽기(alerting.yaml FiringBatch): 모양 검사, 상한, 적대적 묶음 키 값 자르기, 묶음 키 정규화.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class FiringTest {

    static String firing(String id, String kind, String groupValue) {
        return "{\"firing_id\":\"" + id + "\",\"kind\":\"" + kind + "\",\"rule_id\":\"fw.mass_block_same_src\","
                + "\"rule_version\":1,\"tenant_id\":0,\"scope_id\":\"0\",\"group_values\":[{\"field\":\"src_ip\","
                + "\"value\":\"" + groupValue + "\"}],\"count\":1000,\"first_recv_time\":\"2026-12-21T01:00:00Z\","
                + "\"last_recv_time\":\"2026-12-21T01:00:30.5Z\",\"evaluated_at\":\"2026-12-21T01:00:30.6Z\","
                + "\"future_field\":true}";
    }

    static String batch(String... firings) {
        return "{\"process\":\"realtime\",\"sent_at\":\"2026-12-21T01:00:31Z\",\"rule_revision\":3,\"firings\":["
                + String.join(",", firings) + "]}";
    }

    @Test
    void readsBatchAndIgnoresUnknownFields() throws Rejection {
        List<Firing> firings = Firing.parseBatch(batch(firing("f-1", "fire", "10.0.0.1")));
        assertEquals(1, firings.size());
        Firing firing = firings.get(0);
        assertEquals(Firing.Kind.FIRE, firing.kind());
        assertEquals(1000, firing.count());
        assertEquals("src_ip=10.0.0.1", firing.groupKey());
        assertEquals(500_000_000, firing.lastRecvTime().getNano());
    }

    @Test
    void rejectsBadShape() {
        assertEquals(400, assertThrows(Rejection.class, () -> Firing.parseBatch("[]")).status());
        assertEquals(400, assertThrows(Rejection.class,
                () -> Firing.parseBatch(batch(firing("f-1", "explode", "x")))).status());
        assertEquals(400, assertThrows(Rejection.class,
                () -> Firing.parseBatch(batch(firing("f 1", "fire", "x")))).status());
        assertEquals(400, assertThrows(Rejection.class, () -> Firing.parseBatch(batch())).status());
    }

    @Test
    void rejectsTooManyFirings() {
        String[] many = new String[Firing.MAX_FIRINGS + 1];
        for (int i = 0; i < many.length; i++) {
            many[i] = firing("f-" + i, "update", "x");
        }
        assertEquals(413, assertThrows(Rejection.class, () -> Firing.parseBatch(batch(many))).status());
    }

    @Test
    void truncatesHostileGroupValue() throws Rejection {
        String hostile = "a".repeat(5000);
        Firing firing = Firing.parseBatch(batch(firing("f-1", "fire", hostile))).get(0);
        assertEquals(Firing.MAX_GROUP_VALUE_CHARS, firing.groupValues().get(0).value().length());
    }

    @Test
    void replacesNulThatPostgresCannotStore() throws Rejection {
        Firing firing = Firing.parseBatch(batch(firing("f-1", "fire", "a\\u0000b"))).get(0);
        assertEquals("a�b", firing.groupValues().get(0).value());
    }

    @Test
    void groupKeyEscapesSeparators() throws Rejection {
        // "a|b=c" 하나와 "a" + "b=c" 둘이 같은 키가 되면 다른 묶음이 한 알람에 섞인다.
        Firing one = Firing.parseBatch(batch(firing("f-1", "fire", "a|src_ip=b"))).get(0);
        assertTrue(one.groupKey().contains("\\|"));
        Firing other = Firing.parseBatch(batch(firing("f-2", "fire", "a"))).get(0);
        assertNotEquals(one.groupKey(), other.groupKey());
    }
}
