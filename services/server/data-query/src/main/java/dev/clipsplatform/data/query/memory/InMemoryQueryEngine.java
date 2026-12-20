package dev.clipsplatform.data.query.memory;

// IR의 기준 구현. 작은 레코드 목록에 IR을 그대로 적용한다.
// 역할: spec/interfaces/query-engine.md §6 — 의미 규칙(spec/ir/README.md §3)의 기준이고,
// spec/ir/examples/의 예제를 전부 실행할 수 있어야 한다. 성능은 목표가 아니다.

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.Capabilities;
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
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.query.engine.DefaultScope;
import dev.clipsplatform.data.query.ir.AggSortKey;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.HavingCondition;
import dev.clipsplatform.data.query.ir.Literal;
import dev.clipsplatform.data.query.ir.Interval;
import dev.clipsplatform.data.query.ir.IrSchema;
import dev.clipsplatform.data.query.ir.Metric;
import dev.clipsplatform.data.query.ir.MetricOp;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.SortKey;
import dev.clipsplatform.data.query.ir.SortOrder;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.source.AttackSource;
import dev.clipsplatform.data.query.source.EntitySource;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 메모리 안의 레코드 목록에 IR을 실행하는 기준 구현.
 *
 * <p>쓰는 쪽: H의 테스트, 그리고 F(ClickHouseEngine)·G(LuceneEngine)·I(bench)가 결과를 맞춰 보는
 * 기준이다. <b>다른 구현이 여기와 다른 결과를 내면 그 구현이 틀린 것이다</b> (§6.1).
 *
 * <p>구현이 지키는 강제 사항(§3):
 * <ul>
 *   <li>3.1~3.2 — {@code ctx.tenantId()}와 {@code ctx.siteIds()}로 반드시 걸러낸다</li>
 *   <li>3.3 — 시간 범위는 질의에 이미 필수지만, 범위 바깥 레코드를 절대 내보내지 않는다</li>
 *   <li>3.4 — {@code ctx.maxRows()}를 넘겨 돌려주지 않고, 걸리면 {@code truncated}로 알린다</li>
 *   <li>3.5 — {@code ctx.maxScannedRows()}를 넘으면 거절한다. 부분 결과를 성공으로 돌려주지 않는다</li>
 *   <li>3.6 — {@code ctx.timeout()}을 넘기면 거절한다</li>
 *   <li>3.9 — 측정값을 채우고, 모르는 값은 비워 둔다(0으로 채우지 않는다)</li>
 * </ul>
 *
 * <p>정렬 때문에 일치한 행의 <b>위치 목록</b>을 모은다(행 내용을 복사하지는 않는다). 저장소 엔진처럼
 * 인덱스 순서로 흘려보낼 수 없기 때문이고, 기준 구현의 목표는 정답이지 성능이 아니다(§6.3).
 * 호출자에게는 §4.1대로 한 건씩 넘긴다.
 *
 * <p>불변이므로 스레드 안전하다.
 */
public final class InMemoryQueryEngine implements QueryEngine {

    /** 기본 엔진 이름. {@code EngineName} 문자 규칙을 지킨다 (spec/openapi/data-query.yaml). */
    public static final String DEFAULT_NAME = "memory";

    private static final Pattern ENGINE_NAME = Pattern.compile("^[a-z][a-z0-9-]{0,31}$");

    /** 시간·스캔 상한을 몇 건마다 확인할지. 건마다 시계를 읽으면 측정이 흔들린다. */
    private static final int LIMIT_CHECK_INTERVAL = 1024;

    /** v0의 모든 연산을 지원한다 (§6.4). 못 하는 것이 생기면 그것은 IR 설계 문제다. */
    private static final Capabilities CAPABILITIES = new Capabilities(
            Set.of("and", "or", "not", "eq", "ne", "lt", "lte", "gt", "gte", "in", "range",
                    "contains", "starts_with", "ends_with", "wildcard", "regex", "exists"),
            Set.of("count", "distinct_count", "top_n", "time_series", "group_by"),
            Set.of("count", "distinct_count", "sum", "min", "max", "avg", "percentile"),
            // 엔진이 최소한 지원해야 하는 간격 (spec/ir/common.schema.json의 Interval 설명).
            Set.of("1s", "10s", "30s", "1m", "5m", "10m", "15m", "30m", "1h", "6h", "12h", "1d", "7d", "30d"),
            IrSchema.GROUP_BY_FIELDS_MAX_ITEMS,
            IrSchema.SORT_MAX_ITEMS,
            true,
            true,
            true,
            false,
            true,
            true,
            Map.of(),
            // S8·S12: 공격·개체 단위 행(spec/ir/README.md §3.3·§3.4). 기준 구현은 뜻의 기준이라 반드시 한다.
            Set.of(Source.RECORDS.wireName(), Source.ATTACKS.wireName(), Source.ENTITIES.wireName()));

    /**
     * 원천 {@code entities}의 설정(spec/ir/README.md §3.4 "무엇을 모으나"). 저장소 엔진과 대조하려면 그 저장소 설정과 같아야 한다.
     *
     * @param kinds 모으는 종류(storage.properties {@code entity.kinds})
     * @param retentionDays 보관 지평(일, {@code entity.retention_days})
     * @param clock 지평의 "오늘"(UTC). 시험이 고정할 수 있게 주입한다
     */
    public record EntityOptions(List<EntitySource.Kind> kinds, int retentionDays, Clock clock) {
        /** 기본 종류·90일·시스템 시계. */
        public static final EntityOptions DEFAULT = new EntityOptions(EntitySource.DEFAULT_KINDS,
                EntitySource.DEFAULT_RETENTION_DAYS, Clock.systemUTC());

        public EntityOptions {
            kinds = List.copyOf(kinds);
            java.util.Objects.requireNonNull(clock, "clock");
            if (retentionDays < 1) {
                throw new IllegalArgumentException("보관 일은 1 이상이어야 한다: " + retentionDays);
            }
        }
    }

