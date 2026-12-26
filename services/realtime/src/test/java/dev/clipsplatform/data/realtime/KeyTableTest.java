package dev.clipsplatform.data.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** 1초 칸 미끄럼 창과 키 표(alerting.md §4.3.2). */
class KeyTableTest {

    private static int insert(KeyTable table, String key, long second) {
        byte[] bytes = key.getBytes(StandardCharsets.UTF_8);
        return table.findOrInsert(bytes, bytes.length, TextView.hash(bytes, 0, bytes.length), second);
    }

    @Test
    void slidingWindowDropsOldSeconds() {
        KeyTable table = new KeyTable(60, 100, new MemoryBudget(1L << 30));
        int entry = insert(table, "a", 1000);
        for (int s = 0; s < 60; s++) {
            assertTrue(table.add(entry, 1000 + s));
        }
        assertEquals(60, table.sum[entry]);
        table.add(entry, 1060);
        assertEquals(60, table.sum[entry], "1000초 칸이 빠지고 1060초 칸이 들어온다");
        table.advance(entry, 1100);
        assertEquals(20, table.sum[entry]);
        table.advance(entry, 5000);
        assertEquals(0, table.sum[entry], "창보다 오래 쉬면 통째로 비운다");
        assertFalse(table.add(entry, 4000), "창보다 오래된 초는 세지 않는다");
    }

    @Test
    void emptyTableHoldsNoBudgetAndFirstKeyIsWithinBudget() {
        // 첫 표도 예산 안에서 잡는다: 빈 표는 예산을 쥐지 않고, 예산이 모자라면 첫 키를 세지 않는다(-1 = key_limit_exceeded).
        MemoryBudget budget = new MemoryBudget(1000);
        KeyTable table = new KeyTable(900, 100, budget);
        assertEquals(0, budget.used());
        assertEquals(-1, insert(table, "a", 100), "15분 창 16칸(약 60 KB)은 1000바이트 예산에 들어가지 않는다");
        assertEquals(0, budget.used());

        MemoryBudget roomy = new MemoryBudget(1L << 20);
        KeyTable fits = new KeyTable(900, 100, roomy);
        assertTrue(insert(fits, "a", 100) >= 0);
        assertTrue(roomy.used() > 0 && roomy.used() <= roomy.limit());
        fits.release();
        assertEquals(0, roomy.used());
    }

    @Test
    void loweredKeyLimitAppliesToNewKeys() {
        KeyTable table = new KeyTable(10, 100, new MemoryBudget(1L << 30));
        for (int i = 0; i < 5; i++) {
            assertTrue(insert(table, "k" + i, 100) >= 0);
        }
        table.keyLimit(5);
        assertTrue(table.full());
        assertEquals(-1, insert(table, "k-new", 100), "내린 상한이 새 키에 걸린다");
        assertTrue(insert(table, "k1", 100) >= 0, "있는 키는 그대로 센다");
        table.keyLimit(10);
        assertTrue(insert(table, "k-new", 100) >= 0, "올린 상한도 따른다");
    }

    @Test
    void growsAndCompactsDeadKeys() {
        MemoryBudget budget = new MemoryBudget(1L << 30);
        KeyTable table = new KeyTable(10, 10_000, budget);
        for (int i = 0; i < 1000; i++) {
            int entry = insert(table, "key-" + i, 100);
            table.add(entry, 100);
        }
        assertEquals(1000, table.size());
        long grown = budget.used();
        int alive = insert(table, "key-7", 100);
        table.fired[alive] = true;
        assertEquals(999, table.compact(200), "창이 빈 키를 치운다 — 발동 상태인 키는 남긴다");
        assertEquals(1, table.size());
        assertTrue(budget.used() < grown, "치우면 예산을 돌려준다");
        byte[] key = "key-7".getBytes(StandardCharsets.UTF_8);
        assertTrue(table.find(key, key.length, TextView.hash(key, 0, key.length)) >= 0);
        table.release();
        assertEquals(0, budget.used());
    }

    @Test
    void memoryBudgetStopsNewKeys() {
        MemoryBudget budget = new MemoryBudget(256 * 1024);
        KeyTable table = new KeyTable(900, 1_000_000, budget);
        int inserted = 0;
        for (int i = 0; i < 10_000; i++) {
            if (insert(table, "k" + i, 1) >= 0) {
                inserted++;
            }
        }
        assertTrue(inserted < 10_000 && inserted > 0, "예산 안에서만 커진다: " + inserted);
        assertTrue(budget.used() <= 256 * 1024 + 64 * 1024, "예산을 크게 넘지 않는다: " + budget.used());
    }
}
