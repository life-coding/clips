package dev.clipsplatform.app.visibility.search;

// POST /api/v1/query/compare — 저장소 비교 PoC 전용. 단계 2에서 제거한다.
// 출처: spec/openapi/data-query.yaml의 CompareRequest·CompareResponse.

import dev.clipsplatform.data.query.AggregationExecution;
import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.ResultFieldCursor;
import dev.clipsplatform.data.query.ResultRow;
import dev.clipsplatform.data.query.RowSink;
import dev.clipsplatform.data.query.SafeText;
import dev.clipsplatform.data.query.SearchExecution;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.Metric;
import dev.clipsplatform.data.query.ir.MetricOp;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonWriter;
import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;

/**
 * 같은 질의를 여러 엔진에 실행하고 결과가 같은지 본다.
 *
 * <p><b>PoC 전용이다.</b> 저장소가 하나로 결정되면 이 클래스와 엔드포인트를 함께 제거한다.
 *
 * <p>한쪽 엔진이 없거나 실패해도 <b>200을 돌려준다.</b> 비교 자체가 실패한 것이 아니고, 그 사실이
 * 비교 결과의 일부이기 때문이다(spec/openapi/data-query.yaml {@code compareEngines}).
 *
 * <p>비교를 하려면 행을 쌓아야 하므로 이 경로만 검색 응답의 스트리밍 규약에서 벗어난다. 쌓는 양은
 * {@code QueryLimits.maxRows}가 묶고, 행 내용 대신 <b>정규화한 지문만</b> 들고 있는다.
 */
final class Compare {

    /** 출처: spec/openapi/data-query.yaml {@code CompareRequest}의 {@code engines} 제약. */
    private static final int MIN_ENGINES = 1;
    private static final int MAX_ENGINES = 4;

    /** 출처: 같은 스키마의 {@code timeout_ms}. */
    private static final int MIN_TIMEOUT_MS = 1;
    private static final int MAX_TIMEOUT_MS = 600_000;
    private static final int DEFAULT_TIMEOUT_MS = 60_000;

    /** avg 칸 비교 자릿수. 유효숫자 10자리 = 상대 오차 약 5e-10(spec/ir/README.md 3.25의 1e-9 안). */
    private static final int AVERAGE_DIGITS = 10;

    private static final Set<String> MEMBERS =
            Set.of("kind", "engines", "request", "compare_mode", "timeout_ms");

    private final QueryExecutor executor;
    private final SearchRequests searchRequests;
    private final StatsRequests statsRequests;

    Compare(QueryExecutor executor, SearchRequests searchRequests, StatsRequests statsRequests) {
        this.executor = executor;
        this.searchRequests = searchRequests;
        this.statsRequests = statsRequests;
    }

    /**
     * 비교를 실행하고 응답을 쓴다.
     *
     * @param out 응답 본문이 쌓이는 곳
     * @param body 요청 본문
     * @param caller 테넌트·사이트·요청 ID
     * @throws QueryException 요청 모양이 명세와 다르다. 엔진 하나의 실패는 예외가 아니다
     */
    void write(Appendable out, JsonObject body, QueryCaller caller) throws QueryException {
        JsonRequests.allowOnly(body, "", MEMBERS);
        Kind kind = readKind(body);
        List<String> engines = readEngines(body);
        CompareMode mode = readMode(body);
        Duration timeout = Duration.ofMillis(JsonRequests.optionalInt(body, "timeout_ms", "",
                MIN_TIMEOUT_MS, MAX_TIMEOUT_MS).orElse(DEFAULT_TIMEOUT_MS));
        JsonObject inner = innerRequest(body);

        // 질의를 엔진마다 다시 읽지 않는다. 같은 IR을 보내야 비교가 뜻이 있다.
        List<EngineRun> runs = new ArrayList<>(engines.size());
        if (kind == Kind.SEARCH) {
            SearchQuery query = searchRequests.read(inner).query();
            for (String engine : engines) {
                runs.add(runSearch(query, engine, timeout, caller));
            }
        } else {
            AggregationQuery query = statsRequests.read(inner).query();
            for (String engine : engines) {
                runs.add(runStats(query, engine, timeout, caller));
            }
        }
        writeResponse(out, runs, mode, caller.requestId());
    }