    private final String name;
    /** 이 엔진이 훑는 행. 원천 records면 레코드, attacks면 레코드에서 만든 공격 행이다. */
    private final List<MemoryRecord> records;
    private final MemoryFilter filter;
    private final FieldRegistry fields;
    private final Source source;
    /** 원천 attacks 질의를 받는 엔진(같은 레코드에서 만든 공격 행). 이 엔진이 그 원천이면 null. */
    private final InMemoryQueryEngine attacks;
    /** 원천 entities의 날별 상태(같은 레코드에서 만든 것). 원천 records 엔진에만 있다. */
    private final MemoryEntities entities;
    private final EntityOptions entityOptions;

    /**
     * 스키마 레지스트리의 필드 규칙(collation)으로 만든다.
     *
     * @param records 질의 대상. 목록은 복사해 보관하므로 뒤에 바뀌지 않는다
     */
    public InMemoryQueryEngine(List<MemoryRecord> records) {
        this(DEFAULT_NAME, records);
    }

    /**
     * 스키마 레지스트리({@link SchemaFieldRegistry#load()})의 필드 규칙으로 만든다.
     *
     * @param name 엔진 이름. 요청의 {@code engine}과 맞춰 고르는 값이다. 같은 구현을 다른 이름으로 두 번
     *     등록해 엔진 선택과 비교 엔드포인트를 검증할 수 있다
     * @param records 질의 대상
     */
    public InMemoryQueryEngine(String name, List<MemoryRecord> records) {
        this(name, records, SchemaFieldRegistry.load());
    }

    /**
     * @param name 엔진 이름
     * @param records 질의 대상
     * @param fields 문자열 비교와 집계 차원의 collation·정규화를 찾는 곳(spec/ir/README.md §3.13~3.18). 여기에 없는 이름은 값 타입의
     *     기본 규칙을 쓴다({@code string}은 대소문자 구분 없음, {@code country}는 대문자 정규화 후 구분).
     *     스레드 안전해야 한다({@link FieldRegistry}의 계약)
     */
    public InMemoryQueryEngine(String name, List<MemoryRecord> records, FieldRegistry fields) {
        this(name, records, fields, EntityOptions.DEFAULT);
    }

    /**
     * @param name 엔진 이름
     * @param records 질의 대상
     * @param fields 위 생성자와 같다
     * @param entities 원천 {@code entities}의 종류·보관 지평·시계
     */
    public InMemoryQueryEngine(String name, List<MemoryRecord> records, FieldRegistry fields, EntityOptions entities) {
        this(name, List.copyOf(records), fields, Source.RECORDS, entities);
    }

    /**
     * @param source 이 엔진이 답하는 원천. {@code records}면 공격 행 엔진과 개체 날별 상태를 함께 만든다 — 레코드가 불변이라
     *     만들 때 한 번 계산해 둔다(질의마다 다시 셀 필요가 없다). 개체 행은 기간마다 달라 질의 때 만든다
     */
    private InMemoryQueryEngine(String name, List<MemoryRecord> rows, FieldRegistry fields, Source source,
            EntityOptions entityOptions) {
        if (!ENGINE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("엔진 이름 규칙에 맞지 않는다: " + name);
        }
        this.name = name;
        this.records = List.copyOf(rows);
        this.filter = new MemoryFilter(fields);
        this.fields = fields;
        this.source = source;
        this.entityOptions = entityOptions;
        this.attacks = source == Source.RECORDS
                ? new InMemoryQueryEngine(name, MemoryAttacks.derive(this.records, fields), AttackSource.REGISTRY,
                        Source.ATTACKS, entityOptions)
                : null;
        this.entities = source == Source.RECORDS
                ? MemoryEntities.of(this.records, fields, entityOptions.kinds())
                : null;
    }

    /**
     * 질의의 원천에 답하는 엔진. 원천 attacks면 공격 행 엔진, entities면 이 기간의 개체 행으로 만든 엔진이다(개체 행은 기간에
     * 따라 값이 달라 질의마다 만든다 — 기준 구현은 성능이 목표가 아니다).
     */
    private InMemoryQueryEngine forSource(Source requested, TimeRange range) {
        if (entities != null && requested == Source.ENTITIES) {
            LocalDate today = LocalDate.ofInstant(entityOptions.clock().instant(), ZoneOffset.UTC);
            return new InMemoryQueryEngine(name, entities.rows(range,
                    EntitySource.horizonDay(today, entityOptions.retentionDays())), EntitySource.REGISTRY,
                    Source.ENTITIES, entityOptions);
        }
        return requested == Source.ATTACKS && attacks != null ? attacks : this;
    }

