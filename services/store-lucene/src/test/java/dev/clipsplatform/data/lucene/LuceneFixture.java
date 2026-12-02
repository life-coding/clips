package dev.clipsplatform.data.lucene;

// 테스트용 색인: 임시 디렉터리에 데이터셋을 넣고 커밋한 뒤 엔진을 연다.

import dev.clipsplatform.data.store.StoreWriteException;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

/** 색인 + 쓰기 + 엔진 묶음. 테스트가 닫는다. */
final class LuceneFixture implements AutoCloseable {

    /** 테스트에서는 주기 새로 고침을 사실상 끈다. 커밋(flush)이 새로 고친다. */
    static final Duration NO_PERIODIC_REFRESH = Duration.ofHours(1);

    final FieldCatalog catalog;
    final LuceneIndex index;
    final LuceneStoreWriter writer;
    final LuceneEngine engine;

    LuceneFixture(Path dir, FieldCatalog catalog) throws IOException {
        this.catalog = catalog;
        this.index = LuceneIndex.open(dir, NO_PERIODIC_REFRESH);
        this.writer = new LuceneStoreWriter(index, catalog, Duration.ofDays(36_500));
        this.engine = new LuceneEngine(index, catalog, () -> true);
    }

    /** 데이터셋을 넣고 커밋한 색인. */
    static LuceneFixture withDataset(Path dir) throws IOException, StoreWriteException {
        FieldCatalog catalog = Dataset.catalog();
        LuceneFixture fixture = new LuceneFixture(dir, catalog);
        fixture.write(Dataset.records(catalog));
        fixture.writer.flush();
        return fixture;
    }

    void write(List<TestRecord> records) throws StoreWriteException {
        writer.write(TestRecord.Batch.of(records));
    }

    @Override
    public void close() throws IOException {
        index.close();
    }
}
