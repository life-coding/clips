package dev.clipsplatform.data.query.export;

// logs.export 작업을 실제로 하는 핸들러 (SS-R17, ADR-0007의 첫 적용 대상).

import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.dsl.DslParser;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrSchema;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.SortKey;
import dev.clipsplatform.data.query.ir.SortOrder;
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
import java.util.OptionalLong;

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

    /**
     * 행 하나에 잡는 바이트 예산. 페이지 크기를 질의당 메모리 상한({@link QueryLimits#maxBytes()})에서 끌어낼 때 쓴다.
     *
     * <p>근거: 장비 로그 한 줄은 보통 수백 B~수 KB다. 원본 외의 칸(시각·필드)과 엔진이 정렬하며 드는 몫까지 넉넉히 잡아
     * 16 KiB로 둔다. 기본 상한 256 MiB면 페이지 16,384행이다. 이보다 긴 줄이 한 페이지에 몰려 상한에 걸리면 엔진이
     * 거절하고 작업은 실패한다 — 조용히 잘리지는 않는다.
     */
    static final int ROW_BYTES_BUDGET = 16 * 1024;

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
        TimeRange range = new TimeRange(TimeField.EVENT_TIME, micros(from), micros(request.toMicros()));
        int pageSize = pageSize(queries.limits());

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
            ProgressSink sink = new ProgressSink(writer, context);
            boolean engineCut = readAll(range, filter, pageSize, context, caller, options, sink);
            cancelled = sink.cancelled || context.cancelRequested();
            bytes = writer.bytes();
            if (!cancelled) {
                result = resultOf(writer, engineCut, clamped);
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

    /**
     * 커서를 따라 끝까지 읽어 {@code sink}로 흘린다.
     *
     * <p>멈추는 조건: 커서가 없다(끝) / 쓰기가 바이트 상한에 닿았다 / 취소. 페이지 사이에서도 취소를 본다 —
     * 행 안의 확인은 {@link #CANCEL_CHECK_EVERY_ROWS}마다라서, 그보다 작은 페이지가 이어지면 영영 보지 않는다.
     *
     * <h2>정렬은 시각 오름차순이다</h2>
     *
     * 엔진 기본(최신순)을 쓰지 않는다. 결과의 {@code resume_from}은 "이 시각부터 다시 요청하면 이어받는다"
     * (jobs.yaml {@code ExportJobResult})이고 그 자리는 마지막으로 <b>쓴</b> 행의 시각이다. 최신순으로 쓰면 남은
     * 행은 그 시각 <b>이전</b>이라, 계약대로 그 시각부터 다시 요청하면 이미 받은 것만 다시 받고 나머지는 영영 못 받는다.
     * 오름차순이면 남은 행이 모두 그 시각 이후다. 같은 시각의 행은 다시 받을 수 있다(겹침) — 빠지는 것보다 낫다.
     * 계약을 바꾸지 않고 정렬을 바꾼 이유는 계약(spec)이 다른 흐름과 공유되기 때문이다. 파일이 시간순인 것도 덤이다.
     *
     * @return 엔진이 <b>커서 없이</b> 잘렸다고 답했는가(스캔 상한 등). 그러면 더 읽을 방법이 없다
     */
    private boolean readAll(TimeRange range, Optional<FilterNode> filter, int pageSize, JobContext context,
            QueryCaller caller, ExecutionOptions options, ProgressSink sink) throws QueryException {
        Optional<String> cursor = Optional.empty();
        while (true) {
            SearchQuery page = new SearchQuery(
                    Optional.of("logs.export " + context.jobId()),
                    range,
                    filter,
                    List.of(new SortKey(TimeField.EVENT_TIME.wireName(), SortOrder.ASC)),
                    cursor,
                    // 건수 상한은 두지 않는다(SS-D16) — 페이지 크기일 뿐이고 커서로 끝까지 간다. 상한은 ExportWriter가 바이트로 건다.
                    Optional.of(pageSize),
                    List.of());
            SearchOutcome outcome = queries.search(page, caller, options, sink).outcome();
            // 쓰기가 멈췄으면(바이트 상한·취소) 엔진도 truncated로 답한다. 그것은 엔진이 끊은 것이 아니다.
            if (sink.stopped()) {
                return false;
            }
            if (context.cancelRequested()) {
                sink.cancelled = true;
                return false;
            }
            if (outcome.nextCursor().isPresent()) {
                cursor = outcome.nextCursor();
                continue;
            }
            // 커서가 없는데 잘렸다 = 엔진이 상한에 걸려 더 줄 수 없다. 조용히 성공으로 끝내지 않는다(IR §3.4).
            return outcome.truncated();
        }
    }

    private ExportResult resultOf(ExportWriter writer, boolean engineCut, boolean clamped) {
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
        if (engineCut) {
            // 엔진이 커서 없이 끊었다. 바이트 상한과 같은 규칙: 쓴 행이 있으면 거기서 이어받게 하고, 없으면 실패다.
            OptionalLong last = writer.lastWrittenMicros();
            if (last.isEmpty()) {
                throw new IllegalStateException("엔진이 상한에 걸려 한 행도 내보내지 못했다. 기간·조건을 좁혀야 한다");
            }
            return ExportResult.truncatedAt(writer.bytes(), writer.rows(), last.getAsLong(), expiresAt, clamped);
        }
        return ExportResult.complete(writer.bytes(), writer.rows(), expiresAt, clamped);
    }

    /**
     * 한 번에 요청할 행 수.
     *
     * <p>IR에서 {@code limit} 생략은 "상한 없음"이 아니라 기본 페이지 100건이다({@link IrSchema#DEFAULT_LIMIT}).
     * 그래서 명시한다. 실행 계층의 행 수 상한과 IR 상한을 넘지 않고, 한 페이지가 질의당 메모리 상한에 닿지 않을
     * 크기({@link #ROW_BYTES_BUDGET})로 둔다. 페이지가 작아도 커서로 끝까지 읽으므로 결과는 같고 왕복만 는다.
     */
    static int pageSize(QueryLimits limits) {
        long byBytes = Math.max(1, limits.maxBytes() / ROW_BYTES_BUDGET);
        return (int) Math.min(Math.min(limits.maxRows(), IrSchema.LIMIT_MAX), byBytes);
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

        /** 이쪽이 읽기를 멈췄나(바이트 상한·쓰기 실패·취소). 그러면 다음 페이지를 요청하지 않는다. */
        boolean stopped() {
            return cancelled || writer.truncated();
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