    /** 응답 {@code meta.covered}: 원천 entities만 날 단위로 넓혀 읽는다(spec/ir/README.md §3.4). */
    private Optional<TimeRange> covered(Source requested, TimeRange range) {
        if (requested != Source.ENTITIES) {
            return Optional.empty();
        }
        return EntitySource.covered(range, LocalDate.ofInstant(entityOptions.clock().instant(), ZoneOffset.UTC),
                entityOptions.retentionDays());
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public Capabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public boolean available() {
        // 메모리 목록은 항상 읽을 수 있다.
        return true;
    }

    @Override
    public SearchOutcome search(SearchQuery query, ExecutionContext ctx, RowSink sink) throws QueryException {
        InMemoryQueryEngine target = forSource(query.source(), query.timeRange());
        if (target != this) {
            return target.search(query, ctx, sink).withCovered(covered(query.source(), query.timeRange()));
        }
        Watch watch = new Watch(ctx);
        String fingerprint = MemoryCursor.fingerprint(query);
        Optional<MemoryCursor> cursor = query.cursor().isPresent()
                ? Optional.of(MemoryCursor.decode(query.cursor().get(), fingerprint))
                : Optional.empty();

        List<Integer> matched = new ArrayList<>();
        for (int ordinal = 0; ordinal < records.size(); ordinal++) {
            watch.scanned(ordinal);
            if (visible(records.get(ordinal), ctx, query.timeRange(), query.filter())) {
                matched.add(ordinal);
            }
        }

        Comparator<Integer> order = comparator(query.effectiveSort());
        matched.sort(order);

        int start = 0;
        if (cursor.isPresent()) {
            // 정렬 키 + tiebreaker로 "그 레코드보다 뒤"를 찾는다. offset을 세어 건너뛰는 것이 아니다 (§4.6).
            Integer last = cursor.get().lastOrdinal();
            while (start < matched.size() && order.compare(matched.get(start), last) <= 0) {
                start++;
            }
        }

        long requested = query.effectiveLimit();
        long limit = Math.min(requested, ctx.maxRows());
        // 행의 fields에 늘 넣는 칸: 레코드는 질의의 시간 축, 공격 행은 시작·마지막 시각(data-query.yaml LogRow).
        MemoryResultRow row = new MemoryResultRow(query.fields(), switch (source) {
            case ATTACKS -> Set.of(AttackSource.STARTED_AT, AttackSource.LAST_SEEN);
            case ENTITIES -> Set.of(EntitySource.FIRST_SEEN, EntitySource.LAST_SEEN);
            case RECORDS -> Set.of(query.timeRange().field().wireName());
        });
        long returned = 0;
        boolean stopped = false;
        int emittedOrdinal = -1;
        for (int i = start; i < matched.size() && returned < limit; i++) {
            int ordinal = matched.get(i);
            MemoryRecord record = records.get(ordinal);
            row.bind(record, rowTime(record, query.timeRange()));
            returned++;
            emittedOrdinal = ordinal;
            if (!sink.accept(row)) {
                stopped = true;
                break;
            }
        }

        boolean more = !stopped && start + returned < matched.size();
        Optional<String> nextCursor = more && emittedOrdinal >= 0
                ? Optional.of(new MemoryCursor(fingerprint, emittedOrdinal).encode())
                : Optional.empty();
        // 질의가 요청한 limit보다 실행 계층의 상한이 낮아서 잘렸으면 truncated다 (§3.4, spec/ir/README.md §3.11).
        // 질의 자신의 limit에 맞게 한 페이지를 돌려준 것은 잘린 것이 아니다. 그때는 커서로 이어 읽는다.
        boolean truncated = stopped || (more && limit < requested);
        return new SearchOutcome(watch.tookMillis(), OptionalLong.of(watch.scanned()), returned,
                truncated, nextCursor, warnings(query.filter()));
    }

    @Override
    public CountOutcome count(CountQuery query, ExecutionContext ctx) throws QueryException {
        InMemoryQueryEngine target = forSource(query.source(), query.timeRange());
        if (target != this) {
            return target.count(query, ctx);
        }
        Watch watch = new Watch(ctx);
        long count = 0;
        for (int ordinal = 0; ordinal < records.size(); ordinal++) {
            watch.scanned(ordinal);
            if (visible(records.get(ordinal), ctx, query.timeRange(), query.filter())) {
                count++;
            }
        }
        // 세는 것이므로 근사가 아니다.
        return new CountOutcome(watch.tookMillis(), OptionalLong.of(watch.scanned()), count, false);
    }

    @Override
    public AggregationOutcome aggregate(AggregationQuery query, ExecutionContext ctx)
            throws QueryException {
        InMemoryQueryEngine target = forSource(query.source(), query.timeRange());
        if (target != this) {
            return target.aggregate(query, ctx).withCovered(covered(query.source(), query.timeRange()));
        }
        Watch watch = new Watch(ctx);
        Aggregation aggregation = query.aggregation();
        if (source == Source.ENTITIES && aggregation instanceof Aggregation.TimeSeries) {
            // spec/ir 4.13. 검증기가 먼저 거절하지만, 검증을 건너뛴 호출에도 뜻 없는 표를 내지 않는다.
            throw new QueryException(ProblemTypes.UNSUPPORTED_CAPABILITY,
                    "원천 " + source.wireName() + "는 time_series를 지원하지 않는다");
        }
        // §3.3 "시계열"(S13): 공격 시계열의 행은 기간과 겹친 공격이 아니라 기간 안에 시작한 공격이다.
        boolean attackStarts = source == Source.ATTACKS && aggregation instanceof Aggregation.TimeSeries;
        List<MemoryRecord> matched = new ArrayList<>();
        for (int ordinal = 0; ordinal < records.size(); ordinal++) {
            watch.scanned(ordinal);
            MemoryRecord record = records.get(ordinal);
            if (visible(record, ctx, query.timeRange(), query.filter())
                    && (!attackStarts || startedWithin(record, query.timeRange()))) {
                matched.add(record);
            }
        }
        Table table = switch (aggregation) {
            case Aggregation.Count ignored -> countTable(matched);
            case Aggregation.DistinctCount distinctCount -> distinctTable(matched, distinctCount);
            case Aggregation.TopN topN -> topNTable(matched, topN);
            case Aggregation.TimeSeries timeSeries -> timeSeriesTable(matched, timeSeries, query.timeRange());
            case Aggregation.GroupBy groupBy -> groupByTable(matched, groupBy);
        };
        if (table.rows().size() > ctx.maxRows()) {
            // 부분 결과를 성공으로 돌려주지 않는다 (§4.8).
            throw new QueryException(ProblemTypes.LIMIT_EXCEEDED,
                    "집계 결과 행 수가 상한을 넘는다: " + table.rows().size() + " > " + ctx.maxRows());
        }
        return new AggregationOutcome(watch.tookMillis(), OptionalLong.of(watch.scanned()),
                table.columns(), table.rows(),
                // 롤업 개념이 없는 엔진이므로 비워 둔다. false가 아니다 (§3.9). 공격 행도 롤업을 쓰지 않는다(§3.3).
                Optional.empty(), Optional.empty(), false, warnings(query.filter()));
    }

    /** 공격 시작 시각이 [from, to) 안인가(§3.3 시계열 — 겹침 조건보다 좁다). */
    private static boolean startedWithin(MemoryRecord attack, TimeRange range) {
        long started = attack.value(AttackSource.STARTED_AT).orElseThrow().longValue();
        return started >= MemoryValue.toMicros(range.from()) && started < MemoryValue.toMicros(range.to());
    }

    /** 테넌트·사이트·시간 범위·필터를 모두 통과하는가. 순서가 중요하다: 테넌트가 가장 먼저다. */
    private boolean visible(MemoryRecord record, ExecutionContext ctx, TimeRange timeRange,
            Optional<FilterNode> filter) {
        if (record.tenantId() != ctx.tenantId()) {
            return false;
        }
        if (!ctx.siteIds().isEmpty() && !ctx.siteIds().contains(record.siteId())) {
            return false;
        }
        if (source == Source.ATTACKS) {
            // §3.3: 기간과 겹치는 공격 = attack_started_at < to AND attack_last_seen >= from. 행 값은 자르지 않는다.
            // A11 기본 범위(metrics 제외)는 records에만 해당한다.
            long started = record.value(AttackSource.STARTED_AT).orElseThrow().longValue();
            long lastSeen = record.value(AttackSource.LAST_SEEN).orElseThrow().longValue();
            if (started >= MemoryValue.toMicros(timeRange.to()) || lastSeen < MemoryValue.toMicros(timeRange.from())) {
                return false;
            }
            return filter.isEmpty() || this.filter.matches(filter.get(), record);
        }
        if (source == Source.ENTITIES) {
            // §3.4: 기간(날 단위로 넓힌 것)은 행을 만들 때 이미 걸었다(MemoryEntities.rows).
            return filter.isEmpty() || this.filter.matches(filter.get(), record);
        }
        OptionalLong time = record.timeMicros(timeRange.field());
        if (time.isEmpty()) {
            // 그 시간 축의 값이 없는 레코드는 그 축의 범위에 들어가지 않는다 (§3.1).
            return false;
        }
        long micros = time.getAsLong();
        if (micros < MemoryValue.toMicros(timeRange.from()) || micros >= MemoryValue.toMicros(timeRange.to())) {
            return false;
        }
        // 카테고리를 고르지 않은 질의는 metrics(카운터 레코드)를 보지 않는다(DefaultScope, expand.md §6).
        return this.filter.matches(DefaultScope.apply(filter).orElseThrow(), record);
    }

    /** 결과 행의 시각({@code ResultRow.timeMicros}). 공격 행은 시작 시각, 개체 행은 처음 본 시각이다. */
    private long rowTime(MemoryRecord record, TimeRange timeRange) {
        return switch (source) {
            case ATTACKS -> record.value(AttackSource.STARTED_AT).orElseThrow().longValue();
            case ENTITIES -> record.value(EntitySource.FIRST_SEEN).orElseThrow().longValue();
            case RECORDS -> record.timeMicros(timeRange.field()).orElseThrow();
        };
    }

    /**
     * 정렬 비교자. 마지막에 서수를 붙여 순서를 유일하게 만든다 (§4.6: 마지막 정렬 키가 유일하지 않으면
     * 엔진이 내부 tiebreaker를 붙인다).
     *
     * <p>값이 없는 필드는 <b>작은 쪽</b>으로 둔다. 그래서 {@code asc}에서는 앞, {@code desc}에서는
     * 뒤에 온다.
     */
    private Comparator<Integer> comparator(List<SortKey> sortKeys) {
        Comparator<Integer> comparator = null;
        for (SortKey key : sortKeys) {
            Comparator<Integer> byKey = (left, right) -> {
                Optional<MemoryValue> leftValue = records.get(left).value(key.field());
                Optional<MemoryValue> rightValue = records.get(right).value(key.field());
                if (leftValue.isEmpty() || rightValue.isEmpty()) {
                    return Boolean.compare(leftValue.isPresent(), rightValue.isPresent());
                }
                return MemoryValue.compare(leftValue.get(), rightValue.get());
            };
            if (key.order() == SortOrder.DESC) {
                byKey = byKey.reversed();
            }
            comparator = comparator == null ? byKey : comparator.thenComparing(byKey);
        }
        Comparator<Integer> tiebreaker = Comparator.naturalOrder();
        return comparator == null ? tiebreaker : comparator.thenComparing(tiebreaker);
    }

    /** 부분 일치를 전체 스캔으로 풀었음을 알린다 (§5.2: 느린 것은 미지원이 아니다. 다만 알린다). */
    private static List<String> warnings(Optional<FilterNode> filter) {
        return filter.isPresent() && containsMatch(filter.get())
                ? List.of("부분 일치를 전체 스캔으로 풀었다")
                : List.of();
    }

    private static boolean containsMatch(FilterNode node) {
        return switch (node) {
            case FilterNode.Match ignored -> true;
            case FilterNode.Pattern ignored -> true;
            case FilterNode.And and -> and.nodes().stream().anyMatch(InMemoryQueryEngine::containsMatch);
            case FilterNode.Or or -> or.nodes().stream().anyMatch(InMemoryQueryEngine::containsMatch);
            case FilterNode.Not not -> containsMatch(not.node());
            case FilterNode.Compare ignored -> false;
            case FilterNode.In ignored -> false;
            case FilterNode.Range ignored -> false;
            case FilterNode.Exists ignored -> false;
        };
    }

    private static Table countTable(List<MemoryRecord> matched) {
        return new Table(
                List.of(new ResultColumn("count", ColumnRole.METRIC, FieldValueType.INT64, false)),
                List.of(List.of((Object) (long) matched.size())));
    }

    /** 서로 다른 비교 키의 수 (§3.18). {@code ci} 필드의 {@code Allow}·{@code allow}는 하나다. */
    private Table distinctTable(List<MemoryRecord> matched, Aggregation.DistinctCount aggregation) {
        Set<Object> distinct = new LinkedHashSet<>();
        for (MemoryRecord record : matched) {
            record.value(aggregation.field()).ifPresent(value -> distinct.add(groupKey(aggregation.field(), value)));
        }
        // 기준 구현은 정확한 값을 센다. approximate가 허용되더라도 정확한 값이 더 강한 보장이다.
        return new Table(
                List.of(new ResultColumn("distinct_" + aggregation.field(), ColumnRole.METRIC,
                        FieldValueType.INT64, false)),
                List.of(List.of((Object) (long) distinct.size())));
    }

    private Table topNTable(List<MemoryRecord> matched, Aggregation.TopN aggregation) {
        Metric metric = aggregation.effectiveMetric();
        List<String> dimensions = List.of(aggregation.field());
        Map<List<Object>, Group> groups = new LinkedHashMap<>();
        for (MemoryRecord record : matched) {
            group(groups, List.of(), record, dimensions).accumulator.add(record, metric);
        }
        // 묶기가 끝난 뒤에 정렬·limit을 적용한다 (§3.16).
        List<List<Object>> rows = new ArrayList<>(groups.size());
        for (Group group : groups.values()) {
            List<Object> row = new ArrayList<>(2);
            row.add(group.representative[0]);
            row.add(group.accumulator.value(metric));
            rows.add(row(row));
        }
        sortRows(rows, List.of(new AggSortKey(metric.columnName(), aggregation.effectiveOrder())),
                dimensions, List.of(metric));
        if (rows.size() > aggregation.limit()) {
            rows = new ArrayList<>(rows.subList(0, aggregation.limit()));
        }
        List<ResultColumn> columns = List.of(
                dimensionColumn(aggregation.field(), matched),
                metricColumn(metric, matched));
        return new Table(columns, rows);
    }

    private Table timeSeriesTable(List<MemoryRecord> matched, Aggregation.TimeSeries aggregation,
            TimeRange timeRange) {
        Interval interval = aggregation.interval();
        List<Metric> metrics = aggregation.metrics();
        Map<List<Object>, Group> buckets = new LinkedHashMap<>();
        Map<List<Object>, Group> seriesTotals = new LinkedHashMap<>();
        for (MemoryRecord record : matched) {
            // 공격 행의 버킷은 시작 시각이다(§3.3 시계열). 레코드는 질의의 시간 축.
            long micros = rowTime(record, timeRange);
            // 버킷 경계는 UTC 기준으로 interval에 맞춰 내림한다 (§3.8).
            long bucket = Math.floorDiv(micros, interval.micros()) * interval.micros();
            group(buckets, List.of(bucket), record, aggregation.groupBy()).accumulator.addAll(record, metrics);
            group(seriesTotals, List.of(), record, aggregation.groupBy()).accumulator.add(record, metrics.get(0));
        }
        Optional<Set<List<Object>>> keptSeries = keepTopSeries(aggregation, metrics, seriesTotals);
        List<List<Object>> rows = new ArrayList<>();
        for (Map.Entry<List<Object>, Group> bucket : buckets.entrySet()) {
            List<Object> key = bucket.getKey();
            if (keptSeries.isPresent() && !keptSeries.get().contains(key.subList(1, key.size()))) {
                continue;
            }
            // 차원 칸의 대표값은 버킷이 아니라 계열 단위다(spec/ir §3.1): 모든 버킷에서 그 계열의 최소 철자.
            // 버킷마다 정하면 한 계열이 버킷에 따라 allow·Allow로 바뀌어 차트가 계열을 쪼갠다.
            Object[] series = seriesTotals.get(key.subList(1, key.size())).representative;
            List<Object> row = new ArrayList<>(1 + series.length + metrics.size());
            row.add(bucketStart((Long) key.get(0)));
            row.addAll(Arrays.asList(series));
            for (Metric metric : metrics) {
                row.add(bucket.getValue().accumulator.value(metric));
            }
            rows.add(row(row));
        }
        // 버킷 순서대로, 같은 버킷 안에서는 차원 순서대로. 비어 있는 버킷은 넣지 않는다 (§3.8).
        rows.sort(bucketComparator(aggregation.groupBy().size()));
        List<ResultColumn> columns = new ArrayList<>();
        columns.add(new ResultColumn(IrSchema.BUCKET_COLUMN, ColumnRole.BUCKET, FieldValueType.TIMESTAMP, false));
        for (String dimension : aggregation.groupBy()) {
            columns.add(dimensionColumn(dimension, matched));
        }
        for (Metric metric : metrics) {
            columns.add(metricColumn(metric, matched));
        }
        return new Table(columns, rows);
    }

    private Table groupByTable(List<MemoryRecord> matched, Aggregation.GroupBy aggregation) {
        List<Metric> metrics = aggregation.metrics();
        Map<List<Object>, Group> groups = new LinkedHashMap<>();
        for (MemoryRecord record : matched) {
            group(groups, List.of(), record, aggregation.fields()).accumulator.addAll(record, metrics);
        }
        List<List<Object>> rows = new ArrayList<>(groups.size());
        for (Group group : groups.values()) {
            List<Object> row = new ArrayList<>(Arrays.asList(group.representative));
            for (Metric metric : metrics) {
                row.add(group.accumulator.value(metric));
            }
            List<Object> values = row(row);
            // §3.36: 지표 계산 뒤·정렬과 limit 앞에서 거른다 — limit은 조건에 맞는 그룹 가운데 상위다.
            if (havingMatches(values, aggregation)) {
                rows.add(values);
            }
        }
        sortRows(rows, aggregation.effectiveSort(), aggregation.fields(), metrics);
        if (rows.size() > aggregation.limit()) {
            rows = new ArrayList<>(rows.subList(0, aggregation.limit()));
        }
        List<ResultColumn> columns = new ArrayList<>();
        for (String dimension : aggregation.fields()) {
            columns.add(dimensionColumn(dimension, matched));
        }
        for (Metric metric : metrics) {
            columns.add(metricColumn(metric, matched));
        }
        return new Table(columns, rows);
    }

    /**
     * 레코드가 속한 그룹을 찾거나 만들고, 대표값을 갱신한다.
     *
     * <p>그룹 키는 {@code prefix} + 차원마다의 {@link #groupKey 묶음 키}이고, 대표값은 같은 자리의 정규화된 원래 값 중
     * 코드 포인트 순서로 가장 작은 것이다 (§3.16~3.17). 대표값을 "처음 만난 값"으로 두지 않는 이유: 훑는 순서가
     * 엔진·실행마다 달라 비교 엔드포인트가 거짓 불일치를 낸다.
     *
     * @param prefix 차원 앞에 붙는 키(시계열의 버킷). 그대로 대표값 앞자리가 된다
     */
    private Group group(Map<List<Object>, Group> groups, List<Object> prefix, MemoryRecord record,
            List<String> dimensions) {
        List<Object> key = new ArrayList<>(prefix.size() + dimensions.size());
        Object[] candidate = new Object[prefix.size() + dimensions.size()];
        for (int i = 0; i < prefix.size(); i++) {
            key.add(prefix.get(i));
            candidate[i] = prefix.get(i);
        }
        for (int i = 0; i < dimensions.size(); i++) {
            String dimension = dimensions.get(i);
            // 값이 없는 차원은 null 칸으로 남는다. 응답 스키마가 null을 허용한다.
            Optional<MemoryValue> value = record.value(dimension);
            key.add(value.map(v -> groupKey(dimension, v)).orElse(null));
            candidate[prefix.size() + i] = value.map(v -> representative(dimension, v)).orElse(null);
        }
        Group group = groups.computeIfAbsent(Collections.unmodifiableList(key), ignored -> new Group(candidate));
        group.offer(candidate);
        return group;
    }

    /**
     * 집계 차원·고유값에서 값을 묶는 키. 문자열 계열은 비교 키(§3.13), 그 밖은 값 그대로다.
     *
     * <p>문자열 키를 {@link TextKey}로 감싸는 이유: IP처럼 텍스트로 담기는 다른 타입의 값과 섞여도 같은 키가 되지 않게.
     */
    private Object groupKey(String field, MemoryValue value) {
        return switch (value.type()) {
            case STRING, COUNTRY -> new TextKey(StringEquality.of(fields, field).key(value.type(), value.stringValue()));
            default -> value.scalar();
        };
    }

    /** 대표값 후보. 문자열 계열은 정규화만 적용한 원래 철자다 (§3.17). */
    private Object representative(String field, MemoryValue value) {
        return switch (value.type()) {
            case STRING, COUNTRY -> StringEquality.of(fields, field).normalized(value.type(), value.stringValue());
            default -> value.scalar();
        };
    }

    /** {@code limit}이 있으면 첫 지표 기준 상위 계열만 남긴다 (aggregation.schema.json TimeSeries.limit). */
    private static Optional<Set<List<Object>>> keepTopSeries(Aggregation.TimeSeries aggregation,
            List<Metric> metrics, Map<List<Object>, Group> seriesTotals) {
        if (aggregation.groupBy().isEmpty() || aggregation.limit().isEmpty()) {
            return Optional.empty();
        }
        int limit = aggregation.limit().get();
        List<Map.Entry<List<Object>, Group>> series = new ArrayList<>(seriesTotals.entrySet());
        Metric first = metrics.get(0);
        series.sort((left, right) -> compareScalars(right.getValue().accumulator.value(first),
                left.getValue().accumulator.value(first)));
        Set<List<Object>> kept = new LinkedHashSet<>();
        for (int i = 0; i < series.size() && i < limit; i++) {
            kept.add(series.get(i).getKey());
        }
        return Optional.of(kept);
    }

    private static Comparator<List<Object>> bucketComparator(int dimensionCount) {
        return (left, right) -> {
            int result = compareScalars(left.get(0), right.get(0));
            for (int i = 1; i <= dimensionCount && result == 0; i++) {
                result = compareScalars(left.get(i), right.get(i));
            }
            return result;
        };
    }

    /** 집계 정렬. 키는 차원 이름이거나 지표 컬럼 이름이다 (§4.9는 검증기가 이미 확인했다). */
    private static void sortRows(List<List<Object>> rows, List<AggSortKey> sort, List<String> dimensions,
            List<Metric> metrics) {
        List<String> columnNames = new ArrayList<>(dimensions);
        for (Metric metric : metrics) {
            columnNames.add(metric.columnName());
        }
        rows.sort((left, right) -> {
            for (AggSortKey key : sort) {
                int index = columnNames.indexOf(key.key());
                Object leftValue = left.get(index);
                Object rightValue = right.get(index);
                boolean metric = index >= dimensions.size();
                if (metric && (leftValue == null || rightValue == null)) {
                    // spec/ir/README.md 3.26: 지표가 null(min·max·avg의 빈 입력)인 행은 asc·desc 모두 맨 뒤다.
                    // 그래야 top_n의 limit이 값 있는 그룹을 먼저 채운다.
                    int result = Boolean.compare(leftValue == null, rightValue == null);
                    if (result != 0) {
                        return result;
                    }
                    continue;
                }
                int result = compareScalars(leftValue, rightValue);
                if (key.order() == SortOrder.DESC) {
                    result = -result;
                }
                if (result != 0) {
                    return result;
                }
            }
            // 순서를 결정적으로 만든다. 같은 값이면 차원 순이다.
            for (int i = 0; i < dimensions.size(); i++) {
                int result = compareScalars(left.get(i), right.get(i));
                if (result != 0) {
                    return result;
                }
            }
            return 0;
        });
    }

    /**
     * 집계 표의 값 비교. {@code null}(값 없는 차원)은 가장 작다. 문자열은 대표값의 코드 포인트 순서다 (§3.17) —
     * 저장소 엔진의 바이트 순서와 같게 {@link String#compareTo}(UTF-16 순서)를 쓰지 않는다.
     */
    private static int compareScalars(Object left, Object right) {
        if (left == null || right == null) {
            return Boolean.compare(left != null, right != null);
        }
        if (left instanceof Number leftNumber && right instanceof Number rightNumber) {
            return Double.compare(leftNumber.doubleValue(), rightNumber.doubleValue());
        }
        if (left instanceof Boolean leftFlag && right instanceof Boolean rightFlag) {
            return Boolean.compare(leftFlag, rightFlag);
        }
        return StringEquality.codePointCompare(left.toString(), right.toString());
    }

    /**
     * 집계 결과 행 하나를 불변으로 감싼다.
     *
     * <p>{@code List.of}·{@code List.copyOf}를 쓰지 않는 이유: 값이 없는 차원은 null 칸으로 남고
     * (위 {@code group}) 그 둘은 null 요소를 거절한다. 응답 스키마는 null을 허용한다
     * (spec/openapi/data-query.yaml {@code StatsResult.rows}).
     */
    private static List<Object> row(List<Object> values) {
        return Collections.unmodifiableList(new ArrayList<>(values));
    }

    private static String bucketStart(long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
                Math.floorMod(micros, 1_000_000L) * 1_000L).toString();
    }

