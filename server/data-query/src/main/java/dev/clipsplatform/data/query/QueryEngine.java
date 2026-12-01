package dev.clipsplatform.data.query;

import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.SearchQuery;

/**
 * IR을 실행한다. 시그니처와 규약은 spec/interfaces/query-engine.md §2가 정한다.
 *
 * <p>구현은 <b>스레드 안전해야 한다.</b> 여러 요청이 동시에 들어온다.
 *
 * <p>SQL·Lucene 문법은 구현 안에만 있다. 이 인터페이스에 새면 두 저장소를 같은 조건으로 비교할 수 없다.
 */
public interface QueryEngine {

    /**
     * 엔진 이름. {@code "clickhouse"}, {@code "lucene"}.
     *
     * <p>요청의 {@code engine} 값과 이 이름으로 구현을 고른다
     * (spec/openapi/data-query.yaml의 {@code EngineName}). {@code StoreWriterInfo.name}과 같은 값을 쓴다.
     */
    String name();

    /** 지원 여부를 미리 알려준다. 미지원 질의를 실행 전에 거절하는 근거다. */
    Capabilities capabilities();

    /** 지금 질의를 받을 수 있는가. 저장소가 죽어 있으면 false. */
    boolean available();

    /**
     * 검색을 실행한다.
     *
     * <p>결과를 힙에 모두 올리지 않는다. 행이 준비되는 대로 {@code sink}에 넘긴다.
     *
     * @param query spec/ir/query.schema.json을 통과한 IR
     * @param ctx 테넌트와 상한. 엔진이 반드시 적용한다
     * @param sink 행을 받는 쪽. false를 돌려주면 엔진이 읽기를 멈춘다
     * @return 실행 정보와 다음 커서
     * @throws QueryException 질의를 거절하거나 실행에 실패했다
     */
    SearchOutcome search(SearchQuery query, ExecutionContext ctx, RowSink sink) throws QueryException;

    /**
     * 집계를 실행한다.
     *
     * <p>집계 결과는 상한 안에 들어오므로(차원 × limit) 표 하나로 돌려준다. 상한을 넘으면
     * {@link QueryException}으로 거절한다.
     *
     * @param query spec/ir/aggregation.schema.json을 통과한 IR
     * @param ctx 테넌트와 상한
     * @return 집계 표와 실행 정보
     * @throws QueryException 질의를 거절하거나 실행에 실패했다
     */
    AggregationOutcome aggregate(AggregationQuery query, ExecutionContext ctx) throws QueryException;

    /**
     * 조건에 맞는 건수만 센다.
     *
     * <p>{@code aggregate}에 {@code kind: count}를 주는 것과 같은 결과지만, 엔진이 더 빠른 경로를
     * 쓸 수 있도록 따로 둔다.
     *
     * @param query 검색 질의에서 정렬·페이징·투영을 뺀 것
     * @param ctx 테넌트와 상한
     * @return 건수와 실행 정보
     * @throws QueryException 질의를 거절하거나 실행에 실패했다
     */
    CountOutcome count(CountQuery query, ExecutionContext ctx) throws QueryException;
}
