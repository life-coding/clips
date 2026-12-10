package dev.clipsplatform.data.lucene;

// QueryEngine 구현 "lucene" — store-lucene 프로세스 안에서 자기 색인을 읽는다.
// server는 이 클래스를 직접 쓰지 않고 원격 프로토콜(QueryServer)을 거친다(query-engine.md §9).
// §3 강제 사항은 전부 여기서 지킨다. 원격 어댑터가 대신 걸러 주지 않는다(§9.2).

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.CountOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryTimeoutException;
import dev.clipsplatform.data.query.RowSink;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.engine.remote.RemoteWire;
import dev.clipsplatform.data.query.engine.DefaultScope;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrSchema;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.SortKey;
import dev.clipsplatform.data.query.ir.SortOrder;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.ir.TimeRange;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.apache.lucene.document.DoubleField;
import org.apache.lucene.document.IntPoint;
import org.apache.lucene.document.LongField;
import org.apache.lucene.index.DocValues;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.NumericDocValues;
import org.apache.lucene.index.QueryTimeout;
import org.apache.lucene.index.SortedNumericDocValues;
import org.apache.lucene.index.SortedSetDocValues;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.Collector;
import org.apache.lucene.search.CollectorManager;
import org.apache.lucene.search.FieldDoc;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.LeafCollector;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.Scorable;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.Sort;
import org.apache.lucene.search.SortField;
import org.apache.lucene.search.SortedNumericSelector;
import org.apache.lucene.search.SortedSetSelector;
import org.apache.lucene.search.SortedSetSortField;
import org.apache.lucene.search.TopFieldCollectorManager;
import org.apache.lucene.search.TopFieldDocs;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.NumericUtils;

/**
 * Lucene 색인 위의 QueryEngine. 스레드 안전하다: 요청마다 검색기를 빌려 쓰고 돌려준다.
 *
 * <p>측정값 {@code scannedRows}는 <b>질의가 실제로 방문한 문서 수</b>(테넌트·시간·필터에 모두 맞은 문서 수)다.
 * 색인은 맞지 않는 문서를 훑지 않으므로 기준 구현의 "목록 전체를 훑은 수"와 뜻이 다르다. 스캔 상한(§3.5)도 이 값으로
 * 판정한다.
 */
public final class LuceneEngine implements QueryEngine {

    /** 시간·스캔·끊김 확인 주기(문서 수). remote-query.yaml S.5의 "행 배치(최대 1024행)"와 같다. */
    static final int CHECK_INTERVAL = 1024;

    /** max_bytes가 0(엔진 기본값)일 때 쓰는 집계 메모리 상한. data-query QueryLimits 기본값과 같다. */
    static final long DEFAULT_MAX_BYTES = 256L * 1024 * 1024;

    /**
     * 집계 그룹·고유값 하나가 차지한다고 보는 바이트. 키 리스트·문자열·해시 엔트리를 합친 보수적 추정이다. max_bytes를
     * 그룹 수 상한으로 바꾸는 데만 쓴다.
     */
    static final long BYTES_PER_AGG_ENTRY = 256;

    /** 필드와 무관한 capability. 필드별 제약은 필드 표에서 만들어 {@link #capabilities}가 더한다. */
    private static final Capabilities BASE_CAPABILITIES = new Capabilities(
            Set.of("and", "or", "not", "eq", "ne", "lt", "lte", "gt", "gte", "in", "range",
                    // S15 무늬 연산(G22): 말 사전 위 자동자(RegexpQuery·WildcardQuery).
                    "contains", "starts_with", "ends_with", "wildcard", "regex", "exists"),
            Set.of("count", "distinct_count", "top_n", "time_series", "group_by"),
            // S13 percentile: 정확 계산만(값을 모두 들고 선형 보간, 메모리 상한 안) — 근사 질의도 정확으로 답한다(3.33). G21.
            Set.of("count", "distinct_count", "sum", "percentile"),
            // 엔진이 최소한 지원해야 하는 간격 (spec/ir/common.schema.json Interval 설명). 버킷을 내림으로 만들므로
            // 다른 간격도 할 수 있지만, 기준 구현과 같은 집합만 신고해 비교 조건을 맞춘다.
            Set.of("1s", "10s", "30s", "1m", "5m", "10m", "15m", "30m", "1h", "6h", "12h", "1d", "7d", "30d"),
            IrSchema.GROUP_BY_FIELDS_MAX_ITEMS,
            IrSchema.SORT_MAX_ITEMS,
            // 고유값 수는 HashSet으로 정확히 센다. 메모리 상한을 넘으면 근사로 바꾸지 않고 거절한다(§5.3).
            true,
            true,
            true,
            // 롤업이 없다. fromRollup은 언제나 비어 있다(false가 아니다, H1 "G 걸릴 지점" ②).
            false,
            true,
            true);