    /**
     * 집계 뒤 조건(§3.6)을 모두 만족하는가. 칸 값이 {@code null}이면 모든 op이 거짓이다(3.38 — {@code ne}도). 수 지표는 수로,
     * 시각 지표(행 값은 RFC 3339 글자)는 시각으로 비교한다. 리터럴 타입은 검사기가 4.16으로 이미 맞췄다.
     */
    private static boolean havingMatches(List<Object> row, Aggregation.GroupBy aggregation) {
        for (HavingCondition condition : aggregation.having()) {
            int index = aggregation.fields().size();
            for (Metric metric : aggregation.metrics()) {
                if (metric.columnName().equals(condition.key())) {
                    break;
                }
                index++;
            }
            Object value = row.get(index);
            if (value == null) {
                return false;
            }
            Literal literal = condition.value();
            int compared = switch (literal.type()) {
                case TIMESTAMP -> Instant.parse(value.toString()).compareTo(literal.timestampValue());
                case INT64 -> value instanceof Long whole ? Long.compare(whole, literal.longValue())
                        : Double.compare(((Number) value).doubleValue(), literal.longValue());
                case DOUBLE -> Double.compare(((Number) value).doubleValue(), literal.doubleValue());
                default -> throw new IllegalStateException("having 리터럴 타입은 검사기가 거절했다: " + literal.type());
            };
            boolean holds = switch (condition.op()) {
                case EQ -> compared == 0;
                case NE -> compared != 0;
                case LT -> compared < 0;
                case LTE -> compared <= 0;
                case GT -> compared > 0;
                case GTE -> compared >= 0;
            };
            if (!holds) {
                return false;
            }
        }
        return true;
    }

