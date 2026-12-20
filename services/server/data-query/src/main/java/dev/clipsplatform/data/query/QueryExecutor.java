package dev.clipsplatform.data.query;

// 질의를 실행하는 유일한 입구. 검증 → 테넌트 주입 → 엔진 실행 → 상한 적용의 순서를 고정한다.
// 근거: spec/interfaces/query-engine.md §1(누가 무엇을 하는가), §3(강제 사항), ADR-0002(테넌트).

import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.SearchQuery;
import java.time.Duration;

/**
 * IR을 실행한다. 검색·통계 API가 엔진에 닿는 유일한 경로다.
 *
 * <p>이 클래스가 하는 일과 순서:
 * <ol>
 *   <li>엔진을 고른다(요청의 이름 또는 기본 엔진). 없거나 죽어 있으면
 *       {@code data.query.engine-unavailable}로 거절한다</li>
 *   <li>{@link QueryValidator}로 IR의 뜻을 검사한다. 엔진은 유효한 IR만 받는다</li>
 *   <li>{@link QueryCaller}와 {@link QueryLimits}로 {@link ExecutionContext}를 만든다.
 *       <b>테넌트와 상한이 여기서만 정해진다.</b> 호출자가 끼어들 자리가 없다</li>
 *   <li>엔진을 호출한다. 검색은 행을 {@link RowSink}로 흘려보낸다(힙에 모두 올리지 않는다)</li>
 *   <li>행 수 상한에 걸리면 읽기를 멈추고 {@code truncated}로 알린다. 조용히 자르지 않는다</li>
 * </ol>
 *
 * <p>불변이고, 엔진 구현이 스레드 안전하다면 이 클래스도 스레드 안전하다.
 */
public final class QueryExecutor {

    private final QueryEngineRegistry registry;
    private final QueryValidator validator;
    private final QueryLimits limits;

    /**
     * @param registry 등록된 엔진
     * @param fields 유효한 필드 이름의 출처 (A 흐름이 소유)
     * @param limits 실행 상한. 질의가 올릴 수 없다
     */
    public QueryExecutor(QueryEngineRegistry registry, FieldRegistry fields, QueryLimits limits) {
        this.registry = registry;
        this.validator = new QueryValidator(fields, limits);
        this.limits = limits;
    }

    /** 등록부. 엔진 이름과 capability를 보는 데만 쓴다. */
    public QueryEngineRegistry registry() {
        return registry;
    }

    /** 적용 중인 상한. */
    public QueryLimits limits() {
        return limits;
    }

    /**
     * 검색을 실행한다.
     *
     * @param query 스키마를 통과한 검색 IR
     * @param caller 인증 주체에서 끌어온 테넌트·사이트·요청 ID
     * @param options 엔진 선택과 더 짧은 시간 상한
     * @param sink 행을 받는 쪽. 행 수 상한은 이 클래스가 적용하므로 sink는 세지 않아도 된다
     * @return 실행 정보. 행은 sink로 넘어갔다
     * @throws QueryException 거절했거나 실행에 실패했다
     */
    public SearchExecution search(SearchQuery query, QueryCaller caller, ExecutionOptions options, RowSink sink)
            throws QueryException {
        Selection selection = select(options);
        validator.validate(query, selection.engine().capabilities());
        long rowLimit = limits.effectiveRowLimit(query.effectiveLimit());
        ExecutionContext context = context(caller, rowLimit, options);
        LimitedRowSink limited = new LimitedRowSink(sink, rowLimit);
        SearchOutcome outcome = selection.engine().search(query, context, limited);
        if (limited.stopped() && !outcome.truncated()) {
            // 엔진이 상한에 걸린 것을 알리지 않았다. 사실을 응답에 반영한다 (§3.4: 조용히 자르지 않는다).
            outcome = new SearchOutcome(outcome.tookMillis(), outcome.scannedRows(), outcome.returnedRows(),
                    true, outcome.nextCursor(), outcome.warnings(), outcome.storeTookMillis(), outcome.covered());
        }
        return new SearchExecution(selection.name(), selection.defaultUsed(), rowLimit, outcome);
    }

