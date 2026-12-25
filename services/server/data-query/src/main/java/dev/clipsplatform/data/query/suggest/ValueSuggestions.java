package dev.clipsplatform.data.query.suggest;

// 검색창 값 자동완성 — 필드 하나의 건수 상위 값 (작업 J42, SS-R2). 계약: spec/openapi/data-query.yaml suggestLogValues.
//
// 왜 엔진에 새 메서드를 두지 않고 top_n IR로 묻는가: 장비 유형 목록(DeviceTypePresence)과 같은 이유다 — 엔진은 IR만 실행하고, 롤업으로 답할 수
// 있는 모양이면 엔진이 롤업을 고른다. 비용은 이 클래스가 세 겹으로 막는다: 기간(끝에서 24시간), 시간(2초), 스캔 행(500만).

import dev.clipsplatform.data.query.AggregationExecution;
import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.QueryTimeoutException;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.catalog.DisplayDictionary;
import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.MatchOp;
import dev.clipsplatform.data.query.ir.Metric;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 값 후보를 센다.
 *
 * <p><b>상한에 닿아도 예외를 내지 않는다</b>(계약 "오류를 내지 않는다") — 자동완성이 검색창을 막으면 안 된다. 상한에 닿은 결과는
 * {@link Result#complete()}가 거짓이고 이유를 단다. 요청 자체가 틀린 것(모르는 필드, 틀린 DSL)만 예외다.
 *
 * <p>불변이고 구성요소가 스레드 안전하므로 스레드 안전하다.
 */
public final class ValueSuggestions {

    /** 계약: 요청 기간의 끝에서 최대 24시간만 본다. 입력마다 부르는 질의라 기간이 비용을 정한다. */
    public static final Duration MAX_WINDOW = Duration.ofHours(24);

    /** 계약 시간 상한. 서버 설정으로 더 낮게만 줄 수 있다. */
    public static final Duration MAX_TIMEOUT = Duration.ofSeconds(2);

    /** 계약 스캔 행 상한. */
    public static final long MAX_SCANNED_ROWS = 5_000_000L;

    /** 계약 후보 수 상한. */
    public static final int MAX_LIMIT = 20;

    /** 계약 기본 후보 수. */
    public static final int DEFAULT_LIMIT = 10;

    /** 계약 {@code prefix} 길이 상한. */
    public static final int MAX_PREFIX_LENGTH = 256;

    /** 문자열이 아닌 필드는 이만큼 센 뒤 글자로 거른다(계약 "상위 100개"). */
    static final int NON_STRING_SAMPLE = 100;

    /** {@code complete: false}의 이유 (계약 {@code ValueSuggestResponse.reason}). */
    public enum Reason {
        TIMEOUT("timeout"),
        SCAN_LIMIT("scan_limit"),
        PREFIX_SAMPLED("prefix_sampled"),
        NOT_AGGREGATABLE("not_aggregatable");

        private final String wire;

        Reason(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /**
     * 요청.
     *
     * @param field 필드 이름(별칭 가능)
     * @param prefix 지금까지 친 값 글. 빈 글이면 거르지 않는다
     * @param filter 검색창의 다른 조건(이미 해석한 IR)
     * @param timeRange 요청 기간. 끝에서 {@link #MAX_WINDOW}까지만 본다
     * @param limit 후보 수(1~{@link #MAX_LIMIT})
     * @param engine 엔진. 비면 기본 엔진
     */
    public record Request(String field, String prefix, Optional<FilterNode> filter, TimeRange timeRange, int limit,
            Optional<String> engine) {
    }

    /**
     * 값 후보 하나.
     *
     * @param value 엔진이 돌려준 값({@code String}·{@code Long}·{@code Double}·{@code Boolean})
     * @param count 건수
     * @param label 사전 라벨(코드값 필드만)
     */
    public record Suggestion(Object value, long count, Optional<String> label) {
    }

    /**
     * 결과.
     *
     * @param field 필드의 정식 이름
     * @param values 후보(건수 내림차순)
     * @param reason 다 보지 못했으면 그 이유
     * @param covered 실제로 센 구간
     * @param fromRollup 롤업으로 셌다
     */
    public record Result(String field, List<Suggestion> values, Optional<Reason> reason, TimeRange covered,
            boolean fromRollup) {
        public Result {
            values = List.copyOf(values);
        }

        public boolean complete() {
            return reason.isEmpty();
        }
    }

    private final QueryExecutor executor;
    private final FieldRegistry fields;
    private final DisplayDictionaries dictionaries;
    private final Duration timeout;

    /**
     * @param registry 엔진 등록부(검색과 같다)
     * @param fields 필드 목록(검색과 같다)
     * @param limits 검색의 상한. 스캔 행은 {@link #MAX_SCANNED_ROWS}로 더 낮춘다 — 자동완성 전용 실행 경로를 따로 둔다
     * @param dictionaries 코드값 라벨
     * @param timeout 시간 상한. {@link #MAX_TIMEOUT}보다 길면 {@link #MAX_TIMEOUT}
     */
    public ValueSuggestions(QueryEngineRegistry registry, FieldRegistry fields, QueryLimits limits,
            DisplayDictionaries dictionaries, Duration timeout) {
        // 0은 "제한 없음"이다(query-engine.md §2) — 그때도 자동완성은 계약 상한을 건다.
        long scanned = limits.maxScannedRows() <= 0 ? MAX_SCANNED_ROWS : Math.min(limits.maxScannedRows(), MAX_SCANNED_ROWS);
        QueryLimits narrowed = limits.withMaxScannedRows(scanned);
        this.executor = new QueryExecutor(registry, fields, narrowed);
        this.fields = fields;
        this.dictionaries = dictionaries;
        this.timeout = timeout.compareTo(MAX_TIMEOUT) > 0 || timeout.isNegative() || timeout.isZero()
                ? MAX_TIMEOUT : timeout;
    }

    /**
     * 값 후보를 센다.
     *
     * @param request 요청(모양은 호출자가 검사했다)
     * @param caller 테넌트·사이트(실행 계층이 주입한다)
     * @return 결과. 상한에 닿으면 빈 후보와 이유
     * @throws QueryException 모르는 필드, 엔진 없음, 그 밖의 실행 실패(상한 초과는 아니다)
     */
    public Result suggest(Request request, QueryCaller caller) throws QueryException {
        FieldDefinition field = fields.find(request.field()).orElseThrow(() -> new IrException(
                ProblemTypes.UNKNOWN_FIELD, "/field", "모르는 필드 이름이다"));
        TimeRange covered = window(request.timeRange());
        if (!field.aggregatable()) {
            return new Result(field.name(), List.of(), Optional.of(Reason.NOT_AGGREGATABLE), covered, false);
        }
        boolean textual = field.textual();
        String prefix = request.prefix();
        Optional<FilterNode> filter = request.filter();
        if (textual && !prefix.isEmpty()) {
            FilterNode startsWith = new FilterNode.Match(MatchOp.STARTS_WITH, field.name(), prefix, false);
            filter = Optional.of(filter.<FilterNode>map(f -> new FilterNode.And(List.of(f, startsWith))).orElse(startsWith));
        }
        int counted = textual || prefix.isEmpty() ? request.limit() : NON_STRING_SAMPLE;
        AggregationQuery query = new AggregationQuery(Optional.empty(), covered, filter,
                new Aggregation.TopN(field.name(), Optional.empty(), Optional.empty(), counted));
        AggregationOutcome outcome;
        try {
            AggregationExecution execution = executor.aggregate(query, caller,
                    new ExecutionOptions(request.engine(), Optional.of(timeout)));
            outcome = execution.outcome();
        } catch (QueryTimeoutException e) {
            return new Result(field.name(), List.of(), Optional.of(Reason.TIMEOUT), covered, false);
        } catch (QueryException e) {
            if (ProblemTypes.LIMIT_EXCEEDED.equals(e.problemType())) {
                return new Result(field.name(), List.of(), Optional.of(Reason.SCAN_LIMIT), covered, false);
            }
            throw e;
        }
        List<Suggestion> values = values(outcome, field, textual ? "" : prefix, request.limit());
        Optional<Reason> reason = !textual && !prefix.isEmpty() && outcome.rows().size() >= NON_STRING_SAMPLE
                ? Optional.of(Reason.PREFIX_SAMPLED) : Optional.empty();
        return new Result(field.name(), values, reason, outcome.covered().orElse(covered),
                outcome.fromRollup().orElse(false));
    }

    /** 요청 끝에서 {@link #MAX_WINDOW}까지. 요청이 더 짧으면 그대로. */
    static TimeRange window(TimeRange requested) {
        Instant earliest = requested.to().minus(MAX_WINDOW);
        Instant from = requested.from().isBefore(earliest) ? earliest : requested.from();
        return new TimeRange(requested.field(), from, requested.to());
    }

    private List<Suggestion> values(AggregationOutcome outcome, FieldDefinition field, String textPrefix, int limit) {
        int valueColumn = column(outcome, field.name());
        int countColumn = column(outcome, Metric.count().columnName());
        Optional<DisplayDictionary> dictionary = field.labelDictionary().flatMap(dictionaries::find);
        String folded = textPrefix.toLowerCase(Locale.ROOT);
        List<Suggestion> out = new ArrayList<>();
        for (List<Object> row : outcome.rows()) {
            Object value = row.get(valueColumn);
            if (value == null) {
                // 값이 없는 행의 묶음이다. DSL에 넣을 값이 없으므로 후보가 아니다.
                continue;
            }
            if (!folded.isEmpty() && !String.valueOf(value).toLowerCase(Locale.ROOT).startsWith(folded)) {
                continue;
            }
            Object count = row.get(countColumn);
            long n = count instanceof Number number ? number.longValue() : 0L;
            out.add(new Suggestion(value, n, label(dictionary, value)));
            if (out.size() == limit) {
                break;
            }
        }
        return out;
    }

    private static Optional<String> label(Optional<DisplayDictionary> dictionary, Object value) {
        if (dictionary.isEmpty() || !(value instanceof Number number)) {
            return Optional.empty();
        }
        Optional<JsonObject> entry = dictionary.get().entry(number.longValue());
        if (entry.isEmpty()) {
            return Optional.empty();
        }
        // 사람이 읽는 이름(display_name)이 있으면 그것, 없으면 라벨(코드 이름).
        for (String name : List.of("display_name", "label")) {
            Optional<Json> text = entry.get().find(name);
            if (text.isPresent() && text.get() instanceof JsonString string && !string.value().isEmpty()) {
                return Optional.of(string.value());
            }
        }
        return Optional.empty();
    }

    private static int column(AggregationOutcome outcome, String name) {
        List<ResultColumn> columns = outcome.columns();
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equals(name)) {
                return i;
            }
        }
        throw new IllegalStateException("집계 결과에 " + name + " 컬럼이 없다");
    }
}