    /** 차원 컬럼의 타입. 레코드에서 실제로 본 타입을 쓰고, 한 건도 없으면 문자열로 둔다. */
    private static ResultColumn dimensionColumn(String field, List<MemoryRecord> matched) {
        FieldValueType type = observedType(field, matched).orElse(FieldValueType.STRING);
        return new ResultColumn(field, ColumnRole.DIMENSION, type, false);
    }

    private ResultColumn metricColumn(Metric metric, List<MemoryRecord> matched) {
        FieldValueType type = switch (metric.op()) {
            case SUM -> observedType(metric.field().orElseThrow(), matched)
                    .filter(observed -> observed == FieldValueType.DOUBLE)
                    .orElse(FieldValueType.INT64);
            // spec/ir/README.md 3.23: min·max는 필드의 선언 타입 그대로, avg는 언제나 double.
            case MIN, MAX -> declaredType(metric.field().orElseThrow(), matched);
            // 3.35: percentile은 언제나 double.
            case AVG, PERCENTILE -> FieldValueType.DOUBLE;
            // 기준 구현은 distinct_count도 정확히 센다.
            case COUNT, DISTINCT_COUNT -> FieldValueType.INT64;
        };
        return new ResultColumn(metric.columnName(), ColumnRole.METRIC, type, false);
    }