    /** 검색 하나를 실행한다. 실패를 예외로 올리지 않고 결과에 담는다. */
    private EngineRun runSearch(SearchQuery query, String engine, Duration timeout, QueryCaller caller) {
        if (!executor.registry().contains(engine)) {
            return EngineRun.unavailable(engine, caller.requestId());
        }
        try {
            Fingerprints sink = new Fingerprints();
            SearchExecution execution = executor.search(query, caller, options(engine, timeout), sink);
            return EngineRun.ok(engine, execution.outcome().tookMillis(),
                    execution.outcome().scannedRows(), sink.rows().size(),
                    execution.outcome().truncated(), Optional.empty(), sink.rows());
        } catch (QueryException e) {
            // 이 엔진만 실패한 것이다. 다른 엔진의 결과는 그대로 쓸모가 있다.
            return EngineRun.failed(engine, e, caller.requestId());
        }
    }

    /** 집계 하나를 실행한다. */
    private EngineRun runStats(AggregationQuery query, String engine, Duration timeout,
            QueryCaller caller) {
        if (!executor.registry().contains(engine)) {
            return EngineRun.unavailable(engine, caller.requestId());
        }
        try {
            AggregationExecution execution =
                    executor.aggregate(query, caller, options(engine, timeout));
            return EngineRun.ok(engine, execution.outcome().tookMillis(),
                    execution.outcome().scannedRows(), execution.outcome().rows().size(),
                    execution.outcome().truncated(), execution.outcome().fromRollup(),
                    tableFingerprints(execution, averageColumns(query), approximatePercentileColumns(query)));
        } catch (QueryException e) {
            return EngineRun.failed(engine, e, caller.requestId());
        }
    }

    private static ExecutionOptions options(String engine, Duration timeout) {
        return ExecutionOptions.ofEngine(Optional.of(engine)).withTimeoutAtMost(timeout);
    }

    /**
     * {@code avg} 지표의 결과 칸 이름. spec/ir/README.md 3.25: 엔진 비교는 avg 칸을 상대 오차 1e-9 안에서 같다고 본다 —
     * 부동소수 합의 순서가 엔진마다 달라 마지막 자리가 갈린다.
     */
    private static Set<String> averageColumns(AggregationQuery query) {
        Set<String> names = new HashSet<>();
        for (Metric metric : metricsOf(query)) {
            // 정확 백분위도 선형 보간이라 부동소수 순서에 따라 마지막 자리가 갈린다 — avg와 같이 본다.
            if (metric.op() == MetricOp.AVG || (metric.op() == MetricOp.PERCENTILE && !metric.approximateAllowed())) {
                names.add(metric.columnName());
            }
        }
        return names;
    }

    /**
     * 근사 백분위(spec/ir/README.md 3.33) 칸 이름. 계약은 "순위 오차 ≤ 1%"인데, 그것을 보려면 입력 값이 있어야 한다 — 비교
     * 엔드포인트는 두 엔진의 결과 표만 가지므로 이 칸의 값은 지문에서 뺀다(다른 칸·행 수·그룹은 그대로 비교한다).
     */
    private static Set<String> approximatePercentileColumns(AggregationQuery query) {
        Set<String> names = new HashSet<>();
        for (Metric metric : metricsOf(query)) {
            if (metric.op() == MetricOp.PERCENTILE && metric.approximateAllowed()) {
                names.add(metric.columnName());
            }
        }
        return names;
    }

    private static List<Metric> metricsOf(AggregationQuery query) {
        return switch (query.aggregation()) {
            case Aggregation.TopN topN -> List.of(topN.effectiveMetric());
            case Aggregation.TimeSeries ts -> ts.metrics();
            case Aggregation.GroupBy gb -> gb.metrics();
            case Aggregation.Count ignored -> List.of();
            case Aggregation.DistinctCount ignored -> List.of();
        };
    }