    private final LuceneIndex index;
    private final FieldCatalog catalog;
    private final FilterTranslator filters;
    private final BooleanSupplier ready;
    /** 만들 때 한 번 정한다 — 요청 처리 중에는 고정이다(§5.1). */
    private final Capabilities capabilities;

    /**
     * @param index 읽을 색인
     * @param catalog 필드 표
     * @param ready 지금 질의를 받을 수 있는가(색인을 여는 중·닫는 중이면 false)
     */
    LuceneEngine(LuceneIndex index, FieldCatalog catalog, BooleanSupplier ready) {
        this.index = index;
        this.catalog = catalog;
        this.filters = new FilterTranslator(catalog);
        this.ready = ready;
        Capabilities base = BASE_CAPABILITIES;
        this.capabilities = new Capabilities(base.filterOps(), base.aggregationKinds(), base.metricOps(),
                base.intervals(), base.maxGroupByFields(), base.maxSortKeys(), base.exactDistinctCount(),
                base.caseSensitiveMatch(), base.reportsScannedRows(), base.hasRollups(), base.storesRaw(),
                base.cursorPaging(), catalog.unsupportedFieldUses());
    }

    @Override
    public String name() {
        return LuceneStoreWriter.NAME;
    }

    @Override
    public Capabilities capabilities() {
        return capabilities;
    }

    @Override
    public boolean available() {
        return ready.getAsBoolean();
    }

    // --- 검색 ---------------------------------------------------------------

    /**
     * 원천 attacks(spec/ir/README.md §3.3)는 아직 하지 않는다 — {@code capabilities().sources}에 없어 위 계층이 실행 전에
     * 거절한다(query-engine.md §5.10). 검증을 건너뛴 호출이 공격 질의를 레코드로 조용히 읽지 않게 여기서도 막는다.
     */
    private static void requireRecords(Source source) throws QueryException {
        if (source != Source.RECORDS) {
            throw new QueryException(ProblemTypes.UNSUPPORTED_CAPABILITY,
                    "이 엔진은 원천 " + source.wireName() + "을(를) 지원하지 않는다");
        }
    }

    @Override
    public SearchOutcome search(SearchQuery query, ExecutionContext ctx, RowSink sink) throws QueryException {
        requireRecords(query.source());
        Deadline deadline = new Deadline(ctx);
        String fingerprint = LuceneCursor.fingerprint(query);
        Sort sort = sort(query.effectiveSort());
        FieldDoc after = query.cursor().isPresent()
                ? LuceneCursor.decode(query.cursor().get(), fingerprint, sort.getSort())
                : null;
        Query lucene = baseQuery(ctx, query.timeRange(), query.filter());
        long requested = query.effectiveLimit();
        long limit = Math.min(requested, ctx.maxRows());
        IndexSearcher shared = acquire();
        try {
            IndexSearcher searcher = timed(shared, deadline);
            // limit보다 하나 더 모아 "다음 페이지가 있는가"를 안다. 모으는 것은 문서 번호와 정렬 값뿐이고 행 내용은
            // 내보낼 때 한 건씩 읽는다(§3.7, §4.1).
            int wanted = (int) Math.min(limit + 1, Integer.MAX_VALUE - 1L);
            TopFieldDocs top = searcher.search(lucene,
                    new TopFieldCollectorManager(sort, wanted, after, Integer.MAX_VALUE));
            deadline.check(searcher);
            long scanned = top.totalHits.value();
            requireScanBudget(ctx, scanned);

            StoredFields stored = searcher.storedFields();
            LuceneResultRow row = new LuceneResultRow(query.fields(), query.timeRange().field().wireName());
            int emit = (int) Math.min(top.scoreDocs.length, limit);
            long returned = 0;
            boolean stopped = false;
            FieldDoc last = null;
            for (int i = 0; i < emit; i++) {
                if (i % CHECK_INTERVAL == 0) {
                    deadline.check(null);
                }
                FieldDoc hit = (FieldDoc) top.scoreDocs[i];
                row.load(stored, hit.doc);
                returned++;
                last = hit;
                if (!sink.accept(row)) {
                    stopped = true;
                    break;
                }
            }
            boolean more = !stopped && top.scoreDocs.length > limit;
            List<String> warnings = warnings(query.filter());
            Optional<String> nextCursor = Optional.empty();
            if (more && last != null) {
                nextCursor = LuceneCursor.encode(fingerprint, last.fields);
                if (nextCursor.isEmpty()) {
                    warnings = new ArrayList<>(warnings);
                    warnings.add("정렬 값이 길어 다음 페이지 커서를 만들 수 없다");
                }
            }
            // 질의 자신의 limit만큼 한 페이지를 돌려준 것은 잘린 것이 아니다(커서로 이어 읽는다). 실행 상한이 더 낮아서
            // 잘렸거나 sink가 멈췄으면 잘린 것이다(§3.4, 기준 구현과 같은 규칙).
            boolean truncated = stopped || (more && limit < requested);
            return new SearchOutcome(deadline.tookMillis(), OptionalLong.of(scanned), returned, truncated,
                    nextCursor, warnings);
        } catch (IndexSearcher.TooManyClauses e) {
            throw tooComplex();
        } catch (IOException e) {
            throw new QueryException(ProblemTypes.INTERNAL_ERROR, "색인을 읽지 못했다", e);
        } finally {
            release(shared);
        }
    }