    /**
     * 선언 타입. 레지스트리(별칭을 푼 정의)의 대표 타입을 먼저 쓴다 — 값이 하나도 없는 결과에서도 칸 타입이 흔들리지
     * 않게(3.23). 레지스트리에 없는 이름(테스트의 임의 필드)은 본 값의 타입, 그것도 없으면 int64다.
     */
    private FieldValueType declaredType(String field, List<MemoryRecord> matched) {
        return fields.find(field).map(definition -> definition.type().valueType())
                .or(() -> observedType(field, matched))
                .orElse(FieldValueType.INT64);
    }

    private static Optional<FieldValueType> observedType(String field, List<MemoryRecord> matched) {
        for (MemoryRecord record : matched) {
            Optional<MemoryValue> value = record.value(field);
            if (value.isPresent()) {
                return Optional.of(value.get().type());
            }
        }
        return Optional.empty();
    }

    /** 집계 표 하나. */
    private record Table(List<ResultColumn> columns, List<List<Object>> rows) {
    }

    /** 문자열 계열의 묶음 키(비교 키). */
    private record TextKey(String key) {
    }

    /** 집계 그룹 하나: 대표값과 지표. */
    private final class Group {

        private final Object[] representative;
        private final MetricAccumulator accumulator = new MetricAccumulator();

