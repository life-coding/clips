package dev.clipsplatform.data.lucene;

// StoreWriter 구현 "lucene" (spec/interfaces/store-writer.md). C3 소비자 런너가 부른다.
//
// 멱등(W2): 문서마다 Journal offset을 _offset 필드로 저장하고, 커밋 사용자 데이터에 "이 커밋까지의 다음
// offset"을 적는다. 스트림 offset은 단조 증가이고 런너는 순서대로 주므로, 이미 넣은 offset보다 앞의 레코드는
// 다시 넣지 않는 것으로 중복이 생기지 않는다(문서마다 삭제-후-추가를 하지 않아 색인 속도를 잃지 않는다).
// 강제 종료되면 커밋되지 않은 문서는 사라지고, 런너가 커밋 지점부터 다시 준다.

import dev.clipsplatform.data.store.RecordBatch;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import dev.clipsplatform.data.store.RejectedRecord;
import dev.clipsplatform.data.store.RetentionResult;
import dev.clipsplatform.data.store.StoreWriteException;
import dev.clipsplatform.data.store.StoreWriter;
import dev.clipsplatform.data.store.StoreWriterInfo;
import dev.clipsplatform.data.store.StoredRecord;
import dev.clipsplatform.data.store.WriteResult;
import dev.clipsplatform.data.store.WriteStatus;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.LongField;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;

/**
 * Lucene 저장. 스레드 안전하지 않다(런너 스레드 하나, store-writer.md §2). 지표 접근자만 어느 스레드에서나 부를 수
 * 있다.
 *
 * <p>버퍼형이다: {@link #write}는 IndexWriter 버퍼에 넣고 <b>커밋된 위치</b>만 지속됐다고 알린다.
 * {@link #flush()}가 커밋해 위치를 올린다(store-writer.md §5 "버퍼에만 넣었다").
 */
@SuppressFBWarnings(value = "AT_NONATOMIC_64BIT_PRIMITIVE",
        justification = "offset 필드는 런너 스레드 하나만 읽고 쓴다(store-writer.md §2). 다른 스레드가 읽는 지표는 "
                + "AtomicLong이다")
public final class LuceneStoreWriter implements StoreWriter {

    /** 엔진 이름. QueryEngine의 이름과 같다(store-writer.md §2 {@code StoreWriterInfo.name}). */
    public static final String NAME = "lucene";

    /** 다루는 스트림. v0는 received만 필수다. */
    public static final String STREAM = "received";

    /** 런너 기본 배치 크기(ConsumerRunnerConfig.DEFAULT_MAX_BATCH_RECORDS)와 같게 둔다. 더 키울 근거가 아직 없다. */
    static final int MAX_BATCH_RECORDS = 10_000;

    private final LuceneIndex index;
    private final DocumentBuilder builder;
    private final Duration retention;

    private static final System.Logger LOG = System.getLogger(LuceneStoreWriter.class.getName());

    /** 이 값보다 앞의 offset은 이미 색인 버퍼나 커밋에 있다. {@link #generation} 세대 안의 offset이다. */
    private long acceptedNext;
    /**
     * acceptedNext·durableNext가 가리키는 Journal 세대(segment-format.md §8.1, C7). 빈 문자열은 세대를 적기 전 색인이다
     * (store-writer.md §4.8: 빈 세대는 "이미 넣음"으로 본다).
     */
    private String generation;
    /** 이 값보다 앞은 커밋되었다. */
    private long durableNext;
    /** 이번 실행에서 런너가 넘겨준 가장 뒤의 다음 offset. 지속 위치를 이보다 크게 알리지 않는다. */
    private long receivedNext;

    private final AtomicLong documentsAdded = new AtomicLong();
    private final AtomicLong duplicatesSkipped = new AtomicLong();
    private final AtomicLong recordsRejected = new AtomicLong();

