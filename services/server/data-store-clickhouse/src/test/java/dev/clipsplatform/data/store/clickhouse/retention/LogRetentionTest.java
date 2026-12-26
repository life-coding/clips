package dev.clipsplatform.data.store.clickhouse.retention;

// 원본 보관 기간 보기·미리 보기·바꾸기 (FX11, system.yaml §7). 저장소는 가짜다 — 표 정의(TTL)와 일 파티션을 손으로 둔다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LogRetentionTest {

    private static final LocalDate TODAY = LocalDate.of(2026, 12, 26);
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-26T09:00:00Z"), ZoneOffset.UTC);

    private FakeStore store;
    private LogRetention retention;

    @BeforeEach
    void setUp() {
        store = new FakeStore();
        StorageLayout layout = StorageLayout.load();
        for (StorageLayout.Table table : layout.tables()) {
            store.ttl.put(table.name(), table.retentionDays());
        }
        // traffic: 100일 전·50일 전·오늘. threat: 10일 전만.
        store.parts.add(new LogRetention.Partition("log_traffic", TODAY.minusDays(100), 1000, 10));
        store.parts.add(new LogRetention.Partition("log_traffic", TODAY.minusDays(50), 2000, 20));
        store.parts.add(new LogRetention.Partition("log_traffic", TODAY, 300, 3));
        store.parts.add(new LogRetention.Partition("log_threat", TODAY.minusDays(10), 500, 5));
        retention = new LogRetention(layout, store, CLOCK);
    }

    @Test
    void snapshotReadsTableTtlAndOldestDay() throws IOException {
        LogRetention.Snapshot snapshot = retention.snapshot();
        assertEquals(TODAY, snapshot.today());
        LogRetention.Group traffic = group(snapshot, "traffic");
        assertEquals("log_traffic", traffic.table());
        assertEquals(OptionalInt.of(90), traffic.retentionDays());
        assertEquals(90, traffic.defaultDays());
        assertEquals(TODAY.minusDays(100), traffic.oldestDay().orElseThrow());
        assertEquals(OptionalLong.of(100), traffic.retainedDays(TODAY), "TTL 병합 전이면 설정보다 클 수 있다");
        assertEquals(3300, traffic.bytes());
        LogRetention.Group threat = group(snapshot, "threat");
        assertEquals(OptionalLong.of(10), threat.retainedDays(TODAY), "보관 180일인데 10일치뿐 — 화면이 보인다");
        assertTrue(group(snapshot, "raw").oldestDay().isEmpty(), "데이터가 없는 묶음");
        // 바꾼 TTL을 읽는다(빌드 기본값이 아니라).
        store.ttl.put("log_traffic", 30);
        assertEquals(OptionalInt.of(30), group(retention.snapshot(), "traffic").retentionDays());
        assertEquals(List.of("1m", "1h", "1d"), snapshot.rollups().stream().map(LogRetention.Rollup::interval).toList());
    }

    @Test
    void previewCountsDaysOlderThanNewHorizon() throws IOException {
        LogRetention.Preview preview = retention.preview(Map.of("traffic", 60, "threat", 365));
        LogRetention.Change traffic = preview.changes().get(1);
        assertEquals("traffic", traffic.group());
        assertEquals(TODAY.minusDays(60), traffic.keepFromDay());
        assertEquals(1, traffic.deleteDays(), "100일 전만 지운다(50일 전은 남는다)");
        assertEquals(1000, traffic.deleteBytes());
        assertEquals(0, preview.changes().get(0).deleteDays(), "늘리면 지울 것이 없다");
        assertEquals(1000, preview.deleteBytes());
        assertTrue(store.altered.isEmpty(), "미리 보기는 바꾸지 않는다");
    }

    @Test
    void shrinkThatDeletesNeedsConfirmation() throws Exception {
        LogRetention.ConfirmRequired e = assertThrows(LogRetention.ConfirmRequired.class,
                () -> retention.update(Map.of("traffic", 30), false, preview -> { }));
        assertEquals(2, e.preview().deleteDays());
        assertEquals(3000, e.preview().deleteBytes());
        assertTrue(store.altered.isEmpty(), "확인 없이는 아무것도 바꾸지 않는다");

        List<LogRetention.Preview> audited = new ArrayList<>();
        LogRetention.Preview done = retention.update(Map.of("traffic", 30), true, audited::add);
        assertEquals(Map.of("log_traffic", 30), store.altered);
        assertEquals(List.of(done), audited, "적용 전에 감사를 부른다");
    }

    @Test
    void growNeedsNoConfirmationAndUnchangedGroupsAreSkipped() throws Exception {
        List<LogRetention.Preview> audited = new ArrayList<>();
        LogRetention.Preview done = retention.update(Map.of("traffic", 365, "threat", 180), false, audited::add);
        assertEquals(List.of("traffic"), done.changes().stream().map(LogRetention.Change::group).toList(),
                "지금과 같은 묶음(threat 180)은 적용하지 않는다");
        assertEquals(Map.of("log_traffic", 365), store.altered);

        audited.clear();
        store.altered.clear();
        store.ttl.put("log_traffic", 365);
        assertTrue(retention.update(Map.of("traffic", 365), false, audited::add).changes().isEmpty());
        assertTrue(audited.isEmpty(), "바뀐 것이 없으면 감사도 없다");
    }

    @Test
    void auditFailureAppliesNothing() {
        assertThrows(IllegalStateException.class, () -> retention.update(Map.of("traffic", 365), false, preview -> {
            throw new IllegalStateException("감사 저장소가 없다");
        }));
        assertTrue(store.altered.isEmpty());
    }

    @Test
    void applyFailureReportsWhatWasApplied() {
        store.failOn = "log_traffic";
        LogRetention.ApplyFailed e = assertThrows(LogRetention.ApplyFailed.class,
                () -> retention.update(Map.of("threat", 365, "traffic", 365), false, preview -> { }));
        assertEquals("traffic", e.failedGroup());
        assertEquals(List.of("threat"), e.applied().stream().map(LogRetention.Change::group).toList());
    }

    @Test
    void rejectsUnknownGroupAndOutOfRange() {
        LogRetention.Rejected e = assertThrows(LogRetention.Rejected.class,
                () -> retention.preview(Map.of("nope", 30, "traffic", 0, "threat", 3651)));
        assertEquals(List.of("nope", "threat", "traffic"), new ArrayList<>(e.fields().keySet()));
        assertThrows(LogRetention.Rejected.class, () -> retention.preview(Map.of()));
        assertFalse(retention.groupNames().isEmpty());
    }

    @Test
    void ttlDaysReadsBothForms() {
        assertEquals(OptionalInt.of(90), LogRetention.ttlDays("MergeTree ORDER BY x TTL toDateTime(event_time) + toIntervalDay(90) SETTINGS"));
        assertEquals(OptionalInt.of(7), LogRetention.ttlDays("TTL toDateTime(event_time) + INTERVAL 7 DAY"));
        assertEquals(OptionalInt.empty(), LogRetention.ttlDays("MergeTree ORDER BY x"));
    }

    private static LogRetention.Group group(LogRetention.Snapshot snapshot, String name) {
        return snapshot.logs().stream().filter(g -> g.group().equals(name)).findFirst().orElseThrow();
    }

    /** 표 정의는 생성 DDL 모양의 글자로 만든다(ClickHouse가 고쳐 적은 모양). */
    private static final class FakeStore implements LogRetention.Store {
        final Map<String, Integer> ttl = new TreeMap<>();
        final List<LogRetention.Partition> parts = new ArrayList<>();
        final Map<String, Integer> altered = new LinkedHashMap<>();
        String failOn = "";

        @Override
        public Map<String, String> definitions(Collection<String> tables) {
            Map<String, String> out = new TreeMap<>();
            for (String table : tables) {
                if (ttl.containsKey(table)) {
                    out.put(table, "MergeTree PARTITION BY toYYYYMMDD(event_time) TTL toDateTime(event_time) + toIntervalDay("
                            + ttl.get(table) + ") SETTINGS index_granularity = 8192");
                }
            }
            return out;
        }

        @Override
        public List<LogRetention.Partition> partitions(Collection<String> tables) {
            return parts.stream().filter(p -> tables.contains(p.table())).toList();
        }

        @Override
        public void modifyTtl(String table, int days) throws IOException {
            if (table.equals(failOn)) {
                throw new IOException("ClickHouse가 거절했다");
            }
            altered.put(table, days);
        }
    }
}