        Group(Object[] first) {
            this.representative = first.clone();
        }

        /** 같은 그룹의 다른 철자를 보면 코드 포인트 순서로 더 작은 쪽을 대표로 둔다 (§3.17). */
        void offer(Object[] candidate) {
            for (int i = 0; i < candidate.length; i++) {
                if (candidate[i] instanceof String text && representative[i] instanceof String current
                        && StringEquality.codePointCompare(text, current) < 0) {
                    representative[i] = text;
                }
            }
        }
    }

    /**
     * 지표 누적기.
     *
     * <p>{@code distinct_count}는 묶음 키를 모아서 센다(§3.18). 근사 알고리즘을 쓰지 않는다 — 기준 구현은 정답이
     * 목표다(§6.3). 그래서 {@code exactDistinctCount} capability가 true다.
     *
     * <p>상태는 <b>지표 칸마다</b> 따로 둔다(키 = 컬럼 이름, 검증기가 유일함을 보장한다). 같은 그룹에 {@code sum}이
     * 둘이면(바이트·패킷) 합이 섞이면 안 된다.
     */
    private final class MetricAccumulator {

        private long count;
        private final Map<String, MetricState> states = new LinkedHashMap<>();

        void addAll(MemoryRecord record, List<Metric> metrics) {
            count++;
            for (Metric metric : metrics) {
                accumulate(record, metric);
            }
        }

        void add(MemoryRecord record, Metric metric) {
            count++;
            accumulate(record, metric);
        }