    /**
     * 행 지문. avg 칸은 유효숫자 {@value #AVERAGE_DIGITS}자리로 반올림해 적는다 — 상대 오차 1e-9 안의 차이를 같은
     * 지문으로 만든다(3.25). 반올림 경계에 걸친 두 값은 다르다고 나올 수 있으나 그 확률은 무시할 만하고, 틀린 쪽은
     * "다르다"(안전한 쪽)다.
     */
    private static List<String> tableFingerprints(AggregationExecution execution, Set<String> averageColumns,
            Set<String> approximatePercentiles) {
        List<ResultColumn> columns = execution.outcome().columns();
        List<String> rows = new ArrayList<>(execution.outcome().rows().size());
        for (List<Object> row : execution.outcome().rows()) {
            StringBuilder out = new StringBuilder();
            JsonWriter writer = new JsonWriter(out);
            writer.beginArray();
            for (int i = 0; i < row.size(); i++) {
                Object value = row.get(i);
                if (i < columns.size() && approximatePercentiles.contains(columns.get(i).name())) {
                    // 값 대신 있음/없음만 비교한다(위 approximatePercentileColumns).
                    value = value == null ? null : "~";
                } else if (value instanceof Double number && Double.isFinite(number) && i < columns.size()
                        && averageColumns.contains(columns.get(i).name())) {
                    value = new BigDecimal(number).round(new MathContext(AVERAGE_DIGITS)).doubleValue();
                }
                ResultValues.writeScalar(writer, value);
            }
            writer.endArray();
            rows.add(out.toString());
        }
        return rows;
    }

    private void writeResponse(Appendable out, List<EngineRun> runs, CompareMode mode, String requestId) {
        Verdict verdict = compare(runs, mode);
        JsonWriter writer = new JsonWriter(out);
        writer.beginObject();
        if (verdict.match().isPresent()) {
            writer.name("results_match").writeBool(verdict.match().get());
        } else {
            // 비교할 수 없었다. false와 다르다.
            writer.name("results_match").writeNull();
        }
        if (verdict.reason().isPresent()) {
            writer.name("mismatch_reason").writeString(verdict.reason().get());
        } else {
            writer.name("mismatch_reason").writeNull();
        }
        writer.name("compare_mode").writeString(mode.wireName());
        writer.name("engines").beginArray();
        for (EngineRun run : runs) {
            run.writeTo(writer);
        }
        writer.endArray();
        writer.name("request_id").writeString(requestId);
        writer.endObject();
    }

    /**
     * 결과가 같은지 본다.
     *
     * <p>성공한 엔진이 2개 미만이거나 {@code compare_mode}가 {@code none}이면 <b>비교하지 않는다.</b>
     * 그때 {@code results_match}는 {@code null}이고 "다르다"가 아니다.
     */
    private static Verdict compare(List<EngineRun> runs, CompareMode mode) {
        if (mode == CompareMode.NONE) {
            return Verdict.notCompared();
        }
        List<EngineRun> ok = runs.stream().filter(run -> run.status() == Status.OK).toList();
        if (ok.size() < 2) {
            return Verdict.notCompared();
        }
        EngineRun first = ok.get(0);
        for (int i = 1; i < ok.size(); i++) {
            EngineRun other = ok.get(i);
            if (first.returnedRows() != other.returnedRows()) {
                return Verdict.different("행 수가 다르다: " + first.engine() + " " + first.returnedRows()
                        + ", " + other.engine() + " " + other.returnedRows());
            }
            if (mode == CompareMode.ROWS && !sameRows(first, other)) {
                // 어느 행이 다른지는 담지 않는다. 로그 내용이 오류 본문으로 나가면 안 된다.
                return Verdict.different("행 수는 같지만 내용이 다르다: " + first.engine() + ", "
                        + other.engine());
            }
        }
        return Verdict.same();
    }

    /** 행 집합 비교. 정렬 순서는 보지 않는다 (spec의 {@code rows} 모드). */
    private static boolean sameRows(EngineRun left, EngineRun right) {
        List<String> a = new ArrayList<>(left.fingerprints());
        List<String> b = new ArrayList<>(right.fingerprints());
        a.sort(null);
        b.sort(null);
        return a.equals(b);
    }