    /**
     * 정렬. IR 키 다음에 Journal offset 오름차순을 tiebreaker로 붙인다(§4.6) — 기준 구현의 "서수 오름차순"과 같은
     * 순서다(레코드를 offset 순서로 넣었으므로).
     *
     * <p>값이 없는 문서는 가장 작은 쪽이다: asc면 앞, desc면 뒤(기준 구현과 같다).
     */
    private Sort sort(List<SortKey> keys) throws QueryException {
        List<SortField> fields = new ArrayList<>(keys.size() + 1);
        for (SortKey key : keys) {
            FieldValueType type = Aggregator.scalarType(catalog, key.field());
            boolean reverse = key.order() == SortOrder.DESC;
            String field = LuceneFields.typed(type, key.field());
            fields.add(switch (type) {
                case STRING, COUNTRY, IP -> {
                    SortedSetSortField sortField = new SortedSetSortField(field, reverse, SortedSetSelector.Type.MIN);
                    sortField.setMissingValue(SortField.STRING_FIRST);
                    yield sortField;
                }
                case INT32, INT64, TIMESTAMP, BOOL ->
                        LongField.newSortField(field, reverse, SortedNumericSelector.Type.MIN, Long.MIN_VALUE);
                case DOUBLE -> DoubleField.newSortField(field, reverse, SortedNumericSelector.Type.MIN,
                        Double.NEGATIVE_INFINITY);
                // IR 4.15(S13): 위 계층을 건너뛰어 와도 오류 종류는 검증기와 같다.
                case STRING_LIST, INT64_LIST -> throw new QueryException(ProblemTypes.FIELD_TYPE_MISMATCH,
                        "목록 필드는 필터와 검색 fields에만 쓴다 — 정렬할 수 없다: " + key.field());
            });
        }
        fields.add(new SortField(LuceneFields.SEQ, SortField.Type.LONG));
        return new Sort(fields.toArray(new SortField[0]));
    }

    // --- 건수 ---------------------------------------------------------------

    @Override
    public CountOutcome count(CountQuery query, ExecutionContext ctx) throws QueryException {
        requireRecords(query.source());
        Deadline deadline = new Deadline(ctx);
        Query lucene = baseQuery(ctx, query.timeRange(), query.filter());
        IndexSearcher shared = acquire();
        try {
            IndexSearcher searcher = timed(shared, deadline);
            long count = searcher.count(lucene);
            deadline.check(searcher);
            requireScanBudget(ctx, count);
            // 세는 것이므로 근사가 아니다.
            return new CountOutcome(deadline.tookMillis(), OptionalLong.of(count), count, false);
        } catch (IndexSearcher.TooManyClauses e) {
            throw tooComplex();
        } catch (IOException e) {
            throw new QueryException(ProblemTypes.INTERNAL_ERROR, "색인을 읽지 못했다", e);
        } finally {
            release(shared);
        }
    }

