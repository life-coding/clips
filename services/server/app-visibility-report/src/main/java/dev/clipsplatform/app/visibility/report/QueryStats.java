package dev.clipsplatform.app.visibility.report;

// 위젯 질의를 실행 계층(QueryExecutor)으로 보낸다 — 화면의 POST /api/v1/stats/query와 같은 경로·같은 검증이다(RP-R12 같은 숫자).
// 테넌트는 실행 계층이 주입한다(ADR-0002 — IR에 테넌트 칸이 없다). 질의마다 "보고서" 등급 시간 상한을 건다(RP-N2).

import dev.clipsplatform.data.query.AggregationExecution;
import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.ir.IrReader;
import java.time.Duration;
import java.util.Set;

/** 실행 계층 질의. 스레드 안전하다(QueryExecutor가 스레드 안전하다). */
final class QueryStats implements WidgetRunner.Stats {

    private final QueryExecutor executor;
    private final QueryCaller caller;
    private final Duration timeout;

    /** @param requestId 로그 추적용(실행 ID) */
    QueryStats(QueryExecutor executor, long tenantId, String requestId, Duration timeout) {
        this.executor = executor;
        this.caller = new QueryCaller(Math.toIntExact(tenantId), Set.of(), requestId);
        this.timeout = timeout;
    }

    @Override
    public WidgetData.StatsResult run(dev.clipsplatform.data.query.json.JsonObject ir) throws QueryException {
        AggregationExecution execution = executor.aggregate(IrReader.readAggregationQuery(ir, "/ir"), caller,
                ExecutionOptions.defaults().withTimeoutAtMost(timeout));
        AggregationOutcome outcome = execution.outcome();
        return new WidgetData.StatsResult(outcome.columns().stream().map(ResultColumn::name).toList(), outcome.rows(),
                outcome.truncated(), outcome.fromRollup().filter(Boolean::booleanValue).flatMap(ignored -> outcome
                        .rollupInterval()));
    }
}