    private static Kind readKind(JsonObject body) throws QueryException {
        String kind = JsonRequests.string(JsonRequests.require(body, "kind", ""), "/kind");
        return switch (kind) {
            case "search" -> Kind.SEARCH;
            case "stats" -> Kind.STATS;
            default -> throw JsonRequests.badRequest("/kind",
                    "kind는 search 또는 stats다: " + SafeText.safe(kind));
        };
    }

    private static List<String> readEngines(JsonObject body) throws QueryException {
        List<String> engines = JsonRequests.strings(JsonRequests.require(body, "engines", ""),
                "/engines", MIN_ENGINES, MAX_ENGINES);
        Set<String> unique = new LinkedHashSet<>();
        for (int i = 0; i < engines.size(); i++) {
            EngineNames.require(engines.get(i), "/engines/" + i);
            if (!unique.add(engines.get(i))) {
                throw JsonRequests.badRequest("/engines/" + i, "같은 엔진을 두 번 적었다");
            }
        }
        return List.copyOf(unique);
    }

    private static CompareMode readMode(JsonObject body) throws QueryException {
        Optional<String> mode = JsonRequests.optionalString(body, "compare_mode", "");
        if (mode.isEmpty()) {
            return CompareMode.ROWS;
        }
        return switch (mode.get()) {
            case "rows" -> CompareMode.ROWS;
            case "row_count" -> CompareMode.ROW_COUNT;
            case "none" -> CompareMode.NONE;
            default -> throw JsonRequests.badRequest("/compare_mode",
                    "compare_mode는 rows, row_count, none 중 하나다: " + SafeText.safe(mode.get()));
        };
    }

    /**
     * 안쪽 요청 본문. <b>{@code engine}은 떼어낸다.</b> 엔진은 {@code engines}가 정하므로 본문의
     * 값은 무시한다(명세의 규칙). 떼지 않고 무시하면 잘못된 값이 400을 만들어 "무시"가 아니게 된다.
     */
    private static JsonObject innerRequest(JsonObject body) throws QueryException {
        Json request = JsonRequests.require(body, "request", "");
        if (!(request instanceof JsonObject object)) {
            throw JsonRequests.badRequest("/request", "객체가 와야 한다");
        }
        if (!object.has("engine")) {
            return object;
        }
        JsonObject.Builder stripped = JsonObject.builder();
        object.members().forEach((name, value) -> {
            if (!"engine".equals(name)) {
                stripped.put(name, value);
            }
        });
        return stripped.build();
    }

    private enum Kind { SEARCH, STATS }

    private enum Status {
        OK("ok"), UNAVAILABLE("unavailable"), ERROR("error"), TIMEOUT("timeout");

        private final String wireName;

        Status(String wireName) {
            this.wireName = wireName;
        }

        String wireName() {
            return wireName;
        }
    }

    /** 결과 비교 방식. 출처: spec/openapi/data-query.yaml {@code CompareRequest.compare_mode}. */
    private enum CompareMode {
        ROWS("rows"), ROW_COUNT("row_count"), NONE("none");

        private final String wireName;

        CompareMode(String wireName) {
            this.wireName = wireName;
        }

        String wireName() {
            return wireName;
        }
    }

    /** 비교 판정. 비어 있는 {@code match}는 "비교할 수 없었다"다. */
    private record Verdict(Optional<Boolean> match, Optional<String> reason) {

        static Verdict notCompared() {
            return new Verdict(Optional.empty(), Optional.empty());
        }

        static Verdict same() {
            return new Verdict(Optional.of(Boolean.TRUE), Optional.empty());
        }

        static Verdict different(String reason) {
            return new Verdict(Optional.of(Boolean.FALSE), Optional.of(reason));
        }
    }

