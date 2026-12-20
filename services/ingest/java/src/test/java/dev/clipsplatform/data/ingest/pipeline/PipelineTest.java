package dev.clipsplatform.data.ingest.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.ingest.metrics.ListenerCounters;
import dev.clipsplatform.data.ingest.metrics.Registry;
import dev.clipsplatform.data.ingest.parse.Catalog;
import dev.clipsplatform.data.ingest.parse.ParseTestSupport;
import dev.clipsplatform.data.ingest.parse.Source;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Go 구현의 TestCommitFailureCountsDurablePrefix와 같은 시나리오. */
class PipelineTest {

    /** append는 받지만 Commit이 실패하는 Journal. head는 고정이다 — 앞 요청의 Commit이 이 배치의 앞부분까지 내보낸 상황. */
    private static final class FakeSink implements JournalSink {
        long next;
        final long durableHead;

        FakeSink(long next, long durableHead) {
            this.next = next;
            this.durableHead = durableHead;
        }

        @Override
        public long appendRaw(byte[] record, int off, int len, long eventTimeUs) {
            return next++;
        }

        @Override
        public void commit() throws IOException {
            throw new IOException("journal: 공간이 없다(가짜)");
        }

        @Override
        public long headNextOffset() {
            return durableHead;
        }
    }

    /** HTTP 배치의 Commit이 실패하면 head 앞까지만 지속된 것으로 센다. 나머지 첫 줄이 unprocessed_from_line이 된다. */
    @ParameterizedTest(name = "head={0} → 첫 미지속 줄 {1}")
    @CsvSource({"13, 3", "10, 0"})
    void commitFailureCountsDurablePrefix(long head, int wantFirst) throws Exception {
        Catalog cat = ParseTestSupport.CATALOG;
        Registry reg = new Registry(1, new int[cat.modules().size()], new String[cat.modules().size()],
                c -> Optional.empty(), 1, Catalog.REJECT_REASONS);
        Pipeline p = new Pipeline(cat, new FakeSink(10, head), reg, 1, 2, 1 << 20);
        try {
            Catalog.ParserDef pd = cat.parsers().get(0);
            Source src = new Source(pd, 0, 0, 0, pd.firstDeviceTypeCode(), 0);
            Batch b = p.newBatch(new ListenerCounters("t", "http", 0));
            byte[] line = "LEEF:2.0|v|p|1|event||k=v".getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < 5; i++) {
                b.add(line, 0, line.length, src, 1);
            }
            p.submitWait(b);
            assertTrue(b.error() instanceof IOException, "Commit 오류를 알린다");
            assertEquals(wantFirst, b.firstUnpersistedLine());
        } finally {
            p.close();
        }
    }
}
