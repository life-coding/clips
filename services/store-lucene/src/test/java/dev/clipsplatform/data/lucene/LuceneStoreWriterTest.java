package dev.clipsplatform.data.lucene;

// StoreWriter 계약(spec/interfaces/store-writer.md): 지속 위치는 커밋된 것까지만, 멱등, 거절은 PARTIAL, 보관 삭제.
// 완료 기준 "store-lucene을 죽였다 살리면 커밋 지점부터 다시 받고 중복이 생기지 않는다"를 여기서 증명한다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.store.FieldType;
import dev.clipsplatform.data.store.StoredRecord;
import dev.clipsplatform.data.store.WriteResult;
import dev.clipsplatform.data.store.WriteStatus;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.apache.lucene.document.LongPoint;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.MatchAllDocsQuery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LuceneStoreWriterTest {

    @TempDir
    Path dir;

    private final FieldCatalog catalog = Dataset.catalog();

    /** offset마다 레코드 하나. 내용은 같아도 된다 — 멱등 키는 내용이 아니라 offset이다(store-writer.md §4.1). */
    private List<TestRecord> records(long from, long to) {
        List<TestRecord> out = new ArrayList<>();
        for (long offset = from; offset < to; offset++) {
            out.add(TestRecord.builder(catalog, offset, 0, 1, "2026-11-30T23:00:00Z")
                    .set("action", "deny").set("bytes", offset).build());
        }
        return out;
    }

    @Test
    @DisplayName("버퍼형: write는 커밋된 위치만 지속됐다고 알리고, flush가 올린다")
    void durableOnlyAfterCommit() throws Exception {
        try (LuceneFixture fixture = new LuceneFixture(dir, catalog)) {
            WriteResult first = fixture.writer.write(TestRecord.Batch.of(records(0, 5)));
            assertEquals(WriteStatus.OK, first.status());
            assertEquals(0, first.durableNextOffset(), "커밋 전이면 아무것도 지속되지 않았다");
            assertEquals(5, first.written());
            WriteResult second = fixture.writer.write(TestRecord.Batch.of(records(5, 8)));
            assertEquals(0, second.durableNextOffset(), "앞 배치도 아직 버퍼에 있으면 그 배치의 시작이다");
            assertEquals(8, fixture.writer.flush().durableNextOffset());
            assertEquals(8, fixture.writer.write(TestRecord.Batch.of(records(8, 9))).durableNextOffset());
            assertTrue(fixture.writer.info().idempotent());
        }
    }

    @Test
    @DisplayName("강제 종료 뒤 재시작: 커밋 지점부터 다시 받아도 offset마다 문서는 정확히 하나다")
    void restartWithoutDuplicates() throws Exception {
        // 1회차: 0~9를 넣고 0~5만 커밋했다. 6~9는 버퍼에만 있다가 강제 종료(rollback)로 사라진다.
        LuceneFixture first = new LuceneFixture(dir, catalog);
        first.writer.write(TestRecord.Batch.of(records(0, 6)));
        first.writer.flush();
        first.writer.write(TestRecord.Batch.of(records(6, 10)));
        first.index.rollback();

        // 2회차: 런너의 offset 파일은 색인 커밋보다 뒤처질 수 있다(멱등 구현은 커밋 주기가 길다, §4.3).
        // 런너가 커밋한 3부터 다시 준다 → 3~5는 이미 있으니 건너뛰고 6~11만 넣어야 한다.
        try (LuceneFixture second = new LuceneFixture(dir, catalog)) {
            WriteResult replay = second.writer.write(TestRecord.Batch.of(records(3, 12)));
            assertEquals(WriteStatus.OK, replay.status());
            assertEquals(6, replay.written());
            assertEquals(6, replay.durableNextOffset(), "받은 것보다 크게 알리지 않고, 커밋된 6까지만 알린다");
            assertEquals(3, second.writer.duplicatesSkipped());
            // 같은 배치를 다시 받아도(런너 재시도) 중복이 생기지 않는다.
            second.writer.write(TestRecord.Batch.of(records(3, 12)));
            assertEquals(12, second.writer.flush().durableNextOffset());
            assertExactlyOncePerOffset(second, 12);
        }
    }

    @Test
    @DisplayName("재시작 직후 런너가 색인 커밋보다 앞에서 시작하면 받은 위치까지만 지속됐다고 알린다")
    void neverReportsBeyondHandedOut() throws Exception {
        try (LuceneFixture first = new LuceneFixture(dir, catalog)) {
            first.writer.write(TestRecord.Batch.of(records(0, 10)));
            first.writer.flush();
        }
        try (LuceneFixture second = new LuceneFixture(dir, catalog)) {
            assertEquals(0, second.writer.flush().durableNextOffset(), "아무것도 받지 않았으면 0(무시된다)");
            WriteResult replay = second.writer.write(TestRecord.Batch.of(records(4, 7)));
            assertEquals(0, replay.written());
            assertEquals(7, replay.durableNextOffset());
            assertExactlyOncePerOffset(second, 10);
        }
    }

    @Test
    @DisplayName("영구히 넣을 수 없는 레코드는 PARTIAL로 이유와 함께 알리고 나머지는 넣는다")
    void rejectsWithReason() throws Exception {
        try (LuceneFixture fixture = new LuceneFixture(dir, catalog)) {
            List<TestRecord> batch = new ArrayList<>(records(0, 1));
            batch.add(TestRecord.builder(catalog, 1, 0, 1, "2026-11-30T23:00:00Z")
                    .raw(123_456_789, FieldType.STRING, "x").build());
            batch.add(TestRecord.builder(catalog, 2, 0, 1, "2026-11-30T23:00:00Z")
                    .set("tags", List.of("x".repeat(LuceneFields.MAX_TERM_BYTES + 1))).build());
            batch.add(TestRecord.builder(catalog, 3, 0, 1, "2026-11-30T23:00:00Z")
                    // bytes는 int64인데 문자열이 왔다.
                    .raw(dev.clipsplatform.data.schema.FieldIds.BYTES, FieldType.STRING, "100").build());
            batch.add(TestRecord.builder(catalog, 4, 0, 1, "2026-11-30T23:00:00Z")
                    .set("user", "x".repeat(LuceneFields.MAX_TERM_BYTES + 1)).build());
            batch.addAll(records(5, 6));
            WriteResult result = fixture.writer.write(TestRecord.Batch.of(batch));
            assertEquals(WriteStatus.PARTIAL, result.status());
            assertEquals(2, result.written());
            assertEquals(List.of(1L, 2L, 3L, 4L), result.rejected().stream().map(r -> r.offset()).toList());
            assertTrue(result.rejected().get(0).reason().contains("field_id"));
            assertTrue(result.rejected().get(1).reason().contains("tags"), "목록 원소도 용어 상한을 본다");
            assertTrue(result.rejected().get(2).reason().contains("bytes"));
            assertTrue(result.rejected().get(3).reason().contains("상한"));
            assertEquals(6, fixture.writer.flush().durableNextOffset());
            assertEquals(4, fixture.writer.recordsRejected());
        }
    }

    @Test
    @DisplayName("목록 필드(str_list·i64_list)가 있는 레코드를 거절하지 않고 넣고, 원소 순서 그대로 돌려준다 (C4 후)")
    void storesListFields() throws Exception {
        try (LuceneFixture fixture = new LuceneFixture(dir, catalog)) {
            WriteResult result = fixture.writer.write(TestRecord.Batch.of(List.of(
                    TestRecord.builder(catalog, 0, 0, 1, "2026-11-30T23:00:00Z")
                            .set("tags", List.of("b", "a", "b", "")).set("codes", List.of(3L, -7L)).build(),
                    TestRecord.builder(catalog, 1, 0, 1, "2026-11-30T23:00:01Z")
                            .set("tags", List.of()).set("codes", List.of()).build())));
            assertEquals(WriteStatus.OK, result.status());
            assertEquals(2, result.written());
            assertTrue(result.rejected().isEmpty());
            fixture.writer.flush();
            var query = dev.clipsplatform.data.query.ir.IrReader.readSearchQuery(
                    dev.clipsplatform.data.query.json.Json.parse("{\"version\":\"v0\",\"time_range\":{"
                            + "\"from\":\"2026-11-30T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"},"
                            + "\"sort\":[{\"field\":\"event_time\",\"order\":\"asc\"}],"
                            + "\"fields\":[\"tags\",\"codes\"]}"), "/ir");
            Results.Search rows = Results.search(fixture.engine, query, Results.context(0));
            assertEquals(2, rows.rows().size());
            assertTrue(rows.rows().get(0).contains("codes=INT64_LIST:[3, -7]"), rows.rows().get(0));
            assertTrue(rows.rows().get(0).contains("tags=STRING_LIST:[b, a, b, ]"), rows.rows().get(0));
            assertTrue(rows.rows().get(1).contains("codes=INT64_LIST:[]"), rows.rows().get(1));
        }
    }

    @Test
    @DisplayName("보관: event_time이 기간보다 오래된 문서만 지우고, 커밋 뒤에 사라진다")
    void retention() throws Exception {
        try (LuceneIndex index = LuceneIndex.open(dir, LuceneFixture.NO_PERIODIC_REFRESH)) {
            LuceneStoreWriter writer = new LuceneStoreWriter(index, catalog, Duration.ofDays(7));
            List<TestRecord> batch = List.of(
                    TestRecord.builder(catalog, 0, 0, 1, "2026-11-01T00:00:00Z").build(),
                    TestRecord.builder(catalog, 1, 0, 1, "2026-11-20T00:00:00Z").build(),
                    TestRecord.builder(catalog, 2, 0, 1, "2026-11-29T00:00:00Z").build());
            writer.write(TestRecord.Batch.of(batch));
            writer.flush();
            var result = writer.applyRetention(Instant.parse("2026-12-01T00:00:00Z"));
            assertEquals(2, result.deletedRecords());
            assertTrue(!result.more());
            writer.flush();
            IndexSearcher searcher = index.acquire();
            try {
                assertEquals(1, searcher.count(MatchAllDocsQuery.INSTANCE));
            } finally {
                index.release(searcher);
            }
            assertEquals(0, writer.applyRetention(Instant.parse("2026-12-01T00:00:00Z")).deletedRecords());
        }
    }

    /** 세대를 붙인 배치. */
    private record GenBatch(String generation, List<StoredRecord> records) implements dev.clipsplatform.data.store.RecordBatch {
        @Override
        public String stream() {
            return LuceneStoreWriter.STREAM;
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
            return 1;
        }
    }

    private List<StoredRecord> genRecords(int from, int count) {
        List<StoredRecord> out = new java.util.ArrayList<>();
        for (int i = 0; i < count; i++) {
            out.add(TestRecord.builder(catalog, from + i, 0, 1, "2026-11-29T00:00:00Z").build());
        }
        return out;
    }

    @Test
    @DisplayName("Journal을 다시 만들어(새 세대) offset이 0부터 다시 와도 모두 넣는다. 같은 세대 재전송·세대 없는 옛 색인은 거른다(C7)")
    void newGenerationIsNotHiddenByOldHighWaterMark() throws Exception {
        long count;
        // 1. 세대를 적기 전 색인(빈 세대)으로 offset 0..9를 넣는다.
        try (LuceneIndex index = LuceneIndex.open(dir, LuceneFixture.NO_PERIODIC_REFRESH)) {
            LuceneStoreWriter writer = new LuceneStoreWriter(index, catalog, Duration.ofDays(36_500));
            writer.write(new GenBatch("", genRecords(0, 10)));
            writer.flush();
        }
        // 2. 이행: 세대 A(지금 쓰는 Journal이 이행 때 받은 세대)가 재시작 구간 5..12를 다시 준다 — 빈 세대 행이 "이미 넣음"이라
        //    5..9는 걸러지고 10..12만 들어간다(store-writer.md §4.8).
        try (LuceneIndex index = LuceneIndex.open(dir, LuceneFixture.NO_PERIODIC_REFRESH)) {
            LuceneStoreWriter writer = new LuceneStoreWriter(index, catalog, Duration.ofDays(36_500));
            writer.write(new GenBatch("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", genRecords(5, 8)));
            writer.flush();
            // 같은 세대 재전송: 걸러진다.
            writer.write(new GenBatch("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", genRecords(0, 13)));
            writer.flush();
        }
        // 3. Journal을 지우고 다시 만들었다(세대 B): offset 0부터 다시 온 6건이 모두 들어간다. 재기동 뒤에도 세대가 커밋에 남는다.
        try (LuceneIndex index = LuceneIndex.open(dir, LuceneFixture.NO_PERIODIC_REFRESH)) {
            assertEquals("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", index.committedGenerationAtOpen());
            LuceneStoreWriter writer = new LuceneStoreWriter(index, catalog, Duration.ofDays(36_500));
            writer.write(new GenBatch("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", genRecords(0, 6)));
            writer.flush();
            IndexSearcher searcher = index.acquire();
            try {
                count = searcher.count(MatchAllDocsQuery.INSTANCE);
            } finally {
                index.release(searcher);
            }
        }
        assertEquals(10 + 3 + 6, count, "빈 세대 10 + 세대 A 새 3 + 세대 B 6");
        try (LuceneIndex index = LuceneIndex.open(dir, LuceneFixture.NO_PERIODIC_REFRESH)) {
            assertEquals("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", index.committedGenerationAtOpen());
            assertEquals(6, index.committedNextOffsetAtOpen());
        }
    }

    private static void assertExactlyOncePerOffset(LuceneFixture fixture, long count) throws IOException {
        IndexSearcher searcher = fixture.index.acquire();
        try {
            assertEquals(count, searcher.count(MatchAllDocsQuery.INSTANCE));
            for (long offset = 0; offset < count; offset++) {
                assertEquals(1, searcher.count(LongPoint.newExactQuery(LuceneFields.SEQ, offset)), "offset " + offset);
            }
        } finally {
            fixture.index.release(searcher);
        }
    }
}