    /**
     * 행 내용을 비교할 수 있게 정규화해 모은다.
     *
     * <p><b>필드 이름 순으로 정렬해 담는다.</b> 엔진마다 필드를 돌려주는 순서가 달라도 같은 행이면
     * 같은 지문이 나와야 한다. 행 자체를 들고 있지 않으므로 메모리도 덜 쓴다.
     */
    private static final class Fingerprints implements RowSink {

        private final List<String> rows = new ArrayList<>();

        @Override
        public boolean accept(ResultRow row) {
            TreeMap<String, String> sorted = new TreeMap<>();
            ResultFieldCursor cursor = row.fields();
            while (cursor.next()) {
                StringBuilder value = new StringBuilder();
                ResultValues.write(new JsonWriter(value), cursor);
                sorted.put(cursor.name(), value.toString());
            }
            rows.add(sorted.toString());
            return true;
        }

        List<String> rows() {
            return rows;
        }
    }

    /** 엔진 하나의 실행 결과. */
    private record EngineRun(
            String engine,
            Status status,
            OptionalLong tookMillis,
            OptionalLong scannedRows,
            long returnedRows,
            Optional<Boolean> truncated,
            Optional<Boolean> fromRollup,
            Optional<Problem> problem,
            List<String> fingerprints) {

        static EngineRun ok(String engine, long tookMillis, OptionalLong scannedRows, long returnedRows,
                boolean truncated, Optional<Boolean> fromRollup, List<String> fingerprints) {
            return new EngineRun(engine, Status.OK, OptionalLong.of(tookMillis), scannedRows,
                    returnedRows, Optional.of(truncated), fromRollup, Optional.empty(),
                    List.copyOf(fingerprints));
        }

        static EngineRun unavailable(String engine, String requestId) {
            Problem problem = Problems.of(ProblemTypes.ENGINE_UNAVAILABLE,
                    "등록되지 않은 엔진이다: " + SafeText.safe(engine), requestId);
            return new EngineRun(engine, Status.UNAVAILABLE, OptionalLong.empty(), OptionalLong.empty(),
                    0, Optional.empty(), Optional.empty(), Optional.of(problem), List.of());
        }

        static EngineRun failed(String engine, QueryException exception, String requestId) {
            Status status;
            if (Problems.isTimeout(exception)) {
                status = Status.TIMEOUT;
            } else if (ProblemTypes.ENGINE_UNAVAILABLE.equals(exception.problemType())) {
                // 등록은 되어 있지만 저장소가 응답하지 않는다. 비교 결과에서 둘을 같게 본다.
                status = Status.UNAVAILABLE;
            } else {
                status = Status.ERROR;
            }
            return new EngineRun(engine, status, OptionalLong.empty(), OptionalLong.empty(), 0,
                    Optional.empty(), Optional.empty(),
                    Optional.of(Problems.of(exception, requestId)), List.of());
        }

        void writeTo(JsonWriter writer) {
            writer.beginObject();
            writer.name("engine").writeString(engine);
            writer.name("status").writeString(status.wireName());
            writeOptional(writer, "took_ms", tookMillis);
            writeOptional(writer, "scanned_rows", scannedRows);
            if (status == Status.OK) {
                writer.name("returned_rows").writeNumber(returnedRows);
            } else {
                // 실행하지 못했으면 행 수를 0으로 채우지 않는다 (common.yaml §6).
                writer.name("returned_rows").writeNull();
            }
            writeOptionalBool(writer, "truncated", truncated);
            writeOptionalBool(writer, "from_rollup", fromRollup);
            if (problem.isPresent()) {
                writer.name("problem").writeRaw(problem.get().toJson().toJson());
            } else {
                writer.name("problem").writeNull();
            }
            writer.endObject();
        }

        private static void writeOptional(JsonWriter writer, String name, OptionalLong value) {
            if (value.isPresent()) {
                writer.name(name).writeNumber(value.getAsLong());
            } else {
                writer.name(name).writeNull();
            }
        }

        private static void writeOptionalBool(JsonWriter writer, String name, Optional<Boolean> value) {
            if (value.isPresent()) {
                writer.name(name).writeBool(value.get());
            } else {
                writer.name(name).writeNull();
            }
        }
    }
}