    // --- 집계 ---------------------------------------------------------------

    @Override
    public AggregationOutcome aggregate(AggregationQuery query, ExecutionContext ctx) throws QueryException {
        requireRecords(query.source());
        Deadline deadline = new Deadline(ctx);
        long maxBytes = ctx.maxBytes() > 0 ? ctx.maxBytes() : DEFAULT_MAX_BYTES;
        Aggregator aggregator = new Aggregator(query.aggregation(), catalog,
                Math.max(1L, maxBytes / BYTES_PER_AGG_ENTRY));
        Query lucene = baseQuery(ctx, query.timeRange(), query.filter());
        IndexSearcher shared = acquire();
        long scanned;
        try {
            IndexSearcher searcher = timed(shared, deadline);
            AggregationCollector collector = new AggregationCollector(aggregator, query.timeRange(), ctx, deadline);
            try {
                searcher.search(lucene, new SingleCollectorManager(collector));
            } catch (AbortCollection e) {
                throw e.cause;
            }
            deadline.check(searcher);
            scanned = collector.scanned;
        } catch (IndexSearcher.TooManyClauses e) {
            throw tooComplex();
        } catch (IOException e) {
            throw new QueryException(ProblemTypes.INTERNAL_ERROR, "색인을 읽지 못했다", e);
        } finally {
            release(shared);
        }
        Aggregator.Table table = aggregator.table();
        if (table.rows().size() > ctx.maxRows()) {
            // 부분 결과를 성공으로 돌려주지 않는다 (§4.8).
            throw new LimitExceededException(RemoteWire.LIMIT_MAX_ROWS,
                    "집계 결과 행 수가 상한을 넘는다: " + table.rows().size() + " > " + ctx.maxRows());
        }
        return new AggregationOutcome(deadline.tookMillis(), OptionalLong.of(scanned), table.columns(),
                table.rows(), Optional.empty(), Optional.empty(), false, warnings(query.filter()));
    }

    /** 맞은 문서마다 집계에 필요한 doc values만 읽어 누적기에 넘긴다. */
    private final class AggregationCollector implements Collector {

        private final Aggregator aggregator;
        private final String timeField;
        private final ExecutionContext ctx;
        private final Deadline deadline;
        private long scanned;

        AggregationCollector(Aggregator aggregator, TimeRange timeRange, ExecutionContext ctx, Deadline deadline) {
            this.aggregator = aggregator;
            this.timeField = LuceneFields.typed(FieldValueType.TIMESTAMP, timeRange.field().wireName());
            this.ctx = ctx;
            this.deadline = deadline;
        }

        @Override
        public ScoreMode scoreMode() {
            return ScoreMode.COMPLETE_NO_SCORES;
        }

        @Override
        public LeafCollector getLeafCollector(LeafReaderContext leaf) throws IOException {
            LeafDoc doc = new LeafDoc(leaf, aggregator.fields(), timeField);
            return new LeafCollector() {
                @Override
                public void setScorer(Scorable scorer) {
                    // 점수를 쓰지 않는다.
                }

                @Override
                public void collect(int docId) throws IOException {
                    scanned++;
                    try {
                        if (ctx.maxScannedRows() > 0 && scanned > ctx.maxScannedRows()) {
                            throw scanLimit(ctx);
                        }
                        if (scanned % CHECK_INTERVAL == 0) {
                            deadline.check(null);
                        }
                        doc.position(docId);
                        aggregator.add(doc);
                    } catch (QueryException e) {
                        throw new AbortCollection(e);
                    }
                }
            };
        }
    }

    /** 한 잎(세그먼트) 안의 문서 값 읽기. 필드마다 doc values 반복자를 한 번 열고 문서 번호 순으로 따라간다. */
    private final class LeafDoc implements Aggregator.Doc {

        private final Map<String, Object> readers = new HashMap<>();
        private final Map<String, FieldValueType> types = new HashMap<>();
        private final NumericDocValues offsets;
        private final SortedNumericDocValues times;
        private final Map<String, Object> current = new HashMap<>();
        private int docId = -1;