    /**
     * 집계를 실행한다.
     *
     * @param query 스키마를 통과한 집계 IR
     * @param caller 테넌트·사이트·요청 ID
     * @param options 엔진 선택과 더 짧은 시간 상한
     * @return 집계 표와 실행 정보
     * @throws QueryException 거절했거나 실행에 실패했다
     */
    public AggregationExecution aggregate(AggregationQuery query, QueryCaller caller, ExecutionOptions options)
            throws QueryException {
        Selection selection = select(options);
        validator.validate(query, selection.engine().capabilities(), limits.maxRows());
        ExecutionContext context = context(caller, limits.maxRows(), options);
        AggregationOutcome outcome = selection.engine().aggregate(query, context);
        return new AggregationExecution(selection.name(), selection.defaultUsed(), outcome);
    }

    /**
     * 건수를 센다.
     *
     * @param query 검색 IR에서 정렬·페이징·투영을 뺀 것
     * @param caller 테넌트·사이트·요청 ID
     * @param options 엔진 선택과 더 짧은 시간 상한
     * @return 건수와 실행 정보
     * @throws QueryException 거절했거나 실행에 실패했다
     */
    public CountExecution count(CountQuery query, QueryCaller caller, ExecutionOptions options)
            throws QueryException {
        Selection selection = select(options);
        validator.validate(query, selection.engine().capabilities());
        // 건수는 행을 돌려주지 않으므로 행 수 상한이 뜻이 없다. 스캔·시간 상한만 적용한다.
        ExecutionContext context = context(caller, limits.maxRows(), options);
        CountOutcome outcome = selection.engine().count(query, context);
        return new CountExecution(selection.name(), selection.defaultUsed(), outcome);
    }

    /**
     * 실행 맥락을 만든다. <b>이 메서드가 테넌트 주입의 유일한 지점이다.</b>
     *
     * <p>시간 상한은 설정값과 요청값 중 짧은 쪽이다. 요청이 상한을 늘릴 수는 없다.
     */
    private ExecutionContext context(QueryCaller caller, long maxRows, ExecutionOptions options) {
        Duration timeout = options.timeoutAtMost()
                .filter(requested -> requested.compareTo(limits.timeout()) < 0)
                .orElse(limits.timeout());
        return new ExecutionContext(caller.tenantId(), caller.siteIds(), maxRows,
                limits.maxScannedRows(), limits.maxBytes(), timeout, caller.requestId());
    }

    private Selection select(ExecutionOptions options) throws QueryException {
        String name = options.engine().orElseGet(registry::defaultEngineName);
        return new Selection(registry.require(name), name, options.engine().isEmpty());
    }

    private record Selection(QueryEngine engine, String name, boolean defaultUsed) {
    }

    /**
     * 행 수 상한을 적용하는 sink.
     *
     * <p>상한에 닿으면 {@code false}를 돌려주고, 엔진은 즉시 읽기를 멈춰야 한다
     * (spec/interfaces/query-engine.md §4.2). 상한을 넘는 행을 받아놓고 버리지 않는다.
     */
    private static final class LimitedRowSink implements RowSink {

        private final RowSink delegate;
        private final long maxRows;
        private long accepted;
        private boolean stopped;

        LimitedRowSink(RowSink delegate, long maxRows) {
            this.delegate = delegate;
            this.maxRows = maxRows;
        }

        @Override
        public boolean accept(ResultRow row) {
            if (accepted >= maxRows) {
                stopped = true;
                return false;
            }
            accepted++;
            if (!delegate.accept(row)) {
                stopped = true;
                return false;
            }
            // 상한까지는 받았다고 알린다. 상한을 넘는 행이 실제로 올 때만 멈춘다.
            // 그래야 "정확히 상한만큼 있었다"를 잘렸다고 보고하지 않는다.
            return true;
        }

        boolean stopped() {
            return stopped;
        }
    }
}
