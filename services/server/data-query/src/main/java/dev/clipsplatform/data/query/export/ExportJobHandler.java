package dev.clipsplatform.data.query.export;

// logs.export 작업을 실제로 하는 핸들러 (SS-R17, ADR-0007의 첫 적용 대상).

import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.TimeField;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.platform.job.JobContext;
import dev.clipsplatform.platform.job.JobHandler;
import dev.clipsplatform.platform.job.JobOutcome;
import dev.clipsplatform.platform.job.JobProgress;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 원본을 파일로 내보낸다.
 *
 * <h2>계층</h2>
 *
 * 이 클래스는 {@code data-query}(② 데이터 플랫폼)에 살고 {@code platform-job}(④ 플랫폼 공통)을 본다 —
 * 위에서 아래로만 의존하는 방향이다(ADR-0001). platform-job은 내보내기가 무엇인지 모르고,
 * 이 핸들러가 {@link JobHandler}로 자신을 꽂는다.
 *
 * <h2>다시 돌 수 있다</h2>
 *
 * 서버가 죽었다 살아나면 임대가 만료된 작업을 다른 실행기가 이어받는다(ADR-0007 §결정 4). 그래서
 * {@link #run}이 같은 작업에 두 번 불릴 수 있다. {@link ExportWriter}가 파일을 <b>덮어쓰므로</b>
 * 반쯤 쓰다 만 파일이 남아 있어도 처음부터 다시 쓴다.
 */
public final class ExportJobHandler implements JobHandler {

    /** 작업 종류. jobs.yaml {@code JobKind} 무늬를 따른다. */
    public static final String KIND = "logs.export";

    /** 진행률을 얼마나 자주 알릴까. 너무 잦으면 DB 쓰기가 늘고, 너무 드물면 화면이 멈춘 것처럼 보인다. */
    private static final long PROGRESS_EVERY_BYTES = 4L * 1024 * 1024;

    /** 취소를 얼마나 자주 확인할까. 행마다 보면 DB를 과하게 때린다. */
    private static final long CANCEL_CHECK_EVERY_ROWS = 2000;

    private final QueryExecutor queries;
    private final DslParser dslParser;
    private final ExportStore store;
    private final ExportLimits limits;
    private final RetentionWindow retention;

    /** 저장소가 지금 들고 있는 가장 오래된 시각. 범위를 자를 때 쓴다(SS-D15). */
    @FunctionalInterface
    public interface RetentionWindow {

        /**
         * 이 테넌트의 보관 시작 시각(마이크로초).
         *
         * <p>모르면 {@code Long.MIN_VALUE}를 돌려준다 — 모르는 것을 "보관 기간 밖"으로 보고 자르면
         * 멀쩡한 요청이 빈 결과가 된다.
         */
        long oldestAvailableMicros(int tenantId);
    }

    public ExportJobHandler(QueryExecutor queries, DslParser dslParser, ExportStore store, ExportLimits limits,
            RetentionWindow retention) {
        this.queries = java.util.Objects.requireNonNull(queries, "queries");
        this.dslParser = java.util.Objects.requireNonNull(dslParser, "dslParser");
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.limits = java.util.Objects.requireNonNull(limits, "limits");
        this.retention = java.util.Objects.requireNonNull(retention, "retention");
    }

    @Override
    public String kind() {
        return KIND;
    }

    @Override
    public JobOutcome run(JobContext context) throws Exception {
        ExportRequest request = ExportRequestJson.parse(context.paramsJson());

        // 보관 기간 밖은 내보내지 않는다(SS-D15). 조용히 빈 결과를 주지 않고 **범위를 잘라** 내보내고 적는다.
        long oldest = retention.oldestAvailableMicros((int) context.tenantId());
        long from = Math.max(request.fromMicros(), oldest);
        boolean clamped = from > request.fromMicros();
        if (from >= request.toMicros()) {
            throw new ExportOutOfRetentionException(
                    "요청 기간 전체가 보관 기간 밖이다. 내보낼 수 있는 시작: " + micros(oldest));
        }

        Path file = store.fileOf(context.jobId(), request.format());
        Optional<FilterNode> filter = dslParser.parse(request.dsl().orElse(""));
        SearchQuery query = new SearchQuery(
                Optional.of("logs.export " + context.jobId()),
                new TimeRange(TimeField.EVENT_TIME, micros(from), micros(request.toMicros())),
                filter,
                List.of(),
                Optional.empty(),
                // 건수 상한을 두지 않는다(SS-D16). 상한은 ExportWriter가 바이트로 건다.
                Optional.empty(),
                List.of());

        QueryCaller caller = new QueryCaller((int) context.tenantId(), java.util.Set.of(), context.jobId());
        ExecutionOptions options = ExecutionOptions.ofEngine(request.engine());

        // 파일을 먼저 **닫은 뒤에** 취소를 판정한다. 닫기 전에 지우려 하면 열린 손잡이가 남아
        // (윈도우에서는 삭제 자체가 막히고) 버퍼에 남은 바이트가 그 뒤에 다시 쓰인다.
        boolean cancelled;
        long bytes;
        ExportResult result = null;
        try (ExportWriter writer = new ExportWriter(file, request.format(), limits.maxBytes())) {
            if (request.includeMetaHeader()) {
                // 엔진 이름을 알려면 질의를 해야 하는데 머리줄은 파일 맨 앞이어야 한다. 그래서 요청에 적힌
                // 이름(없으면 "기본")을 쓴다.
                writer.writeHeader(request.describe(request.engine().orElse("기본"), clamped));
            }
            queries.search(query, caller, options, new ProgressSink(writer, context));
            cancelled = context.cancelRequested();
            bytes = writer.bytes();
            if (!cancelled) {
                result = resultOf(writer, clamped);
            }
        }

        if (cancelled) {
            // 취소면 반쪽 파일을 남기지 않는다 — 사용자가 멈추라고 한 것이고, 1 GiB가 7일간 디스크를 먹는다.
            store.delete(context.jobId(), request.format());
            return JobOutcome.done();
        }

        // 끝나고 마지막 진행률을 한 번 더 알린다 — 화면이 99%에서 멈춰 보이지 않게.
        context.reportProgress(JobProgress.of(bytes, JobProgress.Unit.BYTES));
        return result.truncated()
                ? JobOutcome.partial(result.toJson())
                : JobOutcome.done(result.toJson());
    }

    private ExportResult resultOf(ExportWriter writer, boolean clamped) {
        Instant expiresAt = Instant.now().plus(limits.keep());
        if (writer.truncated() && writer.resumeFromMicros().isPresent()) {
            return ExportResult.truncatedAt(writer.bytes(), writer.rows(),
                    writer.resumeFromMicros().getAsLong(), expiresAt, clamped);
        }
        // 상한에 닿았는데 쓴 행이 하나도 없으면(첫 줄이 1 GiB를 넘는 기괴한 경우) 이어받을 자리가 없다.
        // 그때는 끊김이 아니라 실패로 본다 — 사용자가 이어받을 수 없는 반쪽 파일은 쓸모가 없다.
        if (writer.truncated()) {
            throw new IllegalStateException("첫 줄이 크기 상한을 넘는다. 상한을 올리거나 조건을 좁혀야 한다");
        }
        return ExportResult.complete(writer.bytes(), writer.rows(), expiresAt, clamped);
    }

    private static Instant micros(long value) {
        return Instant.EPOCH.plus(Duration.ofNanos(value * 1000L));
    }

    /** 쓰면서 진행률을 알리고 취소를 본다. */
    private static final class ProgressSink implements dev.clipsplatform.data.query.RowSink {

        private final ExportWriter writer;
        private final JobContext context;
        private long reportedAtBytes;
        private long seenRows;
        private boolean cancelled;

        ProgressSink(ExportWriter writer, JobContext context) {
            this.writer = writer;
            this.context = context;
        }

        @Override
        public boolean accept(dev.clipsplatform.data.query.ResultRow row) {
            if (cancelled) {
                return false;
            }
            if (!writer.accept(row)) {
                return false;
            }
            seenRows++;

            if (writer.bytes() - reportedAtBytes >= PROGRESS_EVERY_BYTES) {
                // 단위가 바이트다 — 상한이 바이트이므로 사용자가 보는 숫자와 상한의 단위가 같아야 한다(SS-D16).
                context.reportProgress(JobProgress.of(writer.bytes(), JobProgress.Unit.BYTES));
                reportedAtBytes = writer.bytes();
            }
            if (seenRows % CANCEL_CHECK_EVERY_ROWS == 0 && context.cancelRequested()) {
                cancelled = true;
                return false;
            }
            return true;
        }
    }

    /** 요청 기간 전체가 보관 기간 밖이다. 위 계층이 {@code 422 logs.export.out-of-retention}으로 바꾼다. */
    public static final class ExportOutOfRetentionException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        ExportOutOfRetentionException(String message) {
            super(message);
        }
    }
}
