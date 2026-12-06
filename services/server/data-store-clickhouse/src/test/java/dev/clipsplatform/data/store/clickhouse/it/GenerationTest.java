package dev.clipsplatform.data.store.clickhouse.it;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.store.RecordBatch;
import dev.clipsplatform.data.store.StoredRecord;
import dev.clipsplatform.data.store.WriteStatus;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreWriter;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * 멱등 키 {@code (stream, generation, offset)}(store-writer.md §4.1·§4.7·§4.8, C7)를 Java writer로 본다: Journal을 다시
 * 만들어(새 세대) offset이 0부터 다시 시작해도 새 레코드가 모두 들어가고, 같은 세대의 재전송은 걸러지고, 빈 세대 행(이 변경 전
 * 데이터)은 "이미 넣음"이다.
 */
@Tag("clickhouse")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GenerationTest {

    private static final String GEN_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String GEN_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    private ClickHouseConnection connection;
    private List<TestRecords.Rec> records;

    @BeforeAll
    void load() throws Exception {
        connection = ClickHouseIt.connection();
        ClickHouseIt.recreate(connection);
        records = TestRecords.generate(60, 20261207L).stream().filter(r -> r.tenant() == 0).limit(20).toList();
    }

    @AfterAll
    void cleanUp() throws Exception {
        ClickHouseIt.drop(connection);
    }

    /** 레코드를 offset 0부터 다시 매긴다 — 새 Journal이다. */
    private List<StoredRecord> renumbered(int from, int count) {
        List<StoredRecord> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            TestRecords.Rec r = records.get(i);
            out.add(new TestRecords.Rec(from + i, r.eventMicros(), r.recvMicros(), r.tenant(), r.site(), r.device(),
                    r.deviceType(), r.module(), r.values(), r.raw()));
        }
        return out;
    }

    private record GenBatch(String generation, List<StoredRecord> records) implements RecordBatch {
        @Override
        public String stream() {
            return "received";
        }

        @Override
        public long firstOffset() {
            return records.get(0).offset();
        }

        @Override
        public long nextOffset() {
            return records.get(records.size() - 1).offset() + 1;
        }

        @Override
        public int schemaVersionHint() {
            return FieldIds.SCHEMA_VERSION;
        }
    }

    private void write(String generation, List<StoredRecord> recs) throws Exception {
        // 매번 새 writer = 재기동(재시작 확인을 다시 한다).
        ClickHouseStoreWriter writer = new ClickHouseStoreWriter(connection,
                ClickHouseStoreSettings.from(ClickHouseIt.properties()), StorageLayout.load(), Clock.systemUTC());
        assertEquals(WriteStatus.OK, writer.write(new GenBatch(generation, recs)).status());
    }

    private long rows(String where) throws Exception {
        long total = 0;
        for (StorageLayout.Table table : StorageLayout.load().tables()) {
            total += Long.parseLong(connection.execute("SELECT count() FROM `" + table.name() + "` WHERE " + where).strip());
        }
        return total;
    }

    @Test
    void newGenerationIsNotHiddenByOldOffsets() throws Exception {
        write(GEN_A, renumbered(0, 10));
        write(GEN_A, renumbered(0, 10)); // 같은 세대 재전송: 걸러진다
        write(GEN_B, renumbered(0, 10)); // 새 Journal: offset이 겹쳐도 모두 들어간다
        assertEquals(10, rows("journal_generation = '" + GEN_A + "'"));
        assertEquals(10, rows("journal_generation = '" + GEN_B + "'"));
        // 이행 규칙: 빈 세대 행(offset 100)은 세대 C의 offset 100을 가로막고, 101은 들어간다.
        write("", renumbered(100, 1));
        write("cccccccccccccccccccccccccccccccc", renumbered(100, 2));
        assertEquals(1, rows("journal_offset = 100"));
        assertEquals(1, rows("journal_offset = 101 AND journal_generation = 'cccccccccccccccccccccccccccccccc'"));
    }
}