        private void accumulate(MemoryRecord record, Metric metric) {
            if (metric.op() == MetricOp.COUNT) {
                // count는 레코드 수다. 위에서 이미 셌다.
                return;
            }
            String field = metric.field().orElseThrow();
            Optional<MemoryValue> value = record.value(field);
            if (value.isEmpty()) {
                // 값이 없는 레코드는 sum·min·max·avg·distinct_count의 입력이 아니다(3.21).
                return;
            }
            MetricState state = states.computeIfAbsent(metric.columnName(), ignored -> new MetricState());
            switch (metric.op()) {
                case SUM -> {
                    if (value.get().numeric()) {
                        state.addToSum(value.get());
                    }
                }
                case DISTINCT_COUNT -> state.distinct().add(groupKey(field, value.get()));
                case MIN -> state.offerExtreme(value.get(), -1);
                case MAX -> state.offerExtreme(value.get(), 1);
                case AVG -> state.addToAverage(value.get());
                case PERCENTILE -> state.addToPercentile(value.get());
                case COUNT -> throw new IllegalStateException("위에서 처리했다");
            }
        }

        Object value(Metric metric) {
            MetricState state = states.get(metric.columnName());
            return switch (metric.op()) {
                case COUNT -> count;
                case SUM -> state == null ? (Object) 0L : state.sum();
                case DISTINCT_COUNT -> state == null ? 0L : (long) state.distinct().size();
                // 3.22: 입력 값이 하나도 없으면 null이다. 0이 아니다.
                case MIN, MAX -> state == null || state.extreme == null ? null : state.extreme.scalar();
                case AVG -> state == null || state.valued == 0 ? null : state.average();
                // 기준 구현은 근사도 정확으로 답한다(정확은 순위 오차 0 — 3.33 계약 안).
                case PERCENTILE -> state == null || state.percentileValues == null ? null
                        : state.percentile(metric.percentile().getAsInt());
            };
        }
    }

    /** 지표 칸 하나의 상태. 요청 하나 안에서만 사는 가변 값이다. */
    private static final class MetricState {

        private long integerSum;
        private double decimalSum;
        private boolean decimal;
        private Set<Object> distinct;
        private MemoryValue extreme;
        /** avg: 값 있는 레코드 수(3.21). 전체 레코드 수가 아니다. */
        private long valued;
        /** avg의 정수 합. int64를 넘을 수 있어 넓은 정수로 더한다(3.25). */
        private java.math.BigInteger averageIntegerSum = java.math.BigInteger.ZERO;
        private double averageDecimalSum;

        void addToSum(MemoryValue value) {
            if (value.type() == FieldValueType.DOUBLE) {
                decimal = true;
            }
            integerSum += value.type() == FieldValueType.DOUBLE ? 0L : value.longValue();
            decimalSum += value.doubleValue();
        }

        Object sum() {
            return decimal ? (Object) decimalSum : (Object) integerSum;
        }

        Set<Object> distinct() {
            if (distinct == null) {
                distinct = new LinkedHashSet<>();
            }
            return distinct;
        }

        /**
         * @param direction -1이면 더 작은 값, 1이면 더 큰 값을 남긴다
         */
        void offerExtreme(MemoryValue value, int direction) {
            if (notANumber(value)) {
                // 3.24: NaN은 없는 값이다. 엔진마다 NaN 순서 규칙이 달라 결과가 갈린다.
                return;
            }
            if (extreme == null || Integer.signum(MemoryValue.compare(value, extreme)) == direction) {
                extreme = value;
            }
        }

        void addToAverage(MemoryValue value) {
            if (!value.numeric() || notANumber(value)) {
                return;
            }
            valued++;
            if (value.type() == FieldValueType.DOUBLE) {
                averageDecimalSum += value.doubleValue();
            } else {
                averageIntegerSum = averageIntegerSum.add(java.math.BigInteger.valueOf(value.longValue()));
            }
        }

        /** percentile 입력 값. 정확 계산은 값을 모두 든다 — 기준 구현은 정답이 목표다(§6.3). */
        private List<Double> percentileValues;

        void addToPercentile(MemoryValue value) {
            if (!value.numeric() || notANumber(value)) {
                // 3.31: NaN은 없는 값이다.
                return;
            }
            if (percentileValues == null) {
                percentileValues = new ArrayList<>();
            }
            percentileValues.add(value.doubleValue());
        }

        /** 3.32 선형 보간(Hyndman–Fan 7): h = (n − 1) × p ÷ 100, x⌊h⌋ + (h − ⌊h⌋)(x⌈h⌉ − x⌊h⌋). */
        double percentile(int p) {
            return MemoryPercentile.exact(percentileValues, p);
        }

        /** 합 ÷ 값 있는 수. 평균들의 평균이 아니다(3.29). */
        double average() {
            double total = averageIntegerSum.doubleValue() + averageDecimalSum;
            return total / valued;
        }

        private static boolean notANumber(MemoryValue value) {
            return value.type() == FieldValueType.DOUBLE && Double.isNaN(value.doubleValue());
        }
    }

    /**
     * 스캔·시간 상한을 지키는 시계.
     *
     * <p>{@code maxScannedRows}가 0이면 제한이 없다는 뜻이다(spec/interfaces/query-engine.md §2).
     * 실행 계층({@link dev.clipsplatform.data.query.QueryLimits})은 0을 만들지 않지만, 인터페이스
     * 규약이 그러므로 여기서도 지킨다.
     */
    private static final class Watch {

        private final ExecutionContext ctx;
        private final long startNanos = System.nanoTime();
        private final long deadlineNanos;
        private long scanned;

        Watch(ExecutionContext ctx) {
            this.ctx = ctx;
            this.deadlineNanos = startNanos + ctx.timeout().toNanos();
        }

        void scanned(int ordinal) throws QueryException {
            scanned++;
            if (ctx.maxScannedRows() > 0 && scanned > ctx.maxScannedRows()) {
                throw new QueryException(ProblemTypes.LIMIT_EXCEEDED,
                        "훑을 수 있는 행 수를 넘었다: " + ctx.maxScannedRows()
                                + ". 시간 범위나 조건을 좁혀야 한다");
            }
            if (ordinal % LIMIT_CHECK_INTERVAL == 0 && System.nanoTime() > deadlineNanos) {
                throw new QueryTimeoutException("실행 시간 상한을 넘었다: " + ctx.timeout().toMillis() + "ms");
            }
        }

        long scanned() {
            return scanned;
        }

        long tookMillis() {
            return (System.nanoTime() - startNanos) / 1_000_000L;
        }
    }
}
