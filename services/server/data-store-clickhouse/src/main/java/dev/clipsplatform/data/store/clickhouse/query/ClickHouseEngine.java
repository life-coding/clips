package dev.clipsplatform.data.store.clickhouse.query;

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.StoredCategories;
import dev.clipsplatform.data.query.ColumnRole;
import dev.clipsplatform.data.query.CountOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryTimeoutException;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.RowSink;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.engine.DefaultScope;
import dev.clipsplatform.data.query.ir.AggSortKey;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.HavingCondition;
import dev.clipsplatform.data.query.ir.Literal;
import dev.clipsplatform.data.query.ir.IrSchema;
import dev.clipsplatform.data.query.ir.IrWriter;
import dev.clipsplatform.data.query.ir.LiteralType;
import dev.clipsplatform.data.query.ir.Metric;
import dev.clipsplatform.data.query.ir.MetricOp;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.SortKey;
import dev.clipsplatform.data.query.ir.SortOrder;
import dev.clipsplatform.data.query.ir.TimeField;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.FieldIds.FieldMeta;
import dev.clipsplatform.data.store.clickhouse.ddl.DdlApply;
import dev.clipsplatform.data.store.clickhouse.ddl.DeviceMap;
import dev.clipsplatform.data.store.clickhouse.ddl.EqualityKeys;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.ddl.StoredColumn;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseConnection;
import dev.clipsplatform.data.store.clickhouse.http.ClickHouseException;
import dev.clipsplatform.data.store.clickhouse.http.RowBinaryReader;
import dev.clipsplatform.data.query.fields.RuntimeFieldSource;
import dev.clipsplatform.data.store.clickhouse.query.FieldLocator.Location;
import dev.clipsplatform.data.store.clickhouse.writer.ClickHouseStoreSettings;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * IR → ClickHouse SQL을 실행하는 {@link QueryEngine} (이름 {@value #NAME}).
 *
 * <p><b>강제 사항(query-engine.md §3).</b>
 * <ul>
 *   <li>3.1·3.2 — 모든 질의의 <b>모든 테이블 가지</b>에 {@code tenant_id = ctx.tenantId}와(있으면) {@code site_id IN ctx.siteIds}를
 *       건다. 테넌트는 IR이 아니라 {@link ExecutionContext}에서만 읽는다.</li>
 *   <li>3.3 — 시간 범위는 언제나 WHERE에 들어간다. 없거나 거꾸로면 거절한다.</li>
 *   <li>3.4 — {@code min(limit, maxRows)}+1행을 읽어 더 있는지 알고, 잘렸으면 {@code truncated}로 알린다.</li>
 *   <li>3.5 — {@code max_rows_to_read}·{@code read_overflow_mode=throw}로 ClickHouse가 훑기 전에 거절하게 한다.
 *       부분 결과를 돌려주지 않는다.</li>
 *   <li>3.6 — {@code max_execution_time}과 클라이언트 요청 상한을 함께 걸고, 넘으면 {@code KILL QUERY}로 서버 쪽 실행을
 *       취소한다.</li>
 *   <li>3.7 — 결과를 RowBinary 스트림에서 한 행씩 읽어 넘긴다.</li>
 * </ul>
 *
 * <p><b>SQL 주입.</b> IR의 값은 전부 매개변수({@link SqlParams})로 보낸다. 식별자는 스키마 생성물이 준 이름만 쓴다.
 * 모르는 이름은 자리가 없으므로 "값이 없다"가 된다(이름 검증은 위 계층의 일이다).
 *
 * <p><b>의미.</b> 기준 구현({@code InMemoryQueryEngine})과 같은 결과를 내는 것이 목표다. 다른 점과 미지원은
 * 모듈 README에 적었다.
 *
 * <p>스레드 안전하다(상태가 불변이고 질의마다 새 객체를 쓴다).
 */
public final class ClickHouseEngine implements QueryEngine, RuntimeFieldSource.Aware, StoredCategories {

    /** 엔진 이름. {@code StoreWriterInfo.name}과 같다. */
    public static final String NAME = "clickhouse";

    /**
     * 검색 한 번에 ClickHouse에 묻는 최대 행 수(검색 페이지)의 기본값.
     *
     * <p>왜 나누는가(I1 Q6): {@code ORDER BY … LIMIT n}은 정렬이 끝나야 첫 행이 나오므로 ClickHouse가 n행의 모든
     * 컬럼(원문·Map 포함)을 메모리에 쥔다. 10만 행이면 질의 상한(기본 256 MiB)을 넘었다. ClickHouse의 지연 읽기
     * (lazy materialization)는 LIMIT이 {@code query_plan_max_limit_for_lazy_materialization}(기본 10000) 이하일 때
     * 정렬 키만 정렬하고 남은 컬럼은 고른 행만 읽는다. 그래서 큰 결과는 이 크기의 페이지로 나눠 (정렬 키, 카테고리,
     * offset) 이어 읽기로 차례로 묻는다. 메모리는 페이지 크기에 비례하고, 대가는 페이지마다 남은 구간의 정렬 키를
     * 다시 훑는 시간이다.
     */
    public static final int DEFAULT_SEARCH_PAGE_ROWS = 5000;
    /** 페이지 상한. LIMIT(페이지 + 1)이 지연 읽기 기본 상한(10000)을 넘지 않게 한다. */
    public static final int MAX_SEARCH_PAGE_ROWS = 9999;

    /** 커서 판. c2: 끝 키에 (stream, generation) 해시를 더했다 — c1 커서는 받지 않는다(다시 검색하면 된다, 수명이 짧다). */
    private static final String CURSOR_FORMAT = "c2";
    private static final Duration PING_CACHE = Duration.ofSeconds(1);
    private static final DateTimeFormatter DT64 = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS")
            .withZone(ZoneOffset.UTC);

    private final ClickHouseConnection connection;
    private final StorageLayout layout;
    private final FieldLocator locator;
    private final Map<String, StorageLayout.Table> tablesByCategory = new LinkedHashMap<>();
    /**
     * 할 수 있는 것. 필드별 제약(S3 {@code unsupportedFieldUses})은 스키마에서 만든다: 모듈마다 타입이 다른 장비 칸과
     * 목록 칸은 한 컬럼으로 정렬·묶기·집계할 수 없다. 그 밖은 기준 구현과 같다.
     */
    private final Capabilities capabilities;
    /** 원천 attacks(S8)의 행. 저장소에 공격 상태 표(storage.properties {@code attack.*})가 없으면 빈 값 — 원천을 알리지 않는다. */
    private final Optional<AttackRows> attacks;
    /** 원천 entities(S12)의 행. 저장소에 개체 상태 표(storage.properties {@code entity.*})가 없으면 빈 값 — 원천을 알리지 않는다. */
    private final Optional<EntityRows> entities;
    private final int searchPageRows;
    private volatile long pingCheckedNanos;
    private volatile boolean pingOk;

    /** 기본 검색 페이지 크기({@link #DEFAULT_SEARCH_PAGE_ROWS})로 만든다. */
    public ClickHouseEngine(ClickHouseConnection connection, StorageLayout layout) {
        this(connection, layout, DEFAULT_SEARCH_PAGE_ROWS);
    }

    /**
     * 검색 페이지 크기를 정해 만든다. 테스트가 작은 데이터로 여러 페이지를 지나게 할 때 쓴다.
     *
     * @param searchPageRows 검색 질의 하나가 ClickHouse에 묻는 최대 행 수. 1 이상 {@link #MAX_SEARCH_PAGE_ROWS} 이하
     * @throws IllegalArgumentException 범위 밖
     */
    public ClickHouseEngine(ClickHouseConnection connection, StorageLayout layout, int searchPageRows) {
        this(connection, layout, searchPageRows, Clock.systemUTC());
    }

    /**
     * 시계까지 정해 만든다. 원천 entities의 보관 지평("오늘", spec/ir/README.md §3.4)을 시험이 기준 구현과 같게 고정할 때 쓴다.
     *
     * @param clock 지평의 "오늘"(UTC)을 읽는 시계
     * @throws IllegalArgumentException 검색 페이지 크기가 범위 밖
     */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP2",
            justification = "연결은 스레드 안전한 공유 자원이다(HTTP 연결 풀). 엔진과 writer가 같은 연결을 나눠 쓴다")
    public ClickHouseEngine(ClickHouseConnection connection, StorageLayout layout, int searchPageRows, Clock clock) {
        if (searchPageRows < 1 || searchPageRows > MAX_SEARCH_PAGE_ROWS) {
            throw new IllegalArgumentException("searchPageRows는 1~" + MAX_SEARCH_PAGE_ROWS + "이어야 한다: "
                    + searchPageRows);
        }
        this.searchPageRows = searchPageRows;
        this.connection = connection;
        this.layout = layout;
        this.locator = new FieldLocator(layout);
        for (StorageLayout.Table table : layout.tables()) {
            tablesByCategory.put(table.category(), table);
        }
        this.attacks = layout.attackState().map(AttackRows::new);
        this.entities = layout.entitySeen().map(table -> new EntityRows(table, clock));
        Set<String> sources = new TreeSet<>(Capabilities.RECORDS_ONLY);
        attacks.ifPresent(rows -> sources.add(Source.ATTACKS.wireName()));
        entities.ifPresent(rows -> sources.add(Source.ENTITIES.wireName()));
        this.capabilities = new Capabilities(
                Set.of("and", "or", "not", "eq", "ne", "lt", "lte", "gt", "gte", "in", "range",
                        "contains", "starts_with", "ends_with", "wildcard", "regex", "exists"),
                Set.of("count", "distinct_count", "top_n", "time_series", "group_by"),
                Set.of("count", "distinct_count", "sum", "min", "max", "avg", "percentile"),
                Set.of("1s", "10s", "30s", "1m", "5m", "10m", "15m", "30m", "1h", "6h", "12h", "1d", "7d", "30d"),
                IrSchema.GROUP_BY_FIELDS_MAX_ITEMS,
                IrSchema.SORT_MAX_ITEMS,
                true,
                true,
                true,
                true,
                true,
                true,
                locator.unsupportedFieldUses(),
                Set.copyOf(sources));
    }

    /** 실행 중 등록한 사용자 로그 유형의 장비 칸을 검색에 쓴다(H13). */
    @Override
    public void useRuntimeFields(RuntimeFieldSource source) {
        locator.useRuntime(source);
    }

    /**
     * 설정으로 연결까지 만든다. bootstrap이 쓰는 생성 지점이다.
     *
     * @param properties {@code data.store.clickhouse.*} 키 ({@link ClickHouseStoreSettings}). 저장과 같은 DB를 본다
     */
    public static ClickHouseEngine create(Map<String, String> properties) {
        ClickHouseStoreSettings s = ClickHouseStoreSettings.from(properties);
        ClickHouseConnection connection = new ClickHouseConnection(s.url(), s.database(), s.user(), s.password(),
                s.connectTimeout(), s.requestTimeout());
        StorageLayout layout = StorageLayout.load();
        if (s.applyDdl()) {
            DdlApply.applyOnce(s.url() + "/" + s.database(), connection, layout);
        }
        return new ClickHouseEngine(connection, layout);
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Capabilities capabilities() {
        return capabilities;
    }

    /**
     * 원본 테이블이 있는 카테고리(storage.properties {@code table.categories}). 콘텐츠 {@code requires}
     * "store.category.*"를 판단한다(H14). 매핑되지 않은 레코드의 원문 테이블 카테고리(raw)도 든다.
     */
    @Override
    public Set<String> storedCategories() {
        return Set.copyOf(tablesByCategory.keySet());
    }

    @Override
    public boolean available() {
        long now = System.nanoTime();
        if (now - pingCheckedNanos > PING_CACHE.toNanos()) {
            pingOk = connection.ping(Duration.ofSeconds(2));
            pingCheckedNanos = now;
        }
        return pingOk;
    }

    // ------------------------------------------------------------------ 검색

    @Override
    public SearchOutcome search(SearchQuery query, ExecutionContext ctx, RowSink sink) throws QueryException {
        if (query.source() != Source.RECORDS) {
            return searchSourceRows(query, ctx, sink);
        }
        long started = System.nanoTime();
        checkTimeRange(query.timeRange());
        String fingerprint = fingerprint(query);
        Optional<CursorState> cursor = query.cursor().isPresent()
                ? Optional.of(CursorState.decode(query.cursor().get(), fingerprint))
                : Optional.empty();
        List<SortKey> sort = query.effectiveSort();
        List<StorageLayout.Table> tables = tablesFor(query.filter());
        SqlParams params = new SqlParams();
        boolean[] scanned = new boolean[1];

        // 정렬 키 타입은 테이블을 가로질러 하나여야 UNION이 된다.
        List<FieldValueType> sortTypes = new ArrayList<>();
        for (SortKey key : sort) {
            sortTypes.add(unifiedType(tables, key.field(), "정렬"));
        }
        if (cursor.isPresent() && cursor.get().values().size() != sort.size()) {
            throw new QueryException(ProblemTypes.INVALID_CURSOR, "커서를 읽을 수 없다");
        }
        // 투영(fields)이 있어도 원본은 돌려준다. 기준 구현이 그렇다(ResultRow.raw()는 투영과 무관하다).
        boolean withRaw = true;
        List<UnionColumn> columns = searchColumns(tables, withRaw);
        // 두 단계로 읽는다(H24). 1단계는 정렬 키와 행 신원(카테고리, offset, 시각)만 골라 정렬·LIMIT한다 — 넓은 컬럼(원문·Map)을
        // 정렬에 싣지 않으므로 메모리가 결과 크기가 아니라 키 크기에 비례한다. 2단계는 고른 행만 모든 컬럼으로 다시 읽는다.
        // 왜: UNION ALL 아래에서는 ClickHouse의 지연 읽기(lazy materialization)가 걸리지 않아, 한 질의로 물으면 모든 행의 모든
        // 컬럼을 블록째 읽으며 정렬해 100만 건·페이지 1,000에서도 질의 메모리 상한(256 MiB)을 넘었다(I4).
        StringBuilder keys = new StringBuilder();
        Map<String, String> fullByCategory = new LinkedHashMap<>();
        for (StorageLayout.Table table : tables) {
            if (!keys.isEmpty()) {
                keys.append(" UNION ALL ");
            }
            FilterCompiler filter = new FilterCompiler(name -> locator.locate(table.name(), name), params);
            String condition = where(table.name(), query.timeRange(), query.filter(), ctx, filter);
            List<String> head = new ArrayList<>();
            head.add("toString(`category`) AS __cat");
            // offset은 (stream, generation)마다 따로 센다 — 한 표 안에서 겹칠 수 있다. 행 신원에 둘의 해시를 넣어야 페이지 경계에서
            // 정렬 값·offset이 같은 두 행 중 하나가 빠지지 않는다. 해시는 정수라 2단계 키 목록에 글자로 실어도 주입될 것이 없다.
            head.add("cityHash64(`journal_stream`, `journal_generation`) AS __sg");
            head.add("`journal_offset` AS __off");
            head.add("toUnixTimestamp64Micro(`" + query.timeRange().field().wireName() + "`) AS __t");
            for (int i = 0; i < sort.size(); i++) {
                head.add(valueExpr(table, sort.get(i).field(), sortTypes.get(i), filter) + " AS __s" + i);
            }
            keys.append("SELECT ").append(String.join(", ", head)).append(" FROM `").append(table.name())
                    .append("` WHERE ").append(condition);
            List<String> select = new ArrayList<>(head);
            for (UnionColumn column : columns) {
                // 출력 이름에 접두어를 붙인다. 원래 컬럼 이름을 별칭으로 쓰면 같은 SELECT 안의 다른 식(__t 등)이
                // 원래 컬럼 대신 별칭을 보게 된다(ClickHouse의 별칭 치환).
                select.add(column.expression(table) + " AS `c_" + column.alias() + "`");
            }
            // 2단계: 1단계가 고른 (offset, 시각)만 PREWHERE로 먼저 거르고(넓은 컬럼은 맞은 행이 있는 그래뉼만 읽는다), 같은 조건
            // (테넌트·사이트·기간·필터)을 다시 건다. 시각을 함께 보는 것은 offset이 스트림마다 따로 세어 한 표 안에서 겹칠 수 있어서다.
            // %KEYS%·%LO%·%HI%는 페이지마다 바꾼다.
            String time = "`" + query.timeRange().field().wireName() + "`";
            fullByCategory.put(table.category(), "SELECT " + String.join(", ", select) + " FROM `" + table.name()
                    + "` PREWHERE (cityHash64(`journal_stream`, `journal_generation`), `journal_offset`, toUnixTimestamp64Micro("
                    + time + ")) IN %KEYS% WHERE " + condition
                    + " AND " + time + " >= fromUnixTimestamp64Micro(%LO%, 'UTC')"
                    + " AND " + time + " <= fromUnixTimestamp64Micro(%HI%, 'UTC')");
            scanned[0] |= filter.scannedMatch();
        }
        long requested = query.effectiveLimit();
        long limit = Math.min(requested, ctx.maxRows());
        List<String> order = new ArrayList<>();
        for (int i = 0; i < sort.size(); i++) {
            order.add(sort.get(i).order() == SortOrder.DESC ? "__s" + i + " DESC NULLS LAST"
                    : "__s" + i + " ASC NULLS FIRST");
        }
        order.add("__cat ASC");
        order.add("__sg ASC");
        order.add("__off ASC");
        String orderBy = " ORDER BY " + String.join(", ", order);

        ClickHouseResultRow row = new ClickHouseResultRow();
        Set<String> projection = query.fields().isEmpty() ? Set.of()
                : canonicalSet(query.fields(), query.timeRange().field().wireName());
        // 페이지로 나눠도 시간 상한은 검색 전체에 하나다(§3.6).
        long deadline = started + ctx.timeout().toNanos();
        long returned = 0;
        boolean stopped = false;
        boolean more = false;
        CursorState last = null;
        CursorState position = cursor.orElse(null);
        Long scannedSum = 0L;
        Long tookSum = 0L;
        // 큰 결과는 페이지(searchPageRows)로 나눠 (정렬 키…, 카테고리, stream·generation, offset) 다음부터 차례로 묻는다
        // (DEFAULT_SEARCH_PAGE_ROWS의 이유). 이 순서는 전순서라 페이지 경계에서 행이 빠지거나 겹치지 않는다.
        // 페이지들은 한 스냅샷이 아니다: 읽는 동안 이미 지나간 위치에 새로 들어온 행은 보이지 않는다 — 커서로 이어
        // 읽을 때와 같은 의미다. 뒤 페이지에서 실패하면 앞 행은 이미 sink에 갔다(스트리밍 중 오류, data-query.yaml).
        while (true) {
            long page = Math.min(limit - returned, searchPageRows);
            SqlParams pageParams = params.copy();
            StringBuilder sql = new StringBuilder("SELECT __cat, __sg, __off, __t FROM (").append(keys).append(")");
            if (position != null) {
                sql.append(" WHERE ").append(after(position.values(), sort, sortTypes, pageParams,
                        recordTail(position, pageParams)));
            }
            sql.append(orderBy).append(" LIMIT ").append(page + 1).append(" FORMAT RowBinary");
            String queryId = queryId(ctx);
            // 1단계: 이 페이지의 행 신원(정렬 순서). page + 1번째는 "더 있다"만 알린다.
            Map<String, List<String>> picked = new LinkedHashMap<>();
            long[] window = {Long.MAX_VALUE, Long.MIN_VALUE};
            long keyRows = 0;
            try {
                ClickHouseConnection.Response response = connection.stream(sql.toString(), pageParams.values(),
                        settings(ctx, remaining(deadline)), queryId, clientTimeout(remaining(deadline)));
                scannedSum = add(scannedSum, QuerySummary.readRows(response.summary()));
                tookSum = add(tookSum, QuerySummary.elapsedMillis(response.summary()));
                try (InputStream body = response.body()) {
                    RowBinaryReader in = new RowBinaryReader(body);
                    while (in.hasMore()) {
                        String category = in.readString();
                        long streamGeneration = in.readUInt64();
                        long offset = in.readUInt64();
                        long time = in.readInt64();
                        if (keyRows++ >= page) {
                            continue;
                        }
                        picked.computeIfAbsent(category, k -> new ArrayList<>()).add("(" + Long.toUnsignedString(
                                streamGeneration) + "," + Long.toUnsignedString(offset) + "," + time + ")");
                        window[0] = Math.min(window[0], time);
                        window[1] = Math.max(window[1], time);
                    }
                }
            } catch (ClickHouseException e) {
                throw translate(e, queryId);
            } catch (IOException e) {
                throw new QueryException(ProblemTypes.ENGINE_UNAVAILABLE, "ClickHouse 결과를 읽지 못했다", e);
            }
            boolean pageHasMore = keyRows > page;
            if (picked.isEmpty()) {
                break;
            }
            // 2단계: 고른 행만 모든 컬럼으로, 같은 순서로. 행 수가 page 이하라 정렬 메모리가 작다.
            SqlParams rowParams = params.copy();
            // 고른 행의 시각 구간으로 좁혀 파티션·그래뉼을 덜 읽는다(30일 이력의 한 페이지가 며칠에 걸쳐 있어도 그 며칠만).
            String lo = rowParams.add("Int64", Long.toString(window[0]));
            String hi = rowParams.add("Int64", Long.toString(window[1]));
            List<String> branches = new ArrayList<>();
            for (Map.Entry<String, List<String>> entry : picked.entrySet()) {
                String template = fullByCategory.get(entry.getKey());
                if (template == null) {
                    throw new QueryException(ProblemTypes.ENGINE_UNAVAILABLE, "모르는 카테고리의 행이다: " + entry.getKey());
                }
                // 키는 매개변수가 아니라 수 글자로 본문에 싣는다: 페이지 5,000행이면 130 KB라 URL 매개변수 한 칸의 상한
                // (http_max_field_value_size 128 KiB)을 넘는다. 값은 ClickHouse가 준 정수를 Long으로 다시 쓴 것뿐이라(IR 입력이 아니다)
                // 주입될 글자가 없다. 본문 크기는 max_query_size를 그만큼 올린다(rowSettings).
                branches.add(template.replace("%KEYS%", "(" + String.join(",", entry.getValue()) + ")")
                        .replace("%LO%", lo).replace("%HI%", hi));
            }
            String rows = "SELECT * FROM (" + String.join(" UNION ALL ", branches) + ")" + orderBy + " LIMIT " + page
                    + " FORMAT RowBinary";
            queryId = queryId(ctx);
            long inPage = 0;
            try {
                Map<String, String> rowSettings = new LinkedHashMap<>(settings(ctx, remaining(deadline)));
                rowSettings.put("max_query_size", Long.toString(Math.max(262_144L, rows.length() * 2L)));
                ClickHouseConnection.Response response = connection.stream(rows, rowParams.values(),
                        rowSettings, queryId, clientTimeout(remaining(deadline)));
                scannedSum = add(scannedSum, QuerySummary.readRows(response.summary()));
                tookSum = add(tookSum, QuerySummary.elapsedMillis(response.summary()));
                try (InputStream body = response.body()) {
                    RowBinaryReader in = new RowBinaryReader(body);
                    while (in.hasMore()) {
                        String category = in.readString();
                        long streamGeneration = in.readUInt64();
                        long offset = in.readUInt64();
                        long time = in.readInt64();
                        List<Object> sortValues = new ArrayList<>(sort.size());
                        for (FieldValueType type : sortTypes) {
                            sortValues.add(readNullable(in, type));
                        }
                        row.reset(time);
                        emit(row, projection, "category", FieldValueType.STRING, category);
                        readRow(in, columns, row, projection, tablesByCategory.get(category));
                        inPage++;
                        returned++;
                        last = new CursorState(fingerprint, sortValues, category, streamGeneration, offset);
                        if (!sink.accept(row)) {
                            stopped = true;
                            break;
                        }
                    }
                }
            } catch (ClickHouseException e) {
                throw translate(e, queryId);
            } catch (IOException e) {
                throw new QueryException(ProblemTypes.ENGINE_UNAVAILABLE, "ClickHouse 결과를 읽지 못했다", e);
            }
            if (!stopped && inPage < keyRows - (pageHasMore ? 1 : 0)) {
                // 1단계와 2단계 사이에 행이 사라졌다(보관 기간 삭제 등). 빠진 채 커서를 주면 다음 페이지가 엉뚱한 곳에서 시작한다.
                throw new QueryException(ProblemTypes.ENGINE_UNAVAILABLE, "검색 중 행이 사라졌다 — 다시 시도한다");
            }
            if (stopped || !pageHasMore) {
                break;
            }
            if (returned >= limit) {
                more = true;
                break;
            }
            position = last;
        }
        OptionalLong scannedRows = scannedSum == null ? OptionalLong.empty() : OptionalLong.of(scannedSum);
        OptionalLong storeTook = tookSum == null ? OptionalLong.empty() : OptionalLong.of(tookSum);
        Optional<String> next = more && last != null
                ? Optional.of(last.encode(sortTypes)) : Optional.empty();
        boolean truncated = stopped || (more && limit < requested);
        List<String> warnings = scanned[0] ? List.of("일부 부분 일치를 인덱스 없이 훑었다") : List.of();
        return new SearchOutcome(millis(started), scannedRows, returned, truncated, next, warnings, storeTook);
    }

    // ------------------------------------------------------------------ 건수

    @Override
    public CountOutcome count(CountQuery query, ExecutionContext ctx) throws QueryException {
        long started = System.nanoTime();
        checkTimeRange(query.timeRange());
        SqlParams params = new SqlParams();
        if (query.source() != Source.RECORDS) {
            SourceRows rows = sourceRows(query.source());
            FilterCompiler filter = rows.compiler(params);
            String inner = rows.rows(query.timeRange(), ctx, params);
            String condition = query.filter().map(filter::compile).orElse("1");
            Tsv result = tsv("SELECT count() FROM (" + inner + ") WHERE " + condition, params, ctx);
            return new CountOutcome(millis(started), result.scannedRows(), Long.parseLong(result.rows().get(0)[0]),
                    false, result.storeTookMillis());
        }
        List<String> parts = new ArrayList<>();
        for (StorageLayout.Table table : tablesFor(query.filter())) {
            FilterCompiler filter = new FilterCompiler(name -> locator.locate(table.name(), name), params);
            parts.add("SELECT count() AS c FROM `" + table.name() + "` WHERE "
                    + where(table.name(), query.timeRange(), query.filter(), ctx, filter));
        }
        Tsv result = tsv("SELECT sum(c) FROM (" + String.join(" UNION ALL ", parts) + ")", params, ctx);
        return new CountOutcome(millis(started), result.scannedRows(), Long.parseLong(result.rows().get(0)[0]),
                false, result.storeTookMillis());
    }

    // ------------------------------------------------------------------ 집계

    @Override
    public AggregationOutcome aggregate(AggregationQuery query, ExecutionContext ctx) throws QueryException {
        long started = System.nanoTime();
        checkTimeRange(query.timeRange());
        Aggregation aggregation = query.aggregation();
        List<String> dimensions = dimensionsOf(aggregation);
        List<Metric> metrics = metricsOf(aggregation);
        boolean sourceQuery = query.source() != Source.RECORDS;
        if (query.source() == Source.ENTITIES && aggregation instanceof Aggregation.TimeSeries) {
            // spec/ir 4.13. 검증기가 먼저 거절한다 — 검증을 건너뛴 호출에도 뜻 없는 표를 내지 않는다.
            throw unsupported("원천 " + query.source().wireName() + "는 time_series를 지원하지 않는다");
        }
        // 공격·개체 행은 이미 모은 값이라 롤업을 쓰지 않는다(spec/ir §3.3·§3.4).
        Optional<StorageLayout.Rollup> rollup = sourceQuery ? Optional.empty() : chooseRollup(query, dimensions, metrics);
        SqlParams params = new SqlParams();
        RowSet source = sourceQuery ? sourceRowSet(sourceRows(query.source()), query, dimensions, metrics, ctx, params)
                : rollup.isPresent()
                ? rollupSource(rollup.get(), query, dimensions, metrics, ctx, params)
                : rawSource(query, dimensions, metrics, ctx, params);

        // spec/ir §3.16·3.17: 차원은 비교 키(g_i)로 묶고, 행의 값은 그룹 안 (정규화된) 원래 값(d_i) 중 코드 포인트
        // 최소 = min(d_i)이다(ClickHouse String min은 바이트 순서 = 코드 포인트 순서). 키가 없는 차원은 g_i = d_i라
        // min(d_i) = d_i다.
        List<String> dimOut = new ArrayList<>();
        for (int i = 0; i < dimensions.size(); i++) {
            dimOut.add("isNull(" + rep(i) + ")");
            dimOut.add(textOf(rep(i), source.dimTypes().get(i)));
        }
        List<String> metricOut = new ArrayList<>();
        List<ResultColumn> metricColumns = new ArrayList<>();
        for (int i = 0; i < metrics.size(); i++) {
            Metric metric = metrics.get(i);
            metricOut.add(metricOutput(metric, i, source));
            metricColumns.add(new ResultColumn(metric.columnName(), ColumnRole.METRIC, metricType(metric, i, source),
                    metric.op() == MetricOp.DISTINCT_COUNT && (source.rollup() || metric.approximateAllowed())));
        }
        String from = "(" + source.sql() + ")";
        String groupBy = dimensions.isEmpty() ? "" : " GROUP BY " + groupList(dimensions.size());
        String sql;
        boolean timeSeries = aggregation instanceof Aggregation.TimeSeries;
        switch (aggregation) {
            case Aggregation.TimeSeries ts -> {
                String bucket = bucketExpression(ts, params);
                String seriesFilter = "";
                if (!dimensions.isEmpty() && ts.limit().isPresent()) {
                    // 첫 지표 합계로 상위 계열만 남긴다(aggregation.schema.json TimeSeries.limit). NULL 차원도 계열이다.
                    seriesFilter = " WHERE (" + groupList(dimensions.size()) + ") IN (SELECT "
                            + groupList(dimensions.size()) + " FROM " + from + " GROUP BY " + groupList(dimensions.size())
                            + " ORDER BY "
                            + metricExpr(metrics.get(0), 0, source) + " DESC LIMIT " + ts.limit().get() + ")";
                }
                // 계열의 대표값은 계열 단위로 하나다(S4 명확화): 버킷마다 min(d_i)를 쓰면 버킷마다 철자가 바뀔 수 있다.
                // 1단계로 (버킷, 계열 키)마다 묶어 r_i = min(d_i)를 내고, 2단계로 같은 계열(g_0..g_n) 안에서
                // min(r_i) OVER (PARTITION BY g…)를 구한다. 윈도는 이미 묶인 결과 행(버킷 × 계열, 상한 maxRows) 위에서만
                // 돌아 원천을 다시 훑지 않는다.
                int n = dimensions.size();
                List<String> inner = new ArrayList<>();
                inner.add("toString(" + bucket + ") AS __b");
                for (int i = 0; i < n; i++) {
                    inner.add("g" + i);
                    inner.add(rep(i) + " AS r" + i);
                }
                for (int i = 0; i < metricOut.size(); i++) {
                    inner.add(metricOut.get(i) + " AS __m" + i);
                }
                String grouped = "SELECT " + String.join(", ", inner) + " FROM " + from + seriesFilter
                        + " GROUP BY __b" + (n == 0 ? "" : ", " + groupList(n));
                List<String> windowed = new ArrayList<>(List.of("*"));
                for (int i = 0; i < n; i++) {
                    windowed.add("min(r" + i + ") OVER (PARTITION BY " + groupList(n) + ") AS s" + i);
                }
                List<String> outer = new ArrayList<>(List.of("__b"));
                for (int i = 0; i < n; i++) {
                    outer.add("isNull(s" + i + ")");
                    outer.add(textOf("s" + i, source.dimTypes().get(i)));
                }
                for (int i = 0; i < metricOut.size(); i++) {
                    outer.add("__m" + i);
                }
                sql = "SELECT " + String.join(", ", outer) + " FROM (SELECT " + String.join(", ", windowed)
                        + " FROM (" + grouped + ")) LIMIT " + (ctx.maxRows() + 1);
            }
            case Aggregation.TopN topN -> sql = "SELECT " + String.join(", ", dimOut) + ", "
                    + String.join(", ", metricOut) + " FROM " + from + groupBy + " ORDER BY "
                    + metricExpr(metrics.get(0), 0, source) + (topN.effectiveOrder() == SortOrder.DESC ? " DESC" : " ASC")
                    // spec/ir 3.26: 지표가 null(min·max·avg의 빈 입력)인 행은 asc·desc 모두 맨 뒤 — limit이 값 있는 그룹을 먼저 채운다.
                    + " NULLS LAST, " + rep(0) + " ASC NULLS FIRST LIMIT " + topN.limit();
            case Aggregation.GroupBy gb -> {
                List<String> order = new ArrayList<>();
                for (AggSortKey key : gb.effectiveSort()) {
                    int dim = dimensions.indexOf(key.key());
                    if (dim >= 0) {
                        order.add(rep(dim) + (key.order() == SortOrder.DESC ? " DESC NULLS LAST" : " ASC NULLS FIRST"));
                    } else {
                        int m = metricIndex(metrics, key.key());
                        // spec/ir 3.26: 지표 정렬에서 null은 방향과 무관하게 맨 뒤다.
                        order.add(metricExpr(metrics.get(m), m, source)
                                + (key.order() == SortOrder.DESC ? " DESC" : " ASC") + " NULLS LAST");
                    }
                }
                for (int i = 0; i < dimensions.size(); i++) {
                    order.add(rep(i) + " ASC NULLS FIRST");
                }
                sql = "SELECT " + String.join(", ", dimOut) + ", " + String.join(", ", metricOut) + " FROM " + from
                        + groupBy + having(gb, metrics, source, params) + " ORDER BY " + String.join(", ", order)
                        + " LIMIT " + gb.limit();
            }
            default -> sql = "SELECT " + String.join(", ", metricOut) + " FROM " + from;
        }
        Tsv result = tsv(sql, params, ctx);
        if (result.rows().size() > ctx.maxRows()) {
            throw new QueryException(ProblemTypes.LIMIT_EXCEEDED,
                    "집계 결과 행 수가 상한을 넘는다: " + result.rows().size() + " > " + ctx.maxRows());
        }
        List<List<Object>> rows = new ArrayList<>();
        for (String[] line : result.rows()) {
            List<Object> row = new ArrayList<>();
            int col = 0;
            if (timeSeries) {
                row.add(instantText(Long.parseLong(line[col++])));
            }
            for (int i = 0; i < dimensions.size(); i++) {
                boolean isNull = line[col++].equals("1");
                String text = line[col++];
                row.add(isNull ? null : scalar(text, source.dimTypes().get(i)));
            }
            for (int i = 0; i < metrics.size(); i++) {
                row.add(metricValue(metrics.get(i), metricColumns.get(i).type(), line[col++]));
            }
            rows.add(java.util.Collections.unmodifiableList(row));
        }
        sortRows(aggregation, rows, dimensions, metrics);
        List<ResultColumn> columns = new ArrayList<>();
        if (timeSeries) {
            columns.add(new ResultColumn(IrSchema.BUCKET_COLUMN, ColumnRole.BUCKET, FieldValueType.TIMESTAMP, false));
        }
        for (int i = 0; i < dimensions.size(); i++) {
            // 기준 구현처럼, 결과가 없으면 차원 타입을 문자열로 둔다.
            columns.add(new ResultColumn(dimensions.get(i), ColumnRole.DIMENSION,
                    rows.isEmpty() ? FieldValueType.STRING : source.dimTypes().get(i), false));
        }
        for (int i = 0; i < metricColumns.size(); i++) {
            ResultColumn metric = metricColumns.get(i);
            // 기준 구현처럼 sum은 본 값이 없으면 정수로 둔다. min·max·avg는 결과와 무관하게 선언 타입·double이다(3.23).
            columns.add(rows.isEmpty() && metrics.get(i).op() == MetricOp.SUM && metric.type() == FieldValueType.DOUBLE
                    ? new ResultColumn(metric.name(), metric.role(), FieldValueType.INT64, metric.approximate())
                    : metric);
        }
        List<String> warnings = source.scannedMatch() ? List.of("일부 부분 일치를 인덱스 없이 훑었다") : List.of();
        // 공격·개체 행은 롤업 개념 밖이라 from_rollup을 비운다(spec/ir §3.3·§3.4 "롤업").
        return new AggregationOutcome(millis(started), result.scannedRows(), columns, rows,
                sourceQuery ? Optional.empty() : Optional.of(rollup.isPresent()),
                rollup.map(StorageLayout.Rollup::interval), false, warnings, result.storeTookMillis())
                .withCovered(sourceQuery ? sourceCovered(sourceRows(query.source()), query.timeRange()) : Optional.empty());
    }

    /**
     * 버킷 시작(마이크로초) 식 — {@code TimeBuckets.startMicros}와 같은 규칙(spec/ir §3.8·3.8a). {@code __t}는 행 시각 마이크로초다.
     * 시간대 이름은 IrReader가 모양·이름을 검사했고, 값으로 묶는다(문자열 결합 없음 — coding-rules §3.2).
     */
    private static String bucketExpression(Aggregation.TimeSeries ts, SqlParams params) {
        long iv = ts.interval().micros();
        if (ts.timeZone().isEmpty()) {
            return "intDiv(__t, " + iv + ") * " + iv;
        }
        String zone = params.add("String", ts.timeZone().get().getId());
        String local = "toDateTime(intDiv(__t, 1000000), " + zone + ")";
        if (ts.interval().unit() == 'd') {
            // 그 시간대 날짜 번호(1970-01-01부터)를 n일 배수로 내리고, 그날 자정 순간으로 되돌린다.
            int days = ts.interval().amount();
            return "toInt64(toUnixTimestamp(toDateTime(addDays(toDate(0), intDiv(toInt64(toDate(" + local + ")), " + days
                    + ") * " + days + "), " + zone + "))) * 1000000";
        }
        // 행이 든 날의 자정 M에서 간격씩: M + ⌊(t − M) ÷ iv⌋ × iv. 버킷이 날을 넘지 않는다(여름 시간 날은 마지막 버킷이 짧다).
        String midnight = "(toInt64(toUnixTimestamp(toStartOfDay(" + local + "))) * 1000000)";
        return midnight + " + intDiv(__t - " + midnight + ", " + iv + ") * " + iv;
    }

    // ------------------------------------------------------------------ 원천 attacks (S8)·entities (S12)

    /** 레코드가 아닌 원천의 행 집합. 저장소에 그 상태 표가 없으면 거절한다(검증기가 4.14로 먼저 거절한다). */
    private SourceRows sourceRows(Source source) throws QueryException {
        return switch (source) {
            case ATTACKS -> attacks.orElseThrow(() -> unsupported("이 저장소에는 공격 상태 표가 없다"));
            case ENTITIES -> entities.orElseThrow(() -> unsupported("이 저장소에는 개체 상태 표가 없다"));
            case RECORDS -> throw new IllegalStateException("레코드 원천은 원천 행 집합이 아니다");
        };
    }

    /**
     * 원천 행 집계 원천. 칸 모양은 {@link #rawSource}와 같다({@code __t}, {@code d/g/m}) — 그래야 아래 집계·정렬·출력이 그대로
     * 쓰인다. 타입은 sources.json의 선언 타입 그대로다(int32를 넓히지 않는다 — 기준 구현과 같은 표).
     */
    private RowSet sourceRowSet(SourceRows rows, AggregationQuery query, List<String> dimensions, List<Metric> metrics,
            ExecutionContext ctx, SqlParams params) throws QueryException {
        String inner = rows.rows(query.timeRange(), ctx, params);
        FilterCompiler filter = rows.compiler(params);
        List<String> select = new ArrayList<>();
        select.add("toUnixTimestamp64Micro(`" + sourceLocation(rows, rows.rowTimeField()).column() + "`) AS __t");
        List<FieldValueType> dimTypes = new ArrayList<>();
        for (int i = 0; i < dimensions.size(); i++) {
            Location loc = sourceLocation(rows, dimensions.get(i));
            if (loc.type() == FieldValueType.STRING_LIST || loc.type() == FieldValueType.INT64_LIST) {
                throw unsupported("목록 필드는 차원이 될 수 없다: " + dimensions.get(i));
            }
            dimTypes.add(loc.type());
            select.add(cast("`" + loc.column() + "`", loc.type()) + " AS d" + i);
            select.add(cast(filter.keyed(loc), loc.type()) + " AS g" + i);
        }
        List<FieldValueType> metricTypes = new ArrayList<>();
        for (int i = 0; i < metrics.size(); i++) {
            Metric metric = metrics.get(i);
            if (metric.field().isEmpty()) {
                metricTypes.add(null);
                continue;
            }
            Location loc = sourceLocation(rows, metric.field().get());
            if (loc.type() == FieldValueType.STRING_LIST || loc.type() == FieldValueType.INT64_LIST) {
                throw unsupported("목록 필드는 지표가 될 수 없다: " + metric.field().get());
            }
            metricTypes.add(loc.type());
            // §3.18: 문자열 distinct_count는 서로 다른 비교 키를 센다.
            String m = metric.op() == MetricOp.DISTINCT_COUNT ? filter.keyed(loc) : "`" + loc.column() + "`";
            select.add(cast(m, loc.type()) + " AS m" + i);
        }
        String where = query.filter().map(filter::compile).orElse("1");
        if (query.aggregation() instanceof Aggregation.TimeSeries) {
            // spec/ir §3.3 "시계열"(S13): 버킷 = 행 시각(공격 시작)이고, 행은 기간과 겹친 공격이 아니라 기간 안에 시작한 공격이다.
            String time = "`" + sourceLocation(rows, rows.rowTimeField()).column() + "`";
            where = "(" + where + ") AND " + time + " >= fromUnixTimestamp64Micro("
                    + params.add("Int64", Long.toString(micros(query.timeRange().from()))) + ", 'UTC') AND " + time
                    + " < fromUnixTimestamp64Micro(" + params.add("Int64", Long.toString(micros(query.timeRange().to())))
                    + ", 'UTC')";
        }
        String sql = "SELECT " + String.join(", ", select) + " FROM (" + inner + ") WHERE " + where;
        return new RowSet(sql, dimTypes, metricTypes, metricTypes, false, filter.scannedMatch());
    }

    /** 응답 {@code meta.covered}: 원천 entities만 날 단위로 넓혀 읽는다(spec/ir/README.md §3.4). */
    private static Optional<TimeRange> sourceCovered(SourceRows rows, TimeRange range) {
        return rows instanceof EntityRows entityRows ? entityRows.covered(range) : Optional.empty();
    }

    private static Location sourceLocation(SourceRows rows, String field) throws QueryException {
        // 검증기가 4.12로 이미 거절했다. 여기 오면 검증을 건너뛴 호출이다.
        return rows.locate(field).orElseThrow(() -> new QueryException(ProblemTypes.UNKNOWN_FIELD,
                "원천 " + rows.source().wireName() + "에 없는 필드다: " + field));
    }

    /**
     * 원천 행 검색. 공격 수(장비 × 공격)·개체 수(장비 × 종류 × 값)는 레코드보다 작아 페이지로 나누지 않고 한 번에
     * {@code limit + 1}행을 묻는다. 정렬 뒤 tiebreaker는 행 키({@link SourceRows#keyExpression}) — 기준 구현의 행 순서와 같다.
     * 행의 fields에는 투영과 무관하게 {@link SourceRows#alwaysFields}가 있고 raw는 없다(data-query.yaml {@code LogRow}).
     */
    private SearchOutcome searchSourceRows(SearchQuery query, ExecutionContext ctx, RowSink sink)
            throws QueryException {
        long started = System.nanoTime();
        checkTimeRange(query.timeRange());
        SourceRows rows = sourceRows(query.source());
        String fingerprint = fingerprint(query);
        Optional<SourceCursor> cursor = query.cursor().isPresent()
                ? Optional.of(SourceCursor.decode(query.cursor().get(), fingerprint, rows.cursorFormat()))
                : Optional.empty();
        List<SortKey> sort = query.effectiveSort();
        if (cursor.isPresent() && cursor.get().values().size() != sort.size()) {
            throw new QueryException(ProblemTypes.INVALID_CURSOR, "커서를 읽을 수 없다");
        }
        SqlParams params = new SqlParams();
        String inner = rows.rows(query.timeRange(), ctx, params);
        FilterCompiler filter = rows.compiler(params);
        List<FieldValueType> sortTypes = new ArrayList<>();
        List<String> body = new ArrayList<>();
        for (int i = 0; i < sort.size(); i++) {
            Location loc = sourceLocation(rows, sort.get(i).field());
            if (loc.type() == FieldValueType.STRING_LIST || loc.type() == FieldValueType.INT64_LIST) {
                throw unsupported("목록 필드로 정렬할 수 없다: " + sort.get(i).field());
            }
            sortTypes.add(loc.type());
            body.add(cast("`" + loc.column() + "`", loc.type()) + " AS __s" + i);
        }
        body.add(rows.keyExpression() + " AS " + SourceRows.KEY);
        List<String> fields = rows.fields();
        for (String field : fields) {
            body.add("`" + sourceLocation(rows, field).column() + "`");
        }
        String where = query.filter().map(filter::compile).orElse("1");
        StringBuilder sql = new StringBuilder("SELECT * FROM (SELECT ").append(String.join(", ", body))
                .append(" FROM (").append(inner).append(") WHERE ").append(where).append(")");
        if (cursor.isPresent()) {
            String key = params.add("String", cursor.get().key());
            sql.append(" WHERE ").append(after(cursor.get().values(), sort, sortTypes, params,
                    SourceRows.KEY + " > " + key));
        }
        List<String> order = new ArrayList<>();
        for (int i = 0; i < sort.size(); i++) {
            order.add(sort.get(i).order() == SortOrder.DESC ? "__s" + i + " DESC NULLS LAST"
                    : "__s" + i + " ASC NULLS FIRST");
        }
        order.add(SourceRows.KEY + " ASC");
        long requested = query.effectiveLimit();
        long limit = Math.min(requested, ctx.maxRows());
        sql.append(" ORDER BY ").append(String.join(", ", order)).append(" LIMIT ").append(limit + 1)
                .append(" FORMAT RowBinary");

        Set<String> projection = query.fields().isEmpty() ? Set.of() : new TreeSet<>(query.fields());
        Set<String> always = rows.alwaysFields();
        ClickHouseResultRow row = new ClickHouseResultRow();
        long returned = 0;
        boolean stopped = false;
        boolean more = false;
        SourceCursor last = null;
        String queryId = queryId(ctx);
        OptionalLong scannedRows;
        OptionalLong storeTook;
        try {
            ClickHouseConnection.Response response = connection.stream(sql.toString(), params.values(),
                    settings(ctx), queryId, clientTimeout(ctx));
            scannedRows = QuerySummary.readRows(response.summary());
            storeTook = QuerySummary.elapsedMillis(response.summary());
            try (InputStream in = response.body()) {
                RowBinaryReader reader = new RowBinaryReader(in);
                while (reader.hasMore()) {
                    if (returned >= limit) {
                        more = true;
                        break;
                    }
                    List<Object> sortValues = new ArrayList<>(sort.size());
                    for (FieldValueType type : sortTypes) {
                        sortValues.add(readNullable(reader, type));
                    }
                    String key = reader.readString();
                    List<Object[]> values = new ArrayList<>(fields.size());
                    long rowTime = 0;
                    for (String field : fields) {
                        Location loc = sourceLocation(rows, field);
                        Object value = readSourceValue(reader, loc);
                        values.add(new Object[] {field, loc.type(), value});
                        if (field.equals(rows.rowTimeField())) {
                            rowTime = (Long) value;
                        }
                    }
                    row.reset(rowTime);
                    for (Object[] value : values) {
                        String name = (String) value[0];
                        if (value[2] != null && (projection.isEmpty() || projection.contains(name)
                                || always.contains(name))) {
                            row.add(name, (FieldValueType) value[1], value[2]);
                        }
                    }
                    returned++;
                    last = new SourceCursor(rows.cursorFormat(), fingerprint, sortValues, key);
                    if (!sink.accept(row)) {
                        stopped = true;
                        break;
                    }
                }
            }
        } catch (ClickHouseException e) {
            throw translate(e, queryId);
        } catch (IOException e) {
            throw new QueryException(ProblemTypes.ENGINE_UNAVAILABLE, "ClickHouse 결과를 읽지 못했다", e);
        }
        Optional<String> next = more && last != null ? Optional.of(last.encode(sortTypes)) : Optional.empty();
        boolean truncated = stopped || (more && limit < requested);
        List<String> warnings = filter.scannedMatch() ? List.of("일부 부분 일치를 인덱스 없이 훑었다") : List.of();
        return new SearchOutcome(millis(started), scannedRows, returned, truncated, next, warnings, storeTook)
                .withCovered(sourceCovered(rows, query.timeRange()));
    }

    /** 원천 칸 하나를 RowBinary에서 읽는다. 값이 없으면 null(행에 넣지 않는다). */
    private static Object readSourceValue(RowBinaryReader in, Location loc) throws IOException {
        if (loc.nullable() && in.readIsNull()) {
            return null;
        }
        if (loc.type() == FieldValueType.STRING_LIST) {
            int count = in.readCount();
            List<String> items = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                items.add(in.readString());
            }
            return items;
        }
        return readValue(in, loc.type());
    }

    /**
     * 원천 행 검색 커서: 형식 머리(원천마다 — {@link SourceRows#cursorFormat}), 지문, 마지막 행의 정렬 값, 행 키. 레코드 커서·다른
     * 원천의 커서와 형식 머리가 달라 서로 받지 않는다.
     */
    private record SourceCursor(String format, String fingerprint, List<Object> values, String key) {

        String encode(List<FieldValueType> types) {
            StringBuilder payload = new StringBuilder(format).append('\n').append(fingerprint).append('\n')
                    .append(CursorState.b64(key));
            for (int i = 0; i < values.size(); i++) {
                Object v = values.get(i);
                payload.append('\n').append(v == null ? "-" : "+" + CursorState.b64(paramText(v, types.get(i))));
            }
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(payload.toString().getBytes(StandardCharsets.UTF_8));
        }

        static SourceCursor decode(String encoded, String expectedFingerprint, String format) throws QueryException {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8)
                        .split("\n", -1);
                if (parts.length < 3 || !format.equals(parts[0])) {
                    throw new QueryException(ProblemTypes.INVALID_CURSOR, "커서를 읽을 수 없다");
                }
                if (!expectedFingerprint.equals(parts[1])) {
                    throw new QueryException(ProblemTypes.INVALID_CURSOR,
                            "커서를 만든 질의와 time_range·filter·sort가 다르다");
                }
                List<Object> values = new ArrayList<>();
                for (int i = 3; i < parts.length; i++) {
                    // 값은 글자 그대로 매개변수로 보낸다(SQL에 이어 붙이지 않는다).
                    values.add(parts[i].equals("-") ? null : new String(Base64.getUrlDecoder()
                            .decode(parts[i].substring(1)), StandardCharsets.UTF_8));
                }
                String key = new String(Base64.getUrlDecoder().decode(parts[2]), StandardCharsets.UTF_8);
                return new SourceCursor(format, parts[1], values, key);
            } catch (IllegalArgumentException e) {
                throw new QueryException(ProblemTypes.INVALID_CURSOR, "커서를 읽을 수 없다");
            }
        }
    }

    // ------------------------------------------------------------------ 집계 원천

    /**
     * 집계가 읽을 행 집합. 컬럼: {@code __t}(시간 축 마이크로초), {@code d0..}(차원의 표기 값 — 정규화된 원래 값),
     * {@code g0..}(차원의 묶음 키 — 비교 키, 키가 없는 차원은 d와 같다), {@code m0..}(지표 입력. 문자열
     * distinct_count는 비교 키).
     */
    private record RowSet(String sql, List<FieldValueType> dimTypes, List<FieldValueType> metricTypes,
            List<FieldValueType> declaredMetricTypes, boolean rollup, boolean scannedMatch) {
    }

    private RowSet rawSource(AggregationQuery query, List<String> dimensions, List<Metric> metrics,
            ExecutionContext ctx, SqlParams params) throws QueryException {
        List<StorageLayout.Table> tables = tablesFor(query.filter());
        List<FieldValueType> dimTypes = new ArrayList<>();
        for (String dimension : dimensions) {
            FieldValueType type = unifiedType(tables, dimension, "차원");
            if (type == FieldValueType.STRING_LIST || type == FieldValueType.INT64_LIST) {
                throw unsupported("목록 필드는 차원이 될 수 없다: " + dimension);
            }
            dimTypes.add(type);
        }
        List<FieldValueType> metricTypes = new ArrayList<>();
        List<FieldValueType> declaredMetricTypes = new ArrayList<>();
        for (Metric metric : metrics) {
            metricTypes.add(metric.field().isPresent() ? unifiedType(tables, metric.field().get(), "지표") : null);
            declaredMetricTypes.add(metric.field().isPresent() ? declaredType(tables, metric.field().get()) : null);
        }
        boolean scanned = false;
        List<String> parts = new ArrayList<>();
        for (StorageLayout.Table table : tables) {
            FilterCompiler filter = new FilterCompiler(name -> locator.locate(table.name(), name), params);
            List<String> select = new ArrayList<>();
            select.add("toUnixTimestamp64Micro(`" + query.timeRange().field().wireName() + "`) AS __t");
            for (int i = 0; i < dimensions.size(); i++) {
                select.add(displayExpr(table, dimensions.get(i), dimTypes.get(i), filter) + " AS d" + i);
                select.add(keyExpr(table, dimensions.get(i), dimTypes.get(i), filter) + " AS g" + i);
            }
            for (int i = 0; i < metrics.size(); i++) {
                if (metrics.get(i).field().isPresent()) {
                    // §3.18: 문자열 distinct_count는 서로 다른 비교 키를 센다. 합계(sum)는 숫자라 키와 무관하다.
                    String m = metrics.get(i).op() == MetricOp.DISTINCT_COUNT
                            ? keyExpr(table, metrics.get(i).field().get(), metricTypes.get(i), filter)
                            : valueExpr(table, metrics.get(i).field().get(), metricTypes.get(i), filter);
                    if (extremeOrAverage(metrics.get(i)) && metricTypes.get(i) == FieldValueType.DOUBLE) {
                        // spec/ir 3.24: NaN은 없는 값이다. 입력에서 NULL로 바꾸면 min·max·avg가 NULL처럼 건너뛴다.
                        m = "if(isNaN(" + m + "), NULL, " + m + ")";
                    }
                    select.add(m + " AS m" + i);
                }
            }
            parts.add("SELECT " + String.join(", ", select) + " FROM `" + table.name() + "` WHERE "
                    + where(table.name(), query.timeRange(), query.filter(), ctx, filter));
            scanned |= filter.scannedMatch();
        }
        return new RowSet(String.join(" UNION ALL ", parts), dimTypes, metricTypes, declaredMetricTypes, false,
                scanned);
    }

    private RowSet rollupSource(StorageLayout.Rollup rollup, AggregationQuery query, List<String> dimensions,
            List<Metric> metrics, ExecutionContext ctx, SqlParams params) {
        Map<String, List<Location>> columns = rollupLocations(rollup);
        FilterCompiler filter = new FilterCompiler(name -> columns.getOrDefault(locator.canonical(name), List.of()),
                params);
        List<FieldValueType> dimTypes = new ArrayList<>();
        List<String> select = new ArrayList<>();
        select.add("toInt64(toUnixTimestamp(`bucket`)) * 1000000 AS __t");
        for (int i = 0; i < dimensions.size(); i++) {
            Location loc = columns.get(locator.canonical(dimensions.get(i))).get(0);
            dimTypes.add(widen(loc.type()));
            // 롤업은 원래 값으로 묶여 있다(Allow·allow가 다른 행). 질의 때 비교 키로 다시 묶어 합친다(§3.16).
            // 키는 원래 값의 함수라 다시 묶어도 정확하다. 롤업의 <차원>__key 열이 그 키다(값과 같으면 NULL).
            String raw = cast("`" + loc.column() + "`", widen(loc.type()));
            String key = loc.keyColumn() == null ? raw
                    : cast("ifNull(`" + loc.keyColumn() + "`, `" + loc.column() + "`)", widen(loc.type()));
            select.add((foldOf(loc) == EqualityKeys.Fold.UPPER_ASCII ? key : raw) + " AS d" + i);
            select.add(key + " AS g" + i);
        }
        List<FieldValueType> metricTypes = new ArrayList<>();
        List<FieldValueType> declaredMetricTypes = new ArrayList<>();
        for (Metric metric : metrics) {
            metricTypes.add(metric.field().map(f -> columns.get(locator.canonical(f)) == null ? FieldValueType.INT64
                    : widen(sourceType(rollup, locator.canonical(f)))).orElse(null));
            // min·max 결과 칸은 원천 필드의 선언 타입 그대로다(3.23). 지표 필드는 롤업 키 칸이 아니라 원천에서 찾는다.
            declaredMetricTypes.add(metric.field().map(f -> sourceType(rollup, locator.canonical(f))).orElse(null));
        }
        select.add("*");
        String table = rollupTableExpr(rollup);
        StringBuilder where = new StringBuilder();
        where.append("`tenant_id` = ").append(params.add("UInt32", Integer.toUnsignedString(ctx.tenantId())));
        if (!ctx.siteIds().isEmpty()) {
            where.append(" AND `site_id` IN ").append(params.add("Array(UInt32)", sites(ctx)));
        }
        where.append(" AND `bucket` >= toDateTime(").append(params.add("Int64",
                Long.toString(query.timeRange().from().getEpochSecond()))).append(", 'UTC')");
        where.append(" AND `bucket` < toDateTime(").append(params.add("Int64",
                Long.toString(query.timeRange().to().getEpochSecond()))).append(", 'UTC')");
        query.filter().ifPresent(f -> where.append(" AND ").append(filter.compile(f)));
        String sql = "SELECT " + String.join(", ", select) + " FROM " + table + " WHERE " + where;
        return new RowSet(sql, dimTypes, metricTypes, declaredMetricTypes, true, filter.scannedMatch());
    }

    /** 롤업에 category 컬럼이 없으면(원천이 한 카테고리) 상수로 붙인다. */
    private String rollupTableExpr(StorageLayout.Rollup rollup) {
        boolean hasCategory = rollup.keyColumns().stream().anyMatch(c -> c.name().equals("category"));
        if (hasCategory) {
            return "`" + rollup.name() + "`";
        }
        String category = rollup.sources().get(0).substring(StorageLayout.TABLE_PREFIX.length());
        return "(SELECT *, '" + category + "' AS `category` FROM `" + rollup.name() + "`)";
    }

    private Map<String, List<Location>> rollupLocations(StorageLayout.Rollup rollup) {
        Map<String, List<Location>> columns = new LinkedHashMap<>();
        for (StorageLayout.RollupColumn column : rollup.keyColumns()) {
            if (column.field().isEmpty()) {
                continue;
            }
            Location source = locator.locate(rollup.sources().get(0), column.field()).get(0);
            // 롤업에 같은 차원의 비교 키 열이 있으면 원본과 같은 규칙으로 비교한다(StorageLayout.buildRollup).
            String keyColumn = column.name() + EqualityKeys.KEY_SUFFIX;
            boolean hasKey = rollup.keyColumns().stream().anyMatch(c -> c.name().equals(keyColumn));
            columns.put(column.field(), List.of(new Location(column.name(), null, source.type(),
                    column.type().contains("Nullable"), false, List.of(), source.rule(), hasKey ? keyColumn : null)));
        }
        if (!columns.containsKey("category")) {
            columns.put("category", List.of(new Location("category", null, FieldValueType.STRING, false, true,
                    List.of(), EqualityKeys.rule("category"), null)));
        }
        return columns;
    }

    private FieldValueType sourceType(StorageLayout.Rollup rollup, String field) {
        return locator.locate(rollup.sources().get(0), field).get(0).type();
    }

    private static String metricExpr(Metric metric, int index, RowSet source) {
        if (source.rollup()) {
            return switch (metric.op()) {
                case COUNT -> "toInt64(sum(`" + StorageLayout.COUNT_COLUMN + "`))";
                case SUM -> (source.metricTypes().get(index) == FieldValueType.DOUBLE ? "toFloat64" : "toInt64")
                        + "(sum(`sum_" + metric.field().orElseThrow() + "`))";
                case DISTINCT_COUNT -> "toInt64(uniqMerge(`distinct_" + metric.field().orElseThrow() + "`))";
                // spec/ir 3.29: 최솟값들의 최소·최댓값들의 최대(빈 그룹은 NULL), 평균 = 합끼리 ÷ 값 있는 수끼리.
                case MIN -> "min(`min_" + metric.field().orElseThrow() + "`)";
                case MAX -> "max(`max_" + metric.field().orElseThrow() + "`)";
                case AVG -> "if(sum(`count_" + metric.field().orElseThrow() + "`) = 0, NULL, toFloat64(sum(`sum_"
                        + metric.field().orElseThrow() + "`)) / sum(`count_" + metric.field().orElseThrow() + "`))";
                // chooseRollup이 percentile 질의에 롤업을 고르지 않는다(3.34).
                case PERCENTILE -> throw new IllegalStateException("percentile은 롤업으로 답하지 않는다");
            };
        }
        String m = "m" + index;
        return switch (metric.op()) {
            case COUNT -> "toInt64(count())";
            case SUM -> source.metricTypes().get(index) == FieldValueType.DOUBLE
                    ? "toFloat64(ifNull(sum(" + m + "), 0))"
                    : "toInt64(ifNull(sum(" + m + "), 0))";
            case DISTINCT_COUNT -> (metric.approximateAllowed() ? "toInt64(uniq(" : "toInt64(uniqExact(")
                    + m + "))";
            // Nullable 입력의 min·max는 NULL을 건너뛰고, 값이 하나도 없으면 NULL이다(spec/ir 3.21·3.22).
            case MIN -> "min(" + m + ")";
            case MAX -> "max(" + m + ")";
            // spec/ir 3.21·3.25: 값 있는 레코드의 합 ÷ 값 있는 레코드 수(count(m)은 NULL을 세지 않는다). 정수 합은
            // Int128로 더해 넘침으로 부호가 뒤집힌 평균을 내지 않는다. 값이 없으면 NULL.
            case AVG -> "if(count(" + m + ") = 0, NULL, "
                    + (source.metricTypes().get(index) == FieldValueType.DOUBLE
                            ? "sum(" + m + ")" : "toFloat64(sum(toInt128(" + m + ")))")
                    + " / count(" + m + "))";
            case PERCENTILE -> percentileExpr(metric, m);
        };
    }

    /**
     * 백분위(spec/ir 3.30~3.33). 입력은 값 있는·NaN 아닌 값만(3.31), 하나도 없으면 NULL. 정확은 {@code quantileExactInclusive}
     * (선형 보간 Hyndman–Fan 7 = 3.32와 같은 식), 근사는 {@code quantileTDigest}(순위 오차 ≤ 1% 계약 — 엔진 대조 시험이 잰다).
     * {@code p}는 IR에서 1~99 정수로 검사된 값이라 SQL 상수로 써도 안전하다.
     */
    private static String percentileExpr(Metric metric, String m) {
        String value = "toFloat64(" + m + ")";
        String valued = m + " IS NOT NULL AND NOT isNaN(" + value + ")";
        String level = String.format(java.util.Locale.ROOT, "%.2f", metric.percentile().getAsInt() / 100.0);
        String function = metric.approximateAllowed() ? "quantileTDigestIf" : "quantileExactInclusiveIf";
        return "if(countIf(" + valued + ") = 0, NULL, toFloat64(" + function + "(" + level + ")(" + value + ", "
                + valued + ")))";
    }

    /**
     * 집계 뒤 조건(spec/ir §3.6)을 SQL {@code HAVING}으로. 지표 식과 매개변수 리터럴을 비교한다 — 지표가 NULL이면 비교가 NULL이라
     * 그룹이 빠진다(3.38: null이면 모든 op이 거짓). 시각 지표는 마이크로초로 만든 DateTime64와 비교한다. ClickHouse는 HAVING을
     * ORDER BY·LIMIT 앞에서 적용한다(3.36).
     */
    private static String having(Aggregation.GroupBy groupBy, List<Metric> metrics, RowSet source, SqlParams params) {
        if (groupBy.having().isEmpty()) {
            return "";
        }
        List<String> conditions = new ArrayList<>();
        for (HavingCondition condition : groupBy.having()) {
            int index = metricIndex(metrics, condition.key());
            Literal literal = condition.value();
            String value = switch (literal.type()) {
                case INT64 -> params.add("Int64", Long.toString(literal.longValue()));
                case DOUBLE -> params.add("Float64", Double.toString(literal.doubleValue()));
                case TIMESTAMP -> "fromUnixTimestamp64Micro(" + params.add("Int64",
                        Long.toString(micros(literal.timestampValue()))) + ", 'UTC')";
                default -> throw new IllegalStateException("having 리터럴 타입은 검사기가 거절했다: " + literal.type());
            };
            String op = switch (condition.op()) {
                case EQ -> " = ";
                case NE -> " != ";
                case LT -> " < ";
                case LTE -> " <= ";
                case GT -> " > ";
                case GTE -> " >= ";
            };
            conditions.add("(" + metricExpr(metrics.get(index), index, source) + ")" + op + value);
        }
        return " HAVING " + String.join(" AND ", conditions);
    }

    private String canonicalField(Metric metric) {
        return locator.canonical(metric.field().orElseThrow());
    }

    /** 시간 축 필드(spec/ir 3.28). 롤업은 버킷 시작 시각만 가져 그 min·max를 정확히 답할 수 없다(3.29). */
    private boolean timeAxis(Metric metric) {
        String field = canonicalField(metric);
        return field.equals(TimeField.EVENT_TIME.wireName()) || field.equals(TimeField.RECV_TIME.wireName());
    }

    /** min·max·avg·percentile: 값이 없으면 null이 되는 지표(3.22·3.31). */
    private static boolean extremeOrAverage(Metric metric) {
        return metric.op() == MetricOp.MIN || metric.op() == MetricOp.MAX || metric.op() == MetricOp.AVG
                || metric.op() == MetricOp.PERCENTILE;
    }

    /**
     * 지표 칸의 TSV 출력 식. null이 될 수 있는 지표는 값 앞에 {@code v}를 붙이고 null은 빈 글자로 낸다 — TSV의
     * {@code \N}을 따로 풀지 않고, 문자열 지표가 없으므로 빈 글자와 값이 겹치지 않는다. 시각은 epoch 마이크로초다.
     */
    private static String metricOutput(Metric metric, int index, RowSet source) {
        String expr = metricExpr(metric, index, source);
        if (!extremeOrAverage(metric)) {
            return "toString(" + expr + ")";
        }
        String text = metric.op() != MetricOp.AVG && metric.op() != MetricOp.PERCENTILE && source.metricTypes().get(index) == FieldValueType.TIMESTAMP
                ? "toString(toUnixTimestamp64Micro(assumeNotNull(" + expr + ")))"
                : "toString(assumeNotNull(" + expr + "))";
        return "if(isNull(" + expr + "), '', concat('v', " + text + "))";
    }

    /** 지표 칸의 결과 타입(spec/ir 3.23): sum은 본 타입, min·max는 필드 타입 그대로, avg는 언제나 double. */
    private static FieldValueType metricType(Metric metric, int index, RowSet source) {
        return switch (metric.op()) {
            case SUM -> source.metricTypes().get(index) == FieldValueType.DOUBLE
                    ? FieldValueType.DOUBLE : FieldValueType.INT64;
            case MIN, MAX -> source.declaredMetricTypes().get(index);
            case AVG, PERCENTILE -> FieldValueType.DOUBLE;
            case COUNT, DISTINCT_COUNT -> FieldValueType.INT64;
        };
    }

    private static Object metricValue(Metric metric, FieldValueType type, String text) {
        if (!extremeOrAverage(metric)) {
            return type == FieldValueType.DOUBLE ? (Object) Double.parseDouble(text) : (Object) Long.parseLong(text);
        }
        if (text.isEmpty()) {
            return null;
        }
        String value = text.substring(1);
        if (type == FieldValueType.DOUBLE) {
            // ClickHouse는 무한대를 inf·-inf로 쓴다(3.24: ±무한대는 보통 값처럼 비교한다). NaN은 입력에서 이미 뺐다.
            return switch (value) {
                case "inf", "+inf" -> Double.POSITIVE_INFINITY;
                case "-inf" -> Double.NEGATIVE_INFINITY;
                default -> Double.parseDouble(value);
            };
        }
        return scalar(value, type);
    }

    private static List<String> dimensionsOf(Aggregation aggregation) {
        return switch (aggregation) {
            case Aggregation.Count ignored -> List.of();
            case Aggregation.DistinctCount ignored -> List.of();
            case Aggregation.TopN topN -> List.of(topN.field());
            case Aggregation.TimeSeries ts -> ts.groupBy();
            case Aggregation.GroupBy gb -> gb.fields();
        };
    }

    private static List<Metric> metricsOf(Aggregation aggregation) {
        return switch (aggregation) {
            case Aggregation.Count ignored -> List.of(Metric.count());
            case Aggregation.DistinctCount dc -> List.of(new Metric(MetricOp.DISTINCT_COUNT, Optional.of(dc.field()),
                    Optional.empty(), dc.approximate()));
            case Aggregation.TopN topN -> List.of(topN.effectiveMetric());
            case Aggregation.TimeSeries ts -> ts.metrics();
            case Aggregation.GroupBy gb -> gb.metrics();
        };
    }

    /**
     * 이 집계에 쓸 롤업 테이블 이름. 저장소에 묻지 않는다.
     *
     * <p>테스트 전용 창이다: {@code AggregationOutcome}은 간격만 알리고 테이블은 알리지 않아서, "어느 요약 표로
     * 답하는가"(H8)를 ClickHouse 없이 확인하려면 선택 결과를 직접 봐야 한다.
     */
    Optional<String> rollupTableFor(AggregationQuery query) {
        return chooseRollup(query, dimensionsOf(query.aggregation()), metricsOf(query.aggregation()))
                .map(StorageLayout.Rollup::name);
    }

    /** 테스트 전용 창: 원본 질의가 읽을 테이블 이름(기본 범위, {@link #categoryScope}). */
    List<String> tableNamesFor(Optional<FilterNode> filter) {
        return tablesFor(filter).stream().map(StorageLayout.Table::name).toList();
    }

    /**
     * 롤업을 쓸 수 있으면 고른다(Q3: 엔진이 고르고 {@code from_rollup}으로 알린다). 큰 간격부터 본다.
     *
     * <p>조건: 시간 축이 event_time, 시간 범위가 간격에 맞춰져 있음, 시계열 간격이 롤업 간격의 배수, 필터·차원이 모두 롤업
     * 차원, 합계는 그 필드의 {@code sum_} 컬럼, 고유값 개수는 근사 허용 + {@code distinct_} 컬럼, 원천이 한정된 롤업은
     * 필터가 category를 그 원천으로 좁힘.
     *
     * <p>같은 간격·같은 원천 수의 후보가 여럿 답할 수 있으면 <b>키 열이 적은 롤업</b>을 고른다. 키가 적을수록 행이 적고
     * 결과는 같다(같은 원천의 count·sum을 더 거칠게 묶었을 뿐이다). 장비 유형 질의(H8: device_type·device_id로 묶은
     * count)가 {@code rollup_stats_1d}가 아니라 작은 {@code rollup_device_types_1d}로 가는 것이 이 규칙이다.
     * 키가 같으면 선언 순서(정렬이 안정적이다)다.
     */
    private Optional<StorageLayout.Rollup> chooseRollup(AggregationQuery query, List<String> dimensions,
            List<Metric> metrics) {
        TimeRange range = query.timeRange();
        if (range.field() != TimeField.EVENT_TIME) {
            return Optional.empty();
        }
        Set<String> filterFields = new TreeSet<>();
        query.filter().ifPresent(f -> collectFields(f, filterFields));
        Set<String> categories = categoryScope(query.filter());
        List<StorageLayout.Rollup> candidates = new ArrayList<>(layout.rollups());
        candidates.sort(Comparator.comparingLong((StorageLayout.Rollup r) -> intervalMicros(r.interval())).reversed()
                .thenComparingInt(r -> r.sources().size()).thenComparingInt(r -> r.keyColumns().size()));
        for (StorageLayout.Rollup rollup : candidates) {
            long iv = intervalMicros(rollup.interval());
            long from = micros(range.from());
            long to = micros(range.to());
            if (from % iv != 0 || to % iv != 0) {
                continue;
            }
            // spec/ir 3.8a: 시간대가 있으면 버킷 경계가 그 시간대 자정 + 간격의 배수다 — 오프셋이 롤업 단위의 배수일 때만 그 롤업으로
            // 답한다(Asia/Seoul +09:00은 1h는 되고 1d는 안 된다). 아니면 더 잘은 롤업·원본으로 내려간다.
            if (query.aggregation() instanceof Aggregation.TimeSeries ts && !dev.clipsplatform.data.query.ir.TimeBuckets
                    .rollupAligned(ts.interval(), ts.timeZone(), iv, range.from(), range.to())) {
                continue;
            }
            Set<String> keys = new TreeSet<>();
            for (StorageLayout.RollupColumn column : rollup.keyColumns()) {
                if (!column.field().isEmpty()) {
                    keys.add(column.field());
                }
            }
            Set<String> metricColumns = new TreeSet<>();
            rollup.metricColumns().forEach(c -> metricColumns.add(c.name()));
            // 원천이 질의의 카테고리 범위를 덮어야 한다. 카테고리 칸이 없는 롤업은 원천 하나면 상수로 붙이고(rollupTableExpr),
            // 원천이 여럿이면 카테고리로 가를 수 없으므로 범위가 원천과 똑같을 때만(카테고리 조건·차원 없이) 쓴다.
            // F11: A11이 metrics 테이블을 더한 뒤 "원천 = 모든 테이블"이 아니게 된 device_types(카테고리 칸 없음, 원천 넷)가
            // 카테고리 상수 traffic으로 group_by(category)에 답하던 것을 막는다.
            Set<String> sources = new TreeSet<>();
            rollup.sources().forEach(s -> sources.add(s.substring(StorageLayout.TABLE_PREFIX.length())));
            if (categories.isEmpty() || !sources.containsAll(categories)) {
                continue;
            }
            if (!keys.contains("category")) {
                if (sources.size() == 1) {
                    keys.add("category");
                } else if (!sources.equals(categories)) {
                    continue;
                }
            }
            boolean ok = true;
            for (String field : filterFields) {
                ok &= keys.contains(locator.canonical(field));
            }
            for (String dimension : dimensions) {
                ok &= keys.contains(locator.canonical(dimension));
            }
            for (Metric metric : metrics) {
                ok &= switch (metric.op()) {
                    case COUNT -> true;
                    case SUM -> metricColumns.contains("sum_" + locator.canonical(metric.field().orElseThrow()));
                    // 롤업의 고유값 상태(uniqState)는 원래 값으로 만들어졌다. 비교 키가 있는 문자열 필드는 키로 세야 하므로
                    // (§3.18) 롤업으로 답하지 않는다 — 지금 롤업 고유값은 IP뿐이라 해당하지 않지만 차원을 더하면 걸린다.
                    case DISTINCT_COUNT -> metric.approximateAllowed()
                            && metricColumns.contains("distinct_" + locator.canonical(metric.field().orElseThrow()))
                            && locator.locate(rollup.sources().get(0), metric.field().orElseThrow()).stream()
                                    .allMatch(loc -> loc.keyColumn() == null);
                    // spec/ir 3.29: min·max는 최솟값·최댓값 상태(min_<f>·max_<f>), avg는 합 + 값 있는 수 상태(sum_<f>·count_<f>,
                    // F11)가 롤업에 있어야 한다. 없으면 원본에서 답한다 — 롤업 값으로 근사하지 않는다(평균의 평균, 전체 건수
                    // 나누기 금지). 시각 축(event_time·recv_time)의 min·max는 버킷 정밀도라 롤업으로 답하지 않는다.
                    case MIN -> !timeAxis(metric) && metricColumns.contains("min_" + canonicalField(metric));
                    case MAX -> !timeAxis(metric) && metricColumns.contains("max_" + canonicalField(metric));
                    case AVG -> metricColumns.contains("sum_" + canonicalField(metric))
                            && metricColumns.contains("count_" + canonicalField(metric));
                    // 3.34: 합칠 수 있는 백분위 상태가 롤업에 없다 — 원본에서 답한다.
                    case PERCENTILE -> false;
                };
            }
            if (ok) {
                return Optional.of(rollup);
            }
        }
        return Optional.empty();
    }

    // ------------------------------------------------------------------ 공통

    private static String where(String table, TimeRange range, Optional<FilterNode> filter, ExecutionContext ctx,
            FilterCompiler compiler) {
        SqlParams params = compilerParams(compiler);
        StringBuilder where = new StringBuilder();
        // 테넌트가 가장 먼저다. IR이 아니라 실행 맥락에서만 온다 (§3.1).
        where.append("`tenant_id` = ").append(params.add("UInt32", Integer.toUnsignedString(ctx.tenantId())));
        if (!ctx.siteIds().isEmpty()) {
            where.append(" AND `site_id` IN ").append(params.add("Array(UInt32)", sites(ctx)));
        }
        String time = "`" + range.field().wireName() + "`";
        where.append(" AND ").append(time).append(" >= fromUnixTimestamp64Micro(")
                .append(params.add("Int64", Long.toString(micros(range.from())))).append(", 'UTC')");
        where.append(" AND ").append(time).append(" < fromUnixTimestamp64Micro(")
                .append(params.add("Int64", Long.toString(micros(range.to())))).append(", 'UTC')");
        filter.ifPresent(f -> where.append(" AND ").append(compiler.compile(f)));
        return where.toString();
    }

    // FilterCompiler와 같은 매개변수 묶음을 써야 자리표 번호가 겹치지 않는다.
    private static SqlParams compilerParams(FilterCompiler compiler) {
        return compiler.params();
    }

    private static String sites(ExecutionContext ctx) {
        List<String> values = new ArrayList<>();
        for (Integer site : new TreeSet<>(ctx.siteIds())) {
            values.add(Integer.toUnsignedString(site));
        }
        return "[" + String.join(",", values) + "]";
    }

    /** 필터가 category를 좁히면 그 카테고리의 테이블만, 아니면 기본 범위({@link #categoryScope})의 테이블. */
    private List<StorageLayout.Table> tablesFor(Optional<FilterNode> filter) {
        Set<String> categories = categoryScope(filter);
        List<StorageLayout.Table> tables = new ArrayList<>();
        for (StorageLayout.Table table : layout.tables()) {
            if (categories.contains(table.category())) {
                tables.add(table);
            }
        }
        // 맞는 테이블이 없어도 빈 결과를 내야 한다. 가장 앞 테이블을 두면 category 조건이 상수 거짓이 되어 0행이다.
        return tables.isEmpty() ? List.of(layout.tables().get(0)) : tables;
    }

    /**
     * 질의가 보는 카테고리. category 조건이 있으면 그것, 없으면 기본 범위 = 모든 테이블에서 {@link DefaultScope#EXCLUDED}
     * (metrics)를 뺀 것. 카운터 레코드가 이벤트 건수에 섞이지 않고, 원천에 metrics가 없는 이벤트 롤업(stats 등)을
     * 계속 고를 수 있게 한다(spec/journal/expand.md §6, F11 ④). 기준 구현·Lucene도 같은 규칙이다.
     */
    private Set<String> categoryScope(Optional<FilterNode> filter) {
        Set<String> categories = categoryConstraint(filter);
        if (!categories.isEmpty()) {
            return categories;
        }
        Set<String> scope = new LinkedHashSet<>();
        for (StorageLayout.Table table : layout.tables()) {
            if (!DefaultScope.EXCLUDED.contains(table.category())) {
                scope.add(table.category());
            }
        }
        return scope;
    }

    /** 최상위 AND의 {@code category eq/in} 조건이 허용하는 카테고리. 조건이 없으면 빈 집합(= 전부). */
    private Set<String> categoryConstraint(Optional<FilterNode> filter) {
        if (filter.isEmpty()) {
            return Set.of();
        }
        List<FilterNode> conjuncts = filter.get() instanceof FilterNode.And and ? and.nodes() : List.of(filter.get());
        for (FilterNode node : conjuncts) {
            if (node instanceof FilterNode.Compare c && c.compareOp() == dev.clipsplatform.data.query.ir.CompareOp.EQ
                    && locator.canonical(c.field()).equals("category") && c.value().type() == LiteralType.STRING) {
                return Set.of(categoryKey(c.value().stringValue()));
            }
            if (node instanceof FilterNode.In in && locator.canonical(in.field()).equals("category")
                    && in.values().stream().allMatch(v -> v.type() == LiteralType.STRING)) {
                Set<String> values = new LinkedHashSet<>();
                in.values().forEach(v -> values.add(categoryKey(v.stringValue())));
                return values;
            }
        }
        return Set.of();
    }

    /** category 리터럴을 필드 collation으로 접는다. 테이블의 카테고리 이름은 이미 키 꼴이다(StorageLayout이 검사). */
    private static String categoryKey(String literal) {
        return EqualityKeys.rule("category").key(FieldValueType.STRING, literal);
    }

    private static void collectFields(FilterNode node, Set<String> out) {
        switch (node) {
            case FilterNode.And and -> and.nodes().forEach(n -> collectFields(n, out));
            case FilterNode.Or or -> or.nodes().forEach(n -> collectFields(n, out));
            case FilterNode.Not not -> collectFields(not.node(), out);
            case FilterNode.Compare c -> out.add(c.field());
            case FilterNode.In in -> out.add(in.field());
            case FilterNode.Range r -> out.add(r.field());
            case FilterNode.Match m -> out.add(m.field());
            case FilterNode.Pattern p -> out.add(p.field());
            case FilterNode.Exists e -> out.add(e.field());
        }
    }

    /**
     * 테이블들을 가로지른 필드의 값 타입. 정수는 Int64로 넓힌다. 한 테이블에 자리가 둘 이상(모듈마다 타입이 다른
     * 장비 칸)이거나 테이블마다 타입이 다르면 하나의 컬럼으로 정렬·집계할 수 없어 미지원으로 거절한다(§3.8).
     */
    private FieldValueType unifiedType(List<StorageLayout.Table> tables, String field, String use)
            throws QueryException {
        FieldValueType type = null;
        for (StorageLayout.Table table : tables) {
            List<Location> locations = locator.locate(table.name(), field);
            if (locations.size() > 1) {
                throw unsupported("모듈마다 타입이 다른 필드로는 " + use + "할 수 없다: " + field);
            }
            if (locations.isEmpty()) {
                continue;
            }
            FieldValueType t = widen(locations.get(0).type());
            if (type != null && type != t) {
                throw unsupported("테이블마다 타입이 다른 필드로는 " + use + "할 수 없다: " + field);
            }
            type = t;
        }
        return type == null ? FieldValueType.STRING : type;
    }

    /**
     * 필드의 선언 타입(넓히지 않은 것). min·max 결과 칸 타입이다(3.23 — int32 필드는 int32). 값은 넓힌 Int64로
     * 계산해도 범위가 같다. 어느 테이블에도 자리가 없으면 int64로 둔다(값은 늘 null이다).
     */
    private FieldValueType declaredType(List<StorageLayout.Table> tables, String field) {
        for (StorageLayout.Table table : tables) {
            List<Location> locations = locator.locate(table.name(), field);
            if (!locations.isEmpty()) {
                return locations.get(0).type();
            }
        }
        return FieldValueType.INT64;
    }

    private static FieldValueType widen(FieldValueType type) {
        return type == FieldValueType.INT32 ? FieldValueType.INT64 : type;
    }

    /** 차원의 표기 값(§3.17): 정규화가 있는 필드(country, upper_ascii)는 정규화된 값 = 키, 그 밖은 원래 값. */
    private String displayExpr(StorageLayout.Table table, String field, FieldValueType type, FilterCompiler filter) {
        List<Location> locations = locator.locate(table.name(), field);
        if (!locations.isEmpty() && foldOf(locations.get(0)) == EqualityKeys.Fold.UPPER_ASCII) {
            return keyExpr(table, field, type, filter);
        }
        return valueExpr(table, field, type, filter);
    }

    /** 차원의 묶음 키·문자열 distinct_count의 입력(§3.16·3.18): 저장된 비교 키(값과 같으면 값). 키가 없으면 값. */
    private String keyExpr(StorageLayout.Table table, String field, FieldValueType type, FilterCompiler filter) {
        List<Location> locations = locator.locate(table.name(), field);
        if (locations.isEmpty() || locations.get(0).keyColumn() == null) {
            return valueExpr(table, field, type, filter);
        }
        Location loc = locations.get(0);
        String keyed = filter.keyed(loc);
        String value = loc.isMap() ? "if(" + filter.present(loc).orElseThrow() + ", " + keyed + ", NULL)" : keyed;
        return cast(value, type);
    }

    private static EqualityKeys.Fold foldOf(Location loc) {
        boolean text = loc.type() == FieldValueType.STRING || loc.type() == FieldValueType.COUNTRY;
        return text && loc.keyColumn() != null ? EqualityKeys.fold(loc.rule(), loc.type()) : EqualityKeys.Fold.NONE;
    }

    /** i번째 차원의 결과 값 식: 그룹 안 표기 값의 최솟값(§3.17). */
    private static String rep(int i) {
        return "min(d" + i + ")";
    }

    /** 테이블에서 필드 값을 고른 타입의 Nullable 식으로. 자리가 없으면 NULL. */
    private String valueExpr(StorageLayout.Table table, String field, FieldValueType type, FilterCompiler filter) {
        List<Location> locations = locator.locate(table.name(), field);
        if (locations.isEmpty()) {
            return "CAST(NULL AS Nullable(" + chType(type) + "))";
        }
        Location loc = locations.get(0);
        String value = loc.isMap()
                ? "if(" + filter.present(loc).orElseThrow() + ", " + filter.value(loc) + ", NULL)"
                : "`" + loc.column() + "`";
        return cast(value, type);
    }

    private static String cast(String expr, FieldValueType type) {
        return "CAST(" + expr + " AS Nullable(" + chType(type) + "))";
    }

    static String chType(FieldValueType type) {
        return switch (type) {
            case STRING, COUNTRY -> "String";
            case INT32 -> "Int32";
            case INT64 -> "Int64";
            case DOUBLE -> "Float64";
            case BOOL -> "Bool";
            case IP -> "IPv6";
            case TIMESTAMP -> "DateTime64(6, 'UTC')";
            case STRING_LIST -> "Array(String)";
            case INT64_LIST -> "Array(Int64)";
        };
    }

    /** 집계 표에 담을 글자 표현. 기준 구현의 scalar()와 같게: IP는 IPv4면 점 표기, 시각은 마이크로초. */
    private static String textOf(String column, FieldValueType type) {
        return switch (type) {
            case IP -> "replaceRegexpOne(toString(" + column + "), '^::ffff:(\\\\d+\\\\.\\\\d+\\\\.\\\\d+\\\\.\\\\d+)$', '\\\\1')";
            case TIMESTAMP -> "toString(toUnixTimestamp64Micro(" + column + "))";
            default -> "toString(" + column + ")";
        };
    }

    private static Object scalar(String text, FieldValueType type) {
        return switch (type) {
            case INT32, INT64 -> Long.parseLong(text);
            case DOUBLE -> Double.parseDouble(text);
            case BOOL -> text.equals("true") || text.equals("1");
            case TIMESTAMP -> instantText(Long.parseLong(text));
            default -> text;
        };
    }

    /** 기준 구현의 집계 정렬을 따른다(결정적 순서). */
    private static void sortRows(Aggregation aggregation, List<List<Object>> rows, List<String> dimensions,
            List<Metric> metrics) {
        Comparator<List<Object>> byDims = (l, r) -> {
            int offset = aggregation instanceof Aggregation.TimeSeries ? 1 : 0;
            for (int i = 0; i < dimensions.size(); i++) {
                int c = compareScalars(l.get(offset + i), r.get(offset + i));
                if (c != 0) {
                    return c;
                }
            }
            return 0;
        };
        switch (aggregation) {
            case Aggregation.TimeSeries ignored -> rows.sort(Comparator.<List<Object>, Object>comparing(
                    row -> row.get(0), ClickHouseEngine::compareScalars).thenComparing(byDims));
            case Aggregation.TopN topN -> {
                Comparator<List<Object>> byMetric = (l, r) -> compareScalars(l.get(1), r.get(1));
                Comparator<List<Object>> ordered = topN.effectiveOrder() == SortOrder.DESC ? byMetric.reversed() : byMetric;
                rows.sort(nullMetricsLast(1).thenComparing(ordered).thenComparing(byDims));
            }
            case Aggregation.GroupBy gb -> {
                List<String> names = new ArrayList<>(dimensions);
                metrics.forEach(m -> names.add(m.columnName()));
                rows.sort((l, r) -> {
                    for (AggSortKey key : gb.effectiveSort()) {
                        int i = names.indexOf(key.key());
                        if (i >= dimensions.size() && (l.get(i) == null || r.get(i) == null)) {
                            // spec/ir 3.26: 지표 null은 방향과 무관하게 맨 뒤.
                            int c = Boolean.compare(l.get(i) == null, r.get(i) == null);
                            if (c != 0) {
                                return c;
                            }
                            continue;
                        }
                        int c = compareScalars(l.get(i), r.get(i));
                        if (key.order() == SortOrder.DESC) {
                            c = -c;
                        }
                        if (c != 0) {
                            return c;
                        }
                    }
                    return byDims.compare(l, r);
                });
            }
            default -> {
                // 한 행이다.
            }
        }
    }

    /** 지표 칸 {@code column}이 null인 행을 뒤로 보낸다(spec/ir 3.26). null끼리·값끼리는 같다고 본다. */
    private static Comparator<List<Object>> nullMetricsLast(int column) {
        return (l, r) -> Boolean.compare(l.get(column) == null, r.get(column) == null);
    }

    /** {@code InMemoryQueryEngine.compareScalars}와 같다: null이 가장 작고, 수는 수로, 나머지는 글자로. */
    private static int compareScalars(Object left, Object right) {
        if (left == null || right == null) {
            return Boolean.compare(left != null, right != null);
        }
        if (left instanceof Number l && right instanceof Number r) {
            return Double.compare(l.doubleValue(), r.doubleValue());
        }
        if (left instanceof Boolean l && right instanceof Boolean r) {
            return Boolean.compare(l, r);
        }
        return compareCodePoints(left.toString(), right.toString());
    }

    /** 코드 포인트 순서(= UTF-8 바이트 순서). {@link String#compareTo}의 UTF-16 순서와 보조 평면 글자에서 다르다. */
    static int compareCodePoints(String left, String right) {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            int a = left.codePointAt(i);
            int b = right.codePointAt(j);
            if (a != b) {
                return Integer.compare(a, b);
            }
            i += Character.charCount(a);
            j += Character.charCount(b);
        }
        return Integer.compare(left.length() - i, right.length() - j);
    }

    private static int metricIndex(List<Metric> metrics, String name) {
        for (int i = 0; i < metrics.size(); i++) {
            if (metrics.get(i).columnName().equals(name)) {
                return i;
            }
        }
        throw new IllegalArgumentException("모르는 정렬 키: " + name);
    }

    /** 묶음 키 목록 {@code g0, g1, …}. */
    private static String groupList(int n) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            names.add("g" + i);
        }
        return String.join(", ", names);
    }

    // ------------------------------------------------------------------ 검색 행

    /** 검색 결과 컬럼 하나(UNION의 모든 가지가 같은 이름·타입으로 낸다). */
    private record UnionColumn(String alias, String chType, Kind kind, String field, FieldValueType type,
            Map<String, String> expressions) {
        String expression(StorageLayout.Table table) {
            String expr = expressions.get(table.name());
            return expr != null ? expr : "CAST(NULL AS " + chType + ")";
        }
    }

    private enum Kind { HEADER, FIELD, MAP, RAW }

    private List<UnionColumn> searchColumns(List<StorageLayout.Table> tables, boolean withRaw) {
        Map<String, UnionColumn> columns = new LinkedHashMap<>();
        for (StorageLayout.Table table : tables) {
            for (StoredColumn column : table.columns()) {
                String name = column.name();
                switch (column.source()) {
                    case HEADER -> {
                        if (column.fieldId() == FieldIds.TENANT_ID) {
                            continue; // 레지스트리가 숨기는 이름이다(H2). 행에도 내지 않는다.
                        }
                        FieldMeta meta = FieldIds.metaById(column.fieldId()).orElseThrow();
                        String expr = meta.type() == FieldIds.FieldType.TIMESTAMP
                                ? "toUnixTimestamp64Micro(`" + name + "`)" : "`" + name + "`";
                        String type = meta.type() == FieldIds.FieldType.TIMESTAMP ? "Int64" : column.type();
                        columns.computeIfAbsent(name, k -> new UnionColumn(name, type, Kind.HEADER, name,
                                FieldLocator.valueType(meta.type()), new LinkedHashMap<>())).expressions()
                                .put(table.name(), expr);
                    }
                    case FIELD -> {
                        FieldMeta meta = FieldIds.metaById(column.fieldId()).orElseThrow();
                        String type = column.type().startsWith("LowCardinality(")
                                ? column.type().substring("LowCardinality(".length(), column.type().length() - 1)
                                : column.type();
                        columns.computeIfAbsent(name, k -> new UnionColumn(name, type, Kind.FIELD, name,
                                FieldLocator.valueType(meta.type()), new LinkedHashMap<>())).expressions()
                                .put(table.name(), "CAST(`" + name + "` AS " + type + ")");
                    }
                    case DEVICE_MAP -> columns.computeIfAbsent(name, k -> new UnionColumn(name,
                            column.type(), Kind.MAP, name, FieldValueType.STRING, new LinkedHashMap<>()))
                            .expressions().put(table.name(), "`" + name + "`");
                    case RAW -> {
                        if (withRaw) {
                            columns.computeIfAbsent(name, k -> new UnionColumn(name, "String", Kind.RAW, name,
                                    FieldValueType.STRING, new LinkedHashMap<>())).expressions()
                                    .put(table.name(), "`" + name + "`");
                        }
                    }
                    default -> {
                        // 멱등 키·flags·schema_version·dev_raw·category(ALIAS)는 따로 다루거나 내지 않는다.
                    }
                }
            }
        }
        return List.copyOf(columns.values());
    }

    private void readRow(RowBinaryReader in, List<UnionColumn> columns, ClickHouseResultRow row,
            Set<String> projection, StorageLayout.Table table) throws IOException {
        int moduleId = 0;
        for (UnionColumn column : columns) {
            switch (column.kind()) {
                case HEADER -> {
                    long value = switch (column.chType()) {
                        case "UInt32" -> in.readUInt32();
                        default -> in.readInt64();
                    };
                    if (column.field().equals("module_id")) {
                        moduleId = (int) value;
                    }
                    emit(row, projection, column.field(), column.type(), value);
                }
                case FIELD -> {
                    if (in.readIsNull()) {
                        continue;
                    }
                    emit(row, projection, column.field(), column.type(), readValue(in, column.type()));
                }
                case MAP -> {
                    DeviceMap map = mapOf(column.alias());
                    int count = in.readCount();
                    for (int i = 0; i < count; i++) {
                        String key = in.readString();
                        Object value = readMapValue(in, map);
                        FieldValueType type = locator.deviceType(moduleId, key).orElse(mapType(map));
                        emit(row, projection, key, type, value);
                    }
                }
                case RAW -> row.raw(in.readStringBytes());
            }
        }
    }

    private static void emit(ClickHouseResultRow row, Set<String> projection, String name, FieldValueType type,
            Object value) {
        if (projection.isEmpty() || projection.contains(name)) {
            row.add(name, type, value);
        }
    }

    private static Object readValue(RowBinaryReader in, FieldValueType type) throws IOException {
        return switch (type) {
            case STRING, COUNTRY -> in.readString();
            case INT32 -> (long) in.readInt32();
            case INT64, TIMESTAMP -> in.readInt64();
            case DOUBLE -> in.readFloat64();
            case BOOL -> in.readBool();
            case IP -> unmapIp(in.readIpv6());
            case STRING_LIST, INT64_LIST -> throw new IllegalStateException("목록 컬럼이 없다");
        };
    }

    private static Object readNullable(RowBinaryReader in, FieldValueType type) throws IOException {
        if (in.readIsNull()) {
            return null;
        }
        return switch (type) {
            case INT32 -> (long) in.readInt32();
            default -> readValue(in, type);
        };
    }

    private static Object readMapValue(RowBinaryReader in, DeviceMap map) throws IOException {
        return switch (map) {
            case STR -> in.readString();
            case I64, TS -> in.readInt64();
            case F64 -> in.readFloat64();
            case BOOL -> in.readBool();
            case IP -> unmapIp(in.readIpv6());
            case STR_LIST -> {
                int n = in.readCount();
                List<String> values = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    values.add(in.readString());
                }
                yield List.copyOf(values);
            }
            case I64_LIST -> {
                int n = in.readCount();
                long[] values = new long[n];
                for (int i = 0; i < n; i++) {
                    values[i] = in.readInt64();
                }
                yield values;
            }
        };
    }

    private static FieldValueType mapType(DeviceMap map) {
        return switch (map) {
            case STR -> FieldValueType.STRING;
            case I64 -> FieldValueType.INT64;
            case F64 -> FieldValueType.DOUBLE;
            case BOOL -> FieldValueType.BOOL;
            case IP -> FieldValueType.IP;
            case TS -> FieldValueType.TIMESTAMP;
            case STR_LIST -> FieldValueType.STRING_LIST;
            case I64_LIST -> FieldValueType.INT64_LIST;
        };
    }

    private static DeviceMap mapOf(String column) {
        for (DeviceMap map : DeviceMap.values()) {
            if (map.column().equals(column)) {
                return map;
            }
        }
        throw new IllegalStateException("모르는 Map 컬럼: " + column);
    }

    /** IPv4-mapped면 4바이트로 되돌린다(저장 때 IPv4였다). */
    private static byte[] unmapIp(byte[] v6) {
        for (int i = 0; i < 10; i++) {
            if (v6[i] != 0) {
                return v6;
            }
        }
        if ((v6[10] & 0xFF) == 0xFF && (v6[11] & 0xFF) == 0xFF) {
            return new byte[] {v6[12], v6[13], v6[14], v6[15]};
        }
        return v6;
    }

    private Set<String> canonicalSet(List<String> fields, String timeField) {
        Set<String> out = new TreeSet<>();
        for (String field : fields) {
            out.add(locator.canonical(field));
            out.add(field);
        }
        out.add(timeField);
        return out;
    }

    // ------------------------------------------------------------------ 커서

    /** 레코드 검색의 tiebreaker 조건: (카테고리, stream·generation 해시, offset)가 마지막 행보다 뒤. */
    private static String recordTail(CursorState c, SqlParams params) {
        String cat = params.add("String", c.category());
        String sg = params.add("UInt64", Long.toUnsignedString(c.streamGeneration()));
        String off = params.add("UInt64", Long.toUnsignedString(c.offset()));
        return "(__cat, __sg, __off) > (" + cat + ", " + sg + ", " + off + ")";
    }

    /**
     * 커서 이어 읽기 조건: (정렬 키…, tiebreaker)가 마지막 행보다 뒤. 값이 없는 키는 가장 작다.
     *
     * @param values 마지막 행의 정렬 값
     * @param tail   정렬 키가 모두 같을 때 "뒤"를 가르는 tiebreaker 조건(레코드: 카테고리·offset, 공격: 공격 키)
     */
    private static String after(List<Object> values, List<SortKey> sort, List<FieldValueType> types, SqlParams params,
            String tail) {
        List<String> disjuncts = new ArrayList<>();
        List<String> equalPrefix = new ArrayList<>();
        for (int i = 0; i < sort.size(); i++) {
            String s = "__s" + i;
            Object value = values.get(i);
            boolean desc = sort.get(i).order() == SortOrder.DESC;
            String eq;
            String later;
            if (value == null) {
                eq = s + " IS NULL";
                later = desc ? "0" : s + " IS NOT NULL";
            } else {
                // 디코드한 커서 값은 이미 매개변수 글자다. 이번 질의에서 읽은 값이면 글자로 바꾼다.
                String text = value instanceof String decoded && types.get(i) != FieldValueType.STRING
                        && types.get(i) != FieldValueType.COUNTRY ? decoded : paramText(value, types.get(i));
                String p = params.add(chType(types.get(i)), text);
                eq = "ifNull(" + s + " = " + p + ", 0)";
                later = desc ? "(" + s + " IS NULL OR ifNull(" + s + " < " + p + ", 0))"
                        : "ifNull(" + s + " > " + p + ", 0)";
            }
            List<String> clause = new ArrayList<>(equalPrefix);
            clause.add(later);
            disjuncts.add("(" + String.join(" AND ", clause) + ")");
            equalPrefix.add(eq);
        }
        List<String> last = new ArrayList<>(equalPrefix);
        last.add(tail);
        disjuncts.add("(" + String.join(" AND ", last) + ")");
        return "(" + String.join(" OR ", disjuncts) + ")";
    }

    private static String paramText(Object value, FieldValueType type) {
        return switch (type) {
            case IP -> FilterCompiler.ipv6Text(dev.clipsplatform.data.query.ir.IpAddress.parse(ipText((byte[]) value)));
            case TIMESTAMP -> DT64.format(Instant.ofEpochSecond(Math.floorDiv((Long) value, 1_000_000L),
                    Math.floorMod((Long) value, 1_000_000L) * 1_000L));
            case DOUBLE -> new BigDecimal((Double) value).toPlainString();
            default -> value.toString();
        };
    }

    private static String ipText(byte[] bytes) {
        try {
            return java.net.InetAddress.getByAddress(bytes).getHostAddress();
        } catch (java.net.UnknownHostException e) {
            throw new IllegalStateException("IP 길이가 틀렸다", e);
        }
    }

    /** 커서 내용: 지문, 마지막 행의 정렬 값, 카테고리, (stream, generation) 해시, offset. */
    private record CursorState(String fingerprint, List<Object> values, String category, long streamGeneration,
            long offset) {

        String encode(List<FieldValueType> types) {
            StringBuilder payload = new StringBuilder(CURSOR_FORMAT).append('\n').append(fingerprint).append('\n')
                    .append(category).append('\n').append(Long.toUnsignedString(streamGeneration)).append('\n')
                    .append(Long.toUnsignedString(offset));
            for (int i = 0; i < values.size(); i++) {
                Object v = values.get(i);
                payload.append('\n').append(v == null ? "-" : "+" + b64(paramText(v, types.get(i))));
            }
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(payload.toString().getBytes(StandardCharsets.UTF_8));
        }

        static CursorState decode(String encoded, String expectedFingerprint) throws QueryException {
            String[] parts;
            try {
                parts = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8).split("\n", -1);
            } catch (IllegalArgumentException e) {
                throw new QueryException(ProblemTypes.INVALID_CURSOR, "커서를 읽을 수 없다");
            }
            if (parts.length < 5 || !CURSOR_FORMAT.equals(parts[0])) {
                throw new QueryException(ProblemTypes.INVALID_CURSOR, "커서를 읽을 수 없다");
            }
            if (!expectedFingerprint.equals(parts[1])) {
                throw new QueryException(ProblemTypes.INVALID_CURSOR, "커서를 만든 질의와 time_range·filter·sort가 다르다");
            }
            List<Object> values = new ArrayList<>();
            try {
                for (int i = 5; i < parts.length; i++) {
                    // 값은 글자 그대로 매개변수로 보낸다(SQL에 이어 붙이지 않는다). 타입이 틀리면 ClickHouse가 거절한다.
                    values.add(parts[i].equals("-") ? null : new String(Base64.getUrlDecoder()
                            .decode(parts[i].substring(1)), StandardCharsets.UTF_8));
                }
                if (!parts[2].matches("[a-z_]{1,32}")) {
                    throw new IllegalArgumentException("카테고리");
                }
                return new CursorState(parts[1], values, parts[2], Long.parseUnsignedLong(parts[3]),
                        Long.parseUnsignedLong(parts[4]));
            } catch (IllegalArgumentException e) {
                throw new QueryException(ProblemTypes.INVALID_CURSOR, "커서를 읽을 수 없다");
            }
        }

        static String b64(String text) {
            return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 지문: 원천·시간 범위·필터·정렬. MemoryCursor와 같은 재료다. */
    private static String fingerprint(SearchQuery query) {
        StringBuilder material = new StringBuilder();
        material.append(query.source().wireName());
        material.append(IrWriter.write(query.timeRange()).toJson());
        query.filter().ifPresent(filter -> material.append(IrWriter.write(filter).toJson()));
        for (SortKey key : query.effectiveSort()) {
            material.append(key.field()).append(key.order().wireName());
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.toString()
                    .getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256을 쓸 수 없다", e);
        }
    }

    // ------------------------------------------------------------------ 실행

    /** {@code storeTookMillis}: ClickHouse 서버 안 실행 시간({@link QuerySummary#elapsedMillis}). */
    private record Tsv(List<String[]> rows, OptionalLong scannedRows, OptionalLong storeTookMillis) {
    }

    private Tsv tsv(String sql, SqlParams params, ExecutionContext ctx) throws QueryException {
        String queryId = queryId(ctx);
        try {
            ClickHouseConnection.Response response = connection.stream(sql + " FORMAT TabSeparated", params.values(),
                    settings(ctx), queryId, clientTimeout(ctx));
            String body;
            try (InputStream in = response.body()) {
                body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
            List<String[]> rows = new ArrayList<>();
            for (String line : body.split("\n")) {
                if (line.isEmpty()) {
                    continue;
                }
                String[] cells = line.split("\t", -1);
                for (int i = 0; i < cells.length; i++) {
                    cells[i] = unescapeTsv(cells[i]);
                }
                rows.add(cells);
            }
            return new Tsv(rows, QuerySummary.readRows(response.summary()),
                    QuerySummary.elapsedMillis(response.summary()));
        } catch (ClickHouseException e) {
            throw translate(e, queryId);
        } catch (IOException e) {
            throw new QueryException(ProblemTypes.ENGINE_UNAVAILABLE, "ClickHouse 결과를 읽지 못했다", e);
        }
    }

    private static String unescapeTsv(String cell) {
        if (cell.indexOf('\\') < 0) {
            return cell;
        }
        StringBuilder out = new StringBuilder(cell.length());
        for (int i = 0; i < cell.length(); i++) {
            char c = cell.charAt(i);
            if (c == '\\' && i + 1 < cell.length()) {
                char n = cell.charAt(++i);
                out.append(switch (n) {
                    case 't' -> '\t';
                    case 'n' -> '\n';
                    case 'r' -> '\r';
                    case '0' -> '\0';
                    case 'b' -> '\b';
                    case 'f' -> '\f';
                    default -> n;
                });
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * 질의마다 거는 ClickHouse 상한. 서버가 끝까지 계산한 뒤 보내게 해서({@code wait_end_of_query}) 오류가 결과 중간에
     * 섞이지 않고, 응답 헤더의 요약에 실제로 훑은 행 수가 담긴다. 결과는 서버 쪽 버퍼(넘치면 임시 파일)에 있고
     * 이쪽은 여전히 한 행씩 읽는다. 메모리를 많이 쓰는 쪽은 이 버퍼가 아니라 넓은 행의 정렬이다(검색은 페이지로
     * 나눈다, {@link #DEFAULT_SEARCH_PAGE_ROWS}).
     */
    private static Map<String, String> settings(ExecutionContext ctx) {
        return settings(ctx, ctx.timeout());
    }

    /**
     * {@link #settings(ExecutionContext)}와 같고 시간 상한만 따로 준다.
     *
     * @param timeout 이 질의에 남은 시간. 검색은 페이지마다 줄어든다
     */
    private static Map<String, String> settings(ExecutionContext ctx, Duration timeout) {
        Map<String, String> s = new LinkedHashMap<>();
        s.put("readonly", "2");
        s.put("wait_end_of_query", "1");
        s.put("send_progress_in_http_headers", "0");
        s.put("cancel_http_readonly_queries_on_client_close", "1");
        s.put("transform_null_in", "1");
        // 초 단위지만 소수를 받는다. 밀리초까지 넘긴다.
        s.put("max_execution_time", String.format(java.util.Locale.ROOT, "%.3f",
                Math.max(1, timeout.toMillis()) / 1000.0));
        s.put("timeout_overflow_mode", "throw");
        if (ctx.maxScannedRows() > 0) {
            s.put("max_rows_to_read", Long.toString(ctx.maxScannedRows()));
            s.put("read_overflow_mode", "throw");
        }
        if (ctx.maxBytes() > 0) {
            s.put("max_memory_usage", Long.toString(ctx.maxBytes()));
        }
        return s;
    }

    private static Duration clientTimeout(ExecutionContext ctx) {
        return clientTimeout(ctx.timeout());
    }

    private static Duration clientTimeout(Duration serverTimeout) {
        // 서버 상한보다 조금 길게: 서버가 먼저 TIMEOUT_EXCEEDED로 끊는 것이 정상 경로다.
        return serverTimeout.plusSeconds(2);
    }

    /** 남은 시간. 다 썼으면 시간 초과다 — 페이지·단계마다 본다(§3.6: 시간 상한은 검색 전체에 하나). */
    private static Duration remaining(long deadline) throws QueryTimeoutException {
        Duration remaining = Duration.ofNanos(deadline - System.nanoTime());
        if (remaining.isNegative() || remaining.isZero()) {
            throw new QueryTimeoutException("실행 시간 상한을 넘었다");
        }
        return remaining;
    }

    /** 페이지 요약 값을 더한다. 한 페이지라도 값이 없으면 합도 없다(null). */
    private static Long add(Long sum, OptionalLong value) {
        return sum == null || value.isEmpty() ? null : sum + value.getAsLong();
    }

    private String queryId(ExecutionContext ctx) {
        String prefix = ctx.requestId() == null ? "" : ctx.requestId().replaceAll("[^A-Za-z0-9_-]", "");
        if (prefix.length() > 64) {
            prefix = prefix.substring(0, 64);
        }
        return (prefix.isEmpty() ? "q" : prefix) + "-" + UUID.randomUUID();
    }

    private QueryException translate(ClickHouseException e, String queryId) {
        return switch (e.code()) {
            case ClickHouseException.TOO_MANY_ROWS -> new QueryException(ProblemTypes.LIMIT_EXCEEDED,
                    "훑을 수 있는 행 수를 넘었다. 시간 범위나 조건을 좁혀야 한다");
            case ClickHouseException.MEMORY_LIMIT_EXCEEDED -> new QueryException(ProblemTypes.LIMIT_EXCEEDED,
                    "쓸 수 있는 메모리 상한을 넘었다");
            case ClickHouseException.TIMEOUT_EXCEEDED, ClickHouseException.QUERY_WAS_CANCELLED -> {
                // 서버가 이미 끊었어도 클라이언트 쪽 상한이 먼저 왔을 수 있다. 서버 쪽 실행을 확실히 멈춘다(§3.6).
                connection.kill(queryId);
                yield new QueryTimeoutException("실행 시간 상한을 넘었다");
            }
            case ClickHouseException.UNKNOWN -> new QueryException(ProblemTypes.ENGINE_UNAVAILABLE,
                    "ClickHouse에 연결할 수 없다", e);
            // 질의가 ClickHouse의 크기 상한(HTTP 폼 칸 수, max_query_size, 나무 깊이·크기)을 넘었다 — 요청을 줄여야 하는 4xx다.
            // 500으로 두면 화면은 서버 고장으로 읽는다(H20: IN 값 수백 개가 500이었다).
            case ClickHouseException.TOO_DEEP_AST, ClickHouseException.TOO_BIG_AST, ClickHouseException.REQUEST_TOO_LARGE ->
                    new QueryException(ProblemTypes.QUERY_TOO_COMPLEX, TOO_BIG_MESSAGE, e);
            case ClickHouseException.SYNTAX_ERROR, ClickHouseException.POCO_EXCEPTION -> overLimit(e)
                    ? new QueryException(ProblemTypes.QUERY_TOO_COMPLEX, TOO_BIG_MESSAGE, e)
                    : new QueryException(ProblemTypes.INTERNAL_ERROR, "ClickHouse가 질의를 실행하지 못했다", e);
            default -> new QueryException(ProblemTypes.INTERNAL_ERROR, "ClickHouse가 질의를 실행하지 못했다", e);
        };
    }

    private static final String TOO_BIG_MESSAGE = "질의가 저장소의 크기 상한을 넘었다 — 조건(목록 값 수 등)을 줄인다";

    /** SYNTAX_ERROR·Poco 예외 가운데 크기 상한 때문인 것. 메시지 문구로만 가를 수 있다(코드가 다른 원인과 같다). */
    private static boolean overLimit(ClickHouseException e) {
        String message = String.valueOf(e.getMessage());
        return message.contains("Max query size exceeded") || message.contains("Too many form fields")
                || message.contains("Field value too long") || message.contains("Field name too long");
    }

    private static void checkTimeRange(TimeRange range) throws QueryException {
        if (range == null) {
            throw new QueryException(ProblemTypes.TIME_RANGE_REQUIRED, "시간 범위가 없다");
        }
        if (!range.from().isBefore(range.to())) {
            throw new QueryException(ProblemTypes.INVALID_TIME_RANGE, "시간 범위의 시작이 끝보다 앞이어야 한다");
        }
    }

    private static QueryException unsupported(String message) {
        return new QueryException(ProblemTypes.UNSUPPORTED_CAPABILITY, message);
    }

    /** ClickHouse {@code DateTime64}가 담는 가장 이른·늦은 시각. 저장된 행은 이 밖에 없다. */
    static final Instant MIN_TIME = Instant.parse("1900-01-01T00:00:00Z");
    static final Instant MAX_TIME = Instant.parse("2299-12-31T23:59:59.999999Z");

    /**
     * 시각 → Unix 마이크로초. IR·DSL의 시각에는 연도 상한이 없어(예: {@code +300000-01-01}) 그대로 곱하면 long이 넘쳐 음수가 되고 빈 결과나
     * 오류가 난다. {@code DateTime64} 범위 끝으로 당긴다 — 저장된 행은 그 밖에 없으므로 비교 결과가 같다.
     */
    static long micros(Instant instant) {
        Instant clamped = instant.isBefore(MIN_TIME) ? MIN_TIME : instant.isAfter(MAX_TIME) ? MAX_TIME : instant;
        return clamped.getEpochSecond() * 1_000_000L + clamped.getNano() / 1_000L;
    }

    private static long intervalMicros(String interval) {
        return dev.clipsplatform.data.query.ir.Interval.parse(interval).micros();
    }

    private static String instantText(long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1_000L)
                .toString();
    }

    private static long millis(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000L;
    }
}
