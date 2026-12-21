package dev.clipsplatform.data.query.export;

// 내보내기 요청을 받을 때 결과 파일 크기를 미리 어림한다 (SS-D16 사전 검사, H29).

import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.ResultRow;
import dev.clipsplatform.data.query.RowSink;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.TimeField;
import dev.clipsplatform.data.query.ir.TimeRange;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 바이트 어림 = <b>조건에 걸리는 건수 × 표본의 한 건당 평균 바이트</b>.
 *
 * <h2>왜 이 방법인가</h2>
 *
 * 건수({@link QueryExecutor#count})와 표본 검색({@link QueryExecutor#search})은 모든 엔진이 이미 지원하는
 * IR 경로다. 그래서 IR·엔진 인터페이스를 넓히지 않고 ClickHouse·Lucene·메모리 엔진 어디서나 같은 답을
 * 낸다(AGENTS.md §5-4). ClickHouse의 {@code avg(length(raw))}가 더 정확하지만 그러려면 IR에 원본 길이
 * 지표를 더해야 한다 — 사전 검사는 "좁히라"는 안내용이라 이 정도 오차면 충분하다.
 *
 * <h2>표본의 치우침</h2>
 *
 * 표본은 기본 정렬(최신순)의 앞 {@link #DEFAULT_SAMPLE_ROWS}건이다. 최근 줄 길이가 과거와 다르면 어림이
 * 빗나간다. 빗나가도 데이터는 사라지지 않는다 — 실행 중 1 GiB에서 끊고 {@code partially_succeeded}로
 * 이어받을 자리를 준다(SS-D16 두째 줄).
 *
 * <h2>모르면 막지 않는다</h2>
 *
 * 어떤 이유로든(엔진 오류, 스캔 상한, 시간 초과, DSL 오류) 어림하지 못하면 {@link #UNKNOWN}(-1)을 돌려준다.
 * 실패를 0으로 채우면 사전 검사가 조용히 꺼지고, 실패를 큰 값으로 채우면 멀쩡한 요청을 거절한다.
 *
 * <p>스레드 안전하다 — 상태가 없다.
 */
public final class ExportSizeEstimator {

    /** 어림하지 못했다. 호출 측은 통과시킨다. */
    public static final long UNKNOWN = -1L;

    /**
     * 표본 행 수 1,000.
     *
     * <p>줄 길이 평균의 표준 오차는 표본 수의 제곱근에 반비례한다. 1,000건이면 평균이 ±수 % 안에 들고, 1 GiB
     * 상한 앞에서 "넘나 안 넘나"를 가르기에 충분하다. 더 늘리면 요청 경로에서 원본을 그만큼 더 읽는다.
     */
    public static final int DEFAULT_SAMPLE_ROWS = 1_000;

    /**
     * 어림에 쓰는 시간 상한 5초.
     *
     * <p>요청 경로에서 돈다 — 사용자가 "내보내기"를 누르고 작업이 만들어질 때까지 기다린다. 5초를 넘기면
     * 어림을 포기하고 통과시킨다. 실행 중 상한이 따로 있으므로 사전 검사는 빨라야 쓸모가 있다.
     */
    public static final Duration DEFAULT_BUDGET = Duration.ofSeconds(5);

    /**
     * {@code raw_ndjson} 한 줄에서 원본 바깥의 고정 바이트: {@code {"time_micros":} (15) + 마이크로초 16자리 +
     * {@code ,"raw":"} (8) + {@code "}} (2). {@link ExportWriter}의 줄 모양과 맞춘다.
     */
    private static final int NDJSON_OVERHEAD = 15 + 16 + 8 + 2;

    private static final System.Logger LOG = System.getLogger(ExportSizeEstimator.class.getName());

    private final QueryExecutor queries;
    private final DslParser dslParser;
    private final int sampleRows;
    private final Duration budget;

    /**
     * @param queries 질의 경로. 테넌트 주입과 상한이 여기서 걸린다
     * @param dslParser 요청의 DSL을 필터로 바꾼다
     * @param sampleRows 평균 줄 길이를 잴 표본 행 수(1 이상)
     * @param budget 어림 전체(건수 + 표본)에 쓸 시간 상한
     */
    public ExportSizeEstimator(QueryExecutor queries, DslParser dslParser, int sampleRows, Duration budget) {
        this.queries = Objects.requireNonNull(queries, "queries");
        this.dslParser = Objects.requireNonNull(dslParser, "dslParser");
        if (sampleRows < 1) {
            throw new IllegalArgumentException("표본 행 수는 1 이상이다: " + sampleRows);
        }
        Objects.requireNonNull(budget, "budget");
        if (budget.isZero() || budget.isNegative()) {
            throw new IllegalArgumentException("시간 상한은 양수다: " + budget);
        }
        this.sampleRows = sampleRows;
        this.budget = budget;
    }

    /** 명세 기본값(표본 1,000건, 5초)으로 만든다. */
    public ExportSizeEstimator(QueryExecutor queries, DslParser dslParser) {
        this(queries, dslParser, DEFAULT_SAMPLE_ROWS, DEFAULT_BUDGET);
    }

    /**
     * 이 요청이 만들 파일의 바이트를 어림한다.
     *
     * <p>머리줄(질의 조건 한 줄)은 넣지 않는다 — 수백 바이트라 1 GiB 앞에서 뜻이 없다.
     *
     * @param request 내보내기 요청
     * @param caller 요청한 사람. 테넌트·사이트 범위가 그대로 걸린다
     * @return 어림 바이트(0 이상), 또는 모르면 {@link #UNKNOWN}. 넘침은 {@link Long#MAX_VALUE}로 묶는다
     */
    public long estimate(ExportRequest request, QueryCaller caller) {
        if (request.target() != ExportRequest.Target.SEARCH) {
            // 격리분·log_raw는 검색 IR로 읽는 대상이 아니다. 어림할 길이 없으니 통과시킨다.
            return UNKNOWN;
        }
        long deadline = System.nanoTime() + budget.toNanos();
        try {
            Optional<FilterNode> filter = dslParser.parse(request.dsl().orElse(""));
            TimeRange range = new TimeRange(TimeField.EVENT_TIME, micros(request.fromMicros()),
                    micros(request.toMicros()));

            Optional<Duration> left = remaining(deadline);
            if (left.isEmpty()) {
                return UNKNOWN;
            }
            long count = queries.count(new CountQuery(Optional.of("logs.export.estimate count"), range, filter),
                    caller, options(request, left.get())).outcome().count();
            if (count <= 0) {
                return 0;
            }

            left = remaining(deadline);
            if (left.isEmpty()) {
                return UNKNOWN;
            }
            SampleSink sample = new SampleSink(request.format());
            queries.search(new SearchQuery(Optional.of("logs.export.estimate sample"), range, filter, List.of(),
                    Optional.empty(), Optional.of(sampleRows), List.of()), caller, options(request, left.get()), sample);
            if (remaining(deadline).isEmpty()) {
                // 엔진이 시간 상한을 넘겨 돌아왔다. 답이 있어도 요청 경로 약속(5초)을 어겼으므로 쓰지 않는다 —
                // 쓰면 느린 엔진일수록 사전 검사가 더 오래 걸리는 것을 숨긴다.
                return UNKNOWN;
            }
            return scale(count, sample.bytes, sample.rows);
        } catch (QueryException | RuntimeException e) {
            // 어림 실패는 요청 실패가 아니다. DSL 오류도 여기서 막지 않는다 — 작업이 같은 파서로 다시 보고 실패를 적는다.
            LOG.log(System.Logger.Level.DEBUG, () -> "내보내기 크기를 어림하지 못했다(통과): " + e.getClass().getSimpleName());
            return UNKNOWN;
        }
    }

    /**
     * 건수 × (표본 바이트 ÷ 표본 행 수). 원본이 없는 행도 표본 행 수에 넣는다 — 건수도 그 행을 셌고, 쓰기는
     * 그 행을 건너뛰므로 0바이트로 평균에 들어가는 것이 맞다.
     */
    static long scale(long count, long sampleBytes, long sampleRows) {
        if (sampleRows <= 0) {
            // 건수는 있는데 표본이 비었다(그사이 지워졌거나 엔진이 건수와 검색을 다르게 본다). 모른다.
            return UNKNOWN;
        }
        // 정수 나눗셈을 늦춰 작은 평균에서 버림 오차를 줄이고, 곱셈은 넘치면 최댓값으로 묶는다.
        double estimate = (double) count * (double) sampleBytes / (double) sampleRows;
        return estimate >= Long.MAX_VALUE ? Long.MAX_VALUE : (long) Math.ceil(estimate);
    }

    private static ExecutionOptions options(ExportRequest request, Duration left) {
        return ExecutionOptions.ofEngine(request.engine()).withTimeoutAtMost(left);
    }

    private static Optional<Duration> remaining(long deadline) {
        long left = deadline - System.nanoTime();
        return left <= 0 ? Optional.empty() : Optional.of(Duration.ofNanos(left));
    }

    private static Instant micros(long value) {
        return Instant.EPOCH.plus(Duration.ofNanos(value * 1000L));
    }

    /**
     * 표본 줄이 파일에서 차지할 바이트를 센다. 행을 모아 두지 않는다 — 길이만 더한다.
     *
     * <p>{@link ExportWriter}와 같은 규칙: 원본이 없는 행은 쓰지 않고, 줄마다 개행 1바이트가 붙는다.
     */
    private static final class SampleSink implements RowSink {

        private final ExportFormat format;
        private long bytes;
        private long rows;

        SampleSink(ExportFormat format) {
            this.format = format;
        }

        @Override
        public boolean accept(ResultRow row) {
            rows++;
            byte[] raw = row.raw().orElse(null);
            if (raw == null || raw.length == 0) {
                return true;
            }
            bytes += lineBytes(raw) + 1;
            return true;
        }

        private long lineBytes(byte[] raw) {
            if (format == ExportFormat.RAW) {
                return raw.length;
            }
            // raw_ndjson은 원본을 JSON 문자열로 빠져나가기한다. 늘어나는 만큼 더한다(ExportWriter.escape와 같은 규칙).
            long extra = 0;
            for (byte b : raw) {
                switch (b) {
                    case '"', '\\', '\n', '\r', '\t' -> extra += 1;
                    default -> {
                        if (b >= 0 && b < 0x20) {
                            extra += 5;
                        }
                    }
                }
            }
            return raw.length + extra + NDJSON_OVERHEAD;
        }
    }
}