        LeafDoc(LeafReaderContext leaf, Set<String> fields, String timeField) throws IOException {
            for (String field : fields) {
                FieldValueType type = catalog.primaryType(field).orElseThrow();
                types.put(field, type);
                String name = LuceneFields.typed(type, field);
                readers.put(field, switch (type) {
                    case STRING, COUNTRY, IP -> DocValues.getSortedSet(leaf.reader(), name);
                    default -> DocValues.getSortedNumeric(leaf.reader(), name);
                });
            }
            offsets = DocValues.getNumeric(leaf.reader(), LuceneFields.SEQ);
            times = DocValues.getSortedNumeric(leaf.reader(), timeField);
        }

        void position(int doc) {
            docId = doc;
            current.clear();
        }

        @Override
        public Object scalar(String field) {
            if (current.containsKey(field)) {
                return current.get(field);
            }
            try {
                Object value = read(field);
                current.put(field, value);
                return value;
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        private Object read(String field) throws IOException {
            FieldValueType type = types.get(field);
            Object reader = readers.get(field);
            if (reader instanceof SortedSetDocValues strings) {
                if (!strings.advanceExact(docId)) {
                    return null;
                }
                BytesRef bytes = strings.lookupOrd(strings.nextOrd());
                if (type == FieldValueType.IP) {
                    int length = bytes.bytes[bytes.offset] == 4 ? 4 : 16;
                    byte[] address = new byte[length];
                    System.arraycopy(bytes.bytes, bytes.offset + 1, address, 0, length);
                    return LuceneFields.ipText(address);
                }
                return bytes.utf8ToString();
            }
            SortedNumericDocValues numbers = (SortedNumericDocValues) reader;
            if (!numbers.advanceExact(docId)) {
                return null;
            }
            long raw = numbers.nextValue();
            return switch (type) {
                case INT32, INT64 -> raw;
                case TIMESTAMP -> RemoteWire.timestampText(raw);
                case BOOL -> raw != 0;
                case DOUBLE -> NumericUtils.sortableLongToDouble(raw);
                default -> throw new IllegalStateException("집계할 수 없는 타입: " + type);
            };
        }

        @Override
        public long timeMicros() {
            try {
                if (!times.advanceExact(docId)) {
                    throw new IllegalStateException("문서에 시간 축이 없다");
                }
                return times.nextValue();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        @Override
        public long offset() {
            try {
                return offsets.advanceExact(docId) ? offsets.longValue() : Long.MAX_VALUE;
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }
    }

    /** 수집 중 거절을 Lucene 밖으로 꺼낸다. Lucene 수집기는 검사 예외를 던질 수 없다. */
    private static final class AbortCollection extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final transient QueryException cause;

        AbortCollection(QueryException cause) {
            super(cause.getMessage(), null, false, false);
            this.cause = cause;
        }
    }

    /** 수집기 하나를 모든 조각에 쓴다. 검색기에 실행기가 없어 조각을 차례로 돌리므로 공유해도 안전하다. */
    private record SingleCollectorManager(AggregationCollector collector)
            implements CollectorManager<AggregationCollector, Void> {

        @Override
        public AggregationCollector newCollector() {
            return collector;
        }

        @Override
        public Void reduce(java.util.Collection<AggregationCollector> collectors) {
            return null;
        }
    }

    // --- 공통 ---------------------------------------------------------------

    /**
     * 테넌트(§3.1)·사이트(§3.2)·시간 범위(§3.3)·필터를 모두 거는 질의. 테넌트 조건은 IR이 아니라 {@code ctx}에서만
     * 온다.
     */
    private Query baseQuery(ExecutionContext ctx, TimeRange timeRange, Optional<FilterNode> filter)
            throws QueryException {
        if (timeRange == null) {
            throw new QueryException(ProblemTypes.TIME_RANGE_REQUIRED, "시간 범위가 없다");
        }
        BooleanQuery.Builder builder = new BooleanQuery.Builder()
                .add(IntPoint.newExactQuery(LuceneFields.TENANT, ctx.tenantId()), BooleanClause.Occur.FILTER);
        if (!ctx.siteIds().isEmpty()) {
            int[] sites = ctx.siteIds().stream().mapToInt(Integer::intValue).toArray();
            builder.add(IntPoint.newSetQuery(LuceneFields.SITE, sites), BooleanClause.Occur.FILTER);
        }
        String timeField = LuceneFields.typed(FieldValueType.TIMESTAMP, timeRange.field().wireName());
        builder.add(LuceneQueries.longRange(timeField, Optional.of(LuceneQueries.micros(timeRange.from())), true,
                Optional.of(LuceneQueries.micros(timeRange.to())), false), BooleanClause.Occur.FILTER);
        // 카테고리를 고르지 않은 질의는 metrics(카운터 레코드)를 보지 않는다 — 기준 구현·ClickHouse와 같은 규칙
        // (DefaultScope, spec/journal/expand.md §6).
        // 무늬 자동자는 RegexpQuery를 만들 때 결정화된다 — 한도 초과는 실행 전 여기서 4.19 query-too-complex.
        try {
            builder.add(filters.translate(DefaultScope.apply(filter).orElseThrow()), BooleanClause.Occur.FILTER);
        } catch (FilterTranslator.PatternTooComplexException e) {
            throw new QueryException(ProblemTypes.QUERY_TOO_COMPLEX, e.getMessage());
        }
        return builder.build();
    }

    private IndexSearcher acquire() throws QueryException {
        if (!available()) {
            throw new QueryException(ProblemTypes.ENGINE_UNAVAILABLE, "색인이 질의를 받을 수 없는 상태다");
        }
        try {
            return index.acquire();
        } catch (IOException | org.apache.lucene.store.AlreadyClosedException e) {
            throw new QueryException(ProblemTypes.ENGINE_UNAVAILABLE, "색인이 닫혀 있다", e);
        }
    }

    private void release(IndexSearcher searcher) throws QueryException {
        try {
            index.release(searcher);
        } catch (IOException e) {
            throw new QueryException(ProblemTypes.INTERNAL_ERROR, "검색기를 돌려주지 못했다", e);
        }
    }

    /**
     * 요청마다 새 검색기를 만들어 시간 상한을 건다. 공유 검색기에 걸면 다른 요청의 상한과 섞인다. 같은 리더를 쓰므로
     * 비용은 객체 하나다.
     */
    private static IndexSearcher timed(IndexSearcher shared, Deadline deadline) {
        IndexSearcher searcher = new IndexSearcher(shared.getIndexReader());
        searcher.setTimeout(deadline);
        return searcher;
    }

    private static void requireScanBudget(ExecutionContext ctx, long scanned) throws LimitExceededException {
        if (ctx.maxScannedRows() > 0 && scanned > ctx.maxScannedRows()) {
            throw scanLimit(ctx);
        }
    }

    private static LimitExceededException scanLimit(ExecutionContext ctx) {
        return new LimitExceededException(RemoteWire.LIMIT_MAX_SCANNED_ROWS,
                "훑을 수 있는 행 수를 넘었다: " + ctx.maxScannedRows() + ". 시간 범위나 조건을 좁혀야 한다");
    }

    private static QueryException tooComplex() {
        return new QueryException(ProblemTypes.QUERY_TOO_COMPLEX, "질의가 Lucene 절 수 상한을 넘는다");
    }

    private static List<String> warnings(Optional<FilterNode> filter) {
        return filter.isPresent() && FilterTranslator.hasContains(filter.get())
                ? List.of("부분 일치(contains)를 용어 사전 전체 훑기로 풀었다")
                : List.of();
    }

    /**
     * 실행 시간 상한(§3.6). Lucene 검색기의 {@link QueryTimeout}으로도 쓴다 — 넘으면 Lucene이 수집을 멈추고, 그 뒤
     * {@link #check}가 거절로 바꾼다. 부분 결과를 돌려주지 않는다.
     */
    private static final class Deadline implements QueryTimeout {

        private final long startNanos = System.nanoTime();
        private final long deadlineNanos;
        private final long timeoutMillis;

        Deadline(ExecutionContext ctx) {
            this.deadlineNanos = startNanos + ctx.timeout().toNanos();
            this.timeoutMillis = ctx.timeout().toMillis();
        }

        @Override
        public boolean shouldExit() {
            return System.nanoTime() - deadlineNanos > 0;
        }

        /**
         * @param searcher 시간 초과로 멈췄는지 볼 검색기. 없으면 시계만 본다
         * @throws QueryTimeoutException 상한을 넘었다
         */
        void check(IndexSearcher searcher) throws QueryTimeoutException {
            if ((searcher != null && searcher.timedOut()) || shouldExit()) {
                throw new QueryTimeoutException("실행 시간 상한을 넘어 취소했다: " + timeoutMillis + "ms");
            }
        }

        long tookMillis() {
            return (System.nanoTime() - startNanos) / 1_000_000L;
        }
    }
}