    /**
     * @param index 쓰고 읽을 색인. 이 객체가 닫지 않는다(조회도 같은 색인을 쓴다)
     * @param catalog 필드 표
     * @param retention 보관 기간({@code event_time} 기준, store-writer.md §6.1)
     */
    LuceneStoreWriter(LuceneIndex index, FieldCatalog catalog, Duration retention) {
        if (retention.isZero() || retention.isNegative()) {
            throw new IllegalArgumentException("보관 기간은 양수여야 한다");
        }
        this.index = index;
        this.builder = new DocumentBuilder(catalog);
        this.retention = retention;
        this.durableNext = index.committedNextOffsetAtOpen();
        this.acceptedNext = durableNext;
        this.generation = index.committedGenerationAtOpen();
    }

    /**
     * 멱등이다(위 파일 머리). 쓰기 직후가 아니라 새로 고침(주기·커밋) 뒤에 조회되므로 {@code readAfterWrite}는
     * false다.
     */
    @Override
    public StoreWriterInfo info() {
        return new StoreWriterInfo(NAME, true, false, MAX_BATCH_RECORDS, Set.of(STREAM));
    }

    @Override
    public WriteResult write(RecordBatch batch) throws StoreWriteException {
        if (!STREAM.equals(batch.stream())) {
            throw new StoreWriteException("다루지 않는 스트림이다: " + batch.stream(), null);
        }
        adoptGeneration(batch.generation());
        List<RejectedRecord> rejected = new ArrayList<>();
        int written = 0;
        for (StoredRecord record : batch.records()) {
            long offset = record.offset();
            if (offset < acceptedNext) {
                // 이미 넣은 레코드다(재시작 뒤 런너의 커밋 지점이 색인 커밋보다 뒤처졌거나 같은 배치의 재시도).
                duplicatesSkipped.incrementAndGet();
                continue;
            }
            if (add(record, rejected)) {
                written++;
            }
            acceptedNext = offset + 1;
        }
        acceptedNext = Math.max(acceptedNext, batch.nextOffset());
        receivedNext = Math.max(receivedNext, batch.nextOffset());
        documentsAdded.addAndGet(written);
        recordsRejected.addAndGet(rejected.size());
        WriteStatus status = rejected.isEmpty() ? WriteStatus.OK : WriteStatus.PARTIAL;
        return new WriteResult(status, reportableDurable(), written, rejected, 0L);
    }

    /**
     * 배치의 세대가 색인이 아는 세대와 다르면 거르기 상한을 그 세대 기준으로 바꾼다(store-writer.md §4.7·§4.8, C7).
     *
     * <ul>
     *   <li>색인이 세대를 모른다(이 변경 전 색인): 빈 세대는 "이미 넣음"이다 — 상한을 그대로 두고 세대만 받아들인다.
     *       지금 쓰는 Journal이 재시작 구간을 두 번 넣지 않는다.
     *   <li>다른 세대다(Journal을 다시 만들었다): 상한을 0부터 다시 센다. 새 Journal의 offset은 0부터 다시 시작하므로 옛 상한을
     *       쓰면 옛 상한까지의 <b>새 레코드가 전부 조용히 버려진다</b>(C7의 문제).
     * </ul>
     */
    private void adoptGeneration(String batchGeneration) {
        if (batchGeneration.isEmpty() || batchGeneration.equals(generation)) {
            return;
        }
        if (!generation.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING, () -> "Journal 세대가 바뀌었다(Journal을 다시 만들었다). 거르기 상한을 0부터 다시 센다: "
                    + generation + " → " + batchGeneration + ", 옛 상한 " + acceptedNext);
            acceptedNext = 0;
            durableNext = 0;
        }
        generation = batchGeneration;
    }

    /** 레코드 하나를 넣는다. 영구히 넣을 수 없으면 거절 목록에 담고 false. */
    private boolean add(StoredRecord record, List<RejectedRecord> rejected) throws StoreWriteException {
        Document doc;
        try {
            doc = builder.build(record);
        } catch (DocumentBuilder.RecordRejectedException e) {
            rejected.add(new RejectedRecord(record.offset(), e.getMessage()));
            return false;
        }
        try {
            index.add(doc, record.recvTimeMicros());
            return true;
        } catch (IllegalArgumentException e) {
            // Lucene이 이 문서만 거절했다(색인은 멀쩡하다). 위에서 거르지 못한 문서 모양 문제다.
            rejected.add(new RejectedRecord(record.offset(), "Lucene이 문서를 거절했다"));
            return false;
        } catch (IOException e) {
            // 디스크 오류 등 일시 장애일 수 있다. 런너가 같은 배치를 다시 준다. 이미 넣은 앞 레코드는 위의
            // offset 비교가 걸러 낸다.
            throw new StoreWriteException("Lucene 색인에 쓰지 못했다", e);
        }
    }

    @Override
    public WriteResult flush() throws StoreWriteException {
        if (acceptedNext > durableNext || index.hasUncommittedChanges()) {
            try {
                index.commit(acceptedNext, generation);
            } catch (IOException e) {
                throw new StoreWriteException("Lucene 커밋 실패", e);
            }
            durableNext = acceptedNext;
        }
        return new WriteResult(WriteStatus.OK, reportableDurable(), 0, List.of(), 0L);
    }

    /**
     * 런너에게 알릴 지속 위치. 색인 커밋이 런너가 이번 실행에서 넘겨준 것보다 앞서 있을 수 있으므로
     * (재시작 직후, 런너 offset 파일이 색인 커밋보다 뒤처진 경우) 넘겨받은 위치로 자른다 — 받지 않은 offset까지
     * 지속됐다고 알리면 런너 계약 위반이다(journal/java/README.md "구현자가 할 일").
     */
    private long reportableDurable() {
        return Math.min(durableNext, receivedNext);
    }

    /**
     * {@code event_time}이 보관 기간보다 오래된 문서를 지운다. Lucene은 질의로 한 번에 지우므로 한 호출로 끝난다
     * ({@code more=false}). 지운 것은 다음 커밋에 지속된다.
     *
     * <p>{@code deletedBytes}는 <b>추정값</b>이다: 색인 크기 × 지운 문서 비율. Lucene은 문서 하나의 바이트를 알지
     * 못하고, 실제 공간은 병합이 나중에 돌려준다.
     */
    @Override
    public RetentionResult applyRetention(Instant now) throws StoreWriteException {
        long cutoffMicros = toMicros(now.minus(retention));
        Query expired = LongField.newRangeQuery(
                LuceneFields.typed(dev.clipsplatform.data.query.FieldValueType.TIMESTAMP, "event_time"),
                Long.MIN_VALUE, cutoffMicros - 1);
        try {
            index.refresh();
            IndexSearcher searcher = index.acquire();
            long count;
            try {
                count = searcher.count(expired);
            } finally {
                index.release(searcher);
            }
            if (count == 0) {
                return new RetentionResult(0, 0, false);
            }
            long docs = Math.max(1L, index.docCount());
            long bytes = index.diskUsedBytes() / docs * count;
            index.delete(expired);
            return new RetentionResult(count, bytes, false);
        } catch (IOException e) {
            throw new StoreWriteException("보관 기간 삭제 실패", e);
        }
    }

    /** 남은 것을 커밋한다. 색인은 닫지 않는다(조회가 함께 쓴다 — 프로세스가 닫는다). */
    @Override
    public void close() throws StoreWriteException {
        flush();
    }

    /** 이번 실행에서 넣은 문서 수. */
    public long documentsAdded() {
        return documentsAdded.get();
    }

    /** 이미 넣은 offset이라 건너뛴 레코드 수. 멱등이 동작한 횟수다. */
    public long duplicatesSkipped() {
        return duplicatesSkipped.get();
    }

    /** 영구히 넣을 수 없어 거절한 레코드 수. */
    public long recordsRejected() {
        return recordsRejected.get();
    }

    private static long toMicros(Instant instant) {
        return instant.getEpochSecond() * 1_000_000L + instant.getNano() / 1_000L;
    }
}
